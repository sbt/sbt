package sbt
package internal

import build.bazel.remote.execution.v2.{
  ActionCacheGrpc,
  ActionResult as XActionResult,
  BatchReadBlobsRequest,
  BatchReadBlobsResponse,
  BatchUpdateBlobsRequest,
  BatchUpdateBlobsResponse,
  Compressor,
  ContentAddressableStorageGrpc,
  Digest as XDigest,
  DigestFunction,
  FindMissingBlobsRequest,
  GetActionResultRequest as XGetActionResultRequest,
  UpdateActionResultRequest as XUpdateActionResultRequest,
}
import com.eed3si9n.remoteapis.shaded.com.google.bytestream.{ ByteStreamGrpc, ByteStreamProto }
import com.eed3si9n.remoteapis.shaded.com.google.protobuf.ByteString
import com.eed3si9n.remoteapis.shaded.io.grpc.{
  CallCredentials,
  Grpc,
  ManagedChannel,
  ManagedChannelBuilder,
  Metadata,
  Status,
  TlsChannelCredentials,
}
import com.eed3si9n.remoteapis.shaded.io.grpc.stub.StreamObserver
import ByteStreamProto.{ ReadRequest, WriteRequest }
import java.io.{ BufferedOutputStream, FileOutputStream, IOException, InputStream, OutputStream }
import java.net.URI
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.{ Executors, TimeUnit }
import sbt.io.syntax.*
import sbt.util.{
  AbstractActionCacheStore,
  ActionResult,
  Digest,
  DiskActionCacheStore,
  GetActionResultRequest,
  UpdateActionResultRequest,
}
import scala.collection.concurrent.TrieMap
import scala.concurrent.{ Await, ExecutionContext, Future, Promise, TimeoutException }
import scala.concurrent.duration.*
import scala.ref.WeakReference
import scala.util.Using
import scala.util.control.NonFatal
import scala.jdk.CollectionConverters.*
import xsbti.{ HashedVirtualFileRef, VirtualFile }

object GrpcActionCacheStore:
  // chunk uploads to 1MB
  val chunkSizeBytes = 1024 * 1024

  private case class CacheValue(
      rootCerts: Option[Path],
      clientCertChain: Option[Path],
      clientPrivateKey: Option[Path],
      remoteHeaders: List[String],
      requestTimeout: FiniteDuration,
      userAgent: String,
      store: WeakReference[GrpcActionCacheStore],
  )

  private val instances: TrieMap[URI, CacheValue] = TrieMap.empty

  def apply(
      uri: URI,
      rootCerts: Option[Path],
      clientCertChain: Option[Path],
      clientPrivateKey: Option[Path],
      remoteHeaders: List[String],
      disk: DiskActionCacheStore,
      requestTimeout: FiniteDuration,
      userAgent: String,
  ): GrpcActionCacheStore =
    def mkStore(): GrpcActionCacheStore =
      val store = build(
        uri,
        rootCerts,
        clientCertChain,
        clientPrivateKey,
        remoteHeaders,
        disk,
        requestTimeout,
        userAgent,
      )
      instances.put(
        uri,
        CacheValue(
          rootCerts,
          clientCertChain,
          clientPrivateKey,
          remoteHeaders,
          requestTimeout,
          userAgent,
          WeakReference(store)
        )
      )
      store
    end mkStore
    instances.get(uri) match
      case Some(v)
          if v.rootCerts == rootCerts && v.clientCertChain == clientCertChain
            && v.clientPrivateKey == clientPrivateKey && v.remoteHeaders == remoteHeaders
            && v.requestTimeout == requestTimeout && v.userAgent == userAgent =>
        v.store.get match
          case Some(existing) => existing
          case None           => mkStore()
      case _ => mkStore()
  end apply

  private def build(
      uri: URI,
      rootCerts: Option[Path],
      clientCertChain: Option[Path],
      clientPrivateKey: Option[Path],
      remoteHeaders: List[String],
      disk: DiskActionCacheStore,
      requestTimeout: FiniteDuration,
      userAgent: String,
  ): GrpcActionCacheStore =
    val b: ManagedChannelBuilder[?] = uri.getScheme() match
      case "grpc" =>
        val port = uri.getPort() match
          case p if p >= 0 => p
          case _           => 80
        val builder = ManagedChannelBuilder.forAddress(uri.getHost(), port)
        builder.usePlaintext()
        builder
      case "grpcs" =>
        val port = uri.getPort() match
          case p if p >= 0 => p
          case _           => 443
        // https://grpc.github.io/grpc-java/javadoc/io/grpc/TlsChannelCredentials.Builder.html
        val tlsBuilder = TlsChannelCredentials.newBuilder()
        rootCerts.foreach: cert =>
          tlsBuilder.trustManager(cert.toFile())
        (clientCertChain, clientPrivateKey) match
          case (Some(cert), Some(key)) =>
            tlsBuilder.keyManager(cert.toFile(), key.toFile())
          case _ => ()
        Grpc.newChannelBuilderForAddress(
          uri.getHost(),
          port,
          tlsBuilder.build(),
        )
      case scheme => sys.error(s"unsupported $uri")
    val channel = b.userAgent(userAgent).build()
    val instanceName = Option(uri.getPath()) match
      case Some(x) if x.startsWith("/") => x.drop(1)
      case Some(x)                      => x
      case None                         => ""
    new GrpcActionCacheStore(channel, instanceName, remoteHeaders, disk, uri, requestTimeout)
  end build

  class AuthCallCredentials(remoteHeaders: List[String]) extends CallCredentials:
    val pairs = BazelRemote
      .parseHeaders(remoteHeaders)
      .map: (k, v) =>
        Metadata.Key.of(k, Metadata.ASCII_STRING_MARSHALLER) -> v
    override def applyRequestMetadata(
        requestInfo: CallCredentials.RequestInfo,
        executor: java.util.concurrent.Executor,
        applier: CallCredentials.MetadataApplier
    ): Unit =
      executor.execute: () =>
        try
          val headers = Metadata()
          pairs.foreach { (k, v) =>
            headers.put(k, v)
          }
          applier.apply(headers)
        catch case NonFatal(e) => applier.fail(Status.UNAUTHENTICATED.withCause(e))
  end AuthCallCredentials

  private[internal] final class MissingBlobs(message: String) extends IOException(message)

  /**
   * Fails a batch read in which any blob failed, like a failed download. Returning no paths
   * instead let a cache hit be served without its outputs (sbt/sbt#9827).
   */
  private[sbt] def requireAllRead(responses: Seq[BatchReadBlobsResponse.Response]): Unit =
    val failed = responses.filter(_.getStatus().getCode() != 0)
    if failed.nonEmpty then
      val details = failed.map: r =>
        s"${r.getDigest().getHash()} (code ${r.getStatus().getCode()}: ${r.getStatus().getMessage()})"
      val message =
        s"failed to read ${failed.size} of ${responses.size} blobs: ${details.mkString(", ")}"
      if failed.forall(_.getStatus().getCode() == Status.Code.NOT_FOUND.value()) then
        throw MissingBlobs(message)
      else throw IOException(message)

  /**
   * Keeps the blobs a batch update stored, with the reason for each one it did not store. A batch
   * reports its failures per blob inside a successful call, so a declined blob must not be recorded.
   */
  private[sbt] def storedBlobs(
      blobs: Seq[VirtualFile],
      responses: Seq[BatchUpdateBlobsResponse.Response],
  ): (Seq[HashedVirtualFileRef], Map[String, String]) =
    val statuses = responses.groupMapReduce(r => BazelRemote.toDigest(r.getDigest()))(
      _.getStatus()
    )((a, b) => if a.getCode() == 0 then a else b)
    val (stored, failed) = blobs.partitionMap: blob =>
      val d = Digest(blob)
      statuses.get(d) match
        case Some(s) if s.getCode() == 0 =>
          Left(HashedVirtualFileRef.of(blob.id(), d.contentHashStr, d.sizeBytes))
        case Some(s) => Right(blob.id() -> s"code ${s.getCode()}: ${s.getMessage()}")
        case None    => Right(blob.id() -> "missing from response")
    (stored, failed.toMap)

  def chunkBytes(sizeBytes: Long): List[Long] =
    if sizeBytes <= 0 then Nil
    else
      val full = sizeBytes / chunkSizeBytes
      val remainder = sizeBytes % chunkSizeBytes
      val xs = List.fill(full.toInt)(chunkSizeBytes.toLong)
      if remainder > 0 then xs ::: List(remainder)
      else xs
end GrpcActionCacheStore

/*
 * https://github.com/bazelbuild/remote-apis/blob/main/build/bazel/remote/execution/v2/remote_execution.proto
 * https://github.com/googleapis/googleapis/blob/ff15be54722218705740b9fc6223d264c4cdb6dd/google/bytestream/bytestream.proto
 */
class GrpcActionCacheStore private (
    channel: ManagedChannel,
    instanceName: String,
    remoteHeaders: List[String],
    disk: DiskActionCacheStore,
    cacheKey: URI,
    requestTimeout: FiniteDuration,
) extends AbstractActionCacheStore
    with AutoCloseable:
  import GrpcActionCacheStore.*

  lazy val creds = GrpcActionCacheStore.AuthCallCredentials(remoteHeaders)
  lazy val acStub0 = ActionCacheGrpc.newBlockingStub(channel)
  lazy val acStub = remoteHeaders match
    case x :: xs => acStub0.withCallCredentials(creds)
    case _       => acStub0
  lazy val casStub0 = ContentAddressableStorageGrpc.newBlockingStub(channel)
  lazy val casStub = remoteHeaders match
    case x :: xs => casStub0.withCallCredentials(creds)
    case _       => casStub0
  lazy val byteStreamStub0 = ByteStreamGrpc.newStub(channel)
  lazy val byteStreamStub = remoteHeaders match
    case x :: xs => byteStreamStub0.withCallCredentials(creds)
    case _       => byteStreamStub0

  // The deadline must be attached per call, not on the memoized stub above.
  // withDeadlineAfter computes an absolute deadline at the moment it is called, so a stub
  // stored in a (session-lived) lazy val would expire requestTimeout after first use and
  // then reject every later call with DEADLINE_EXCEEDED. Deriving a fresh stub per RPC gives
  // each call its own relative timeout.
  private[internal] def byteStreamStubWithDeadline =
    byteStreamStub.withDeadlineAfter(requestTimeout.toMillis, TimeUnit.MILLISECONDS)

  /**
   * Metadata RPCs carry no payload, so a cache that stops answering must not cost the full
   * transfer timeout on every cached task.
   */
  private val metadataTimeout: FiniteDuration =
    if requestTimeout < 10.seconds then requestTimeout else 10.seconds

  private[internal] def acStubWithDeadline =
    acStub.withDeadlineAfter(metadataTimeout.toMillis, TimeUnit.MILLISECONDS)

  private[internal] def casStubWithDeadline =
    casStub.withDeadlineAfter(metadataTimeout.toMillis, TimeUnit.MILLISECONDS)

  private[internal] def casTransferStubWithDeadline =
    casStub.withDeadlineAfter(requestTimeout.toMillis, TimeUnit.MILLISECONDS)

  private val awaitTimeout = requestTimeout + 2.seconds

  override def storeName: String = "remote"

  val fixedThreadPool = Executors.newFixedThreadPool(100)
  given ExecutionContext = ExecutionContext.fromExecutor(fixedThreadPool)

  override def close(): Unit =
    instances.get(cacheKey).foreach { v =>
      if v.store.get.contains(this) then instances.remove(cacheKey, v)
    }
    try
      try
        channel.shutdown()
        if !channel.awaitTermination(5, TimeUnit.SECONDS) then channel.shutdownNow()
      catch case NonFatal(_) => channel.shutdownNow()
    finally fixedThreadPool.shutdown()

  /**
   * https://github.com/bazelbuild/remote-apis/blob/9ff14cecffe5287ba337f857731ceadfc2d80de9/build/bazel/remote/execution/v2/remote_execution.proto#L170
   */
  override def get(request: GetActionResultRequest): Either[Throwable, ActionResult] =
    try
      val b = XGetActionResultRequest.newBuilder()
      b.setInstanceName(instanceName)
      b.setActionDigest(toXDigest(request.actionDigest))
      b.setDigestFunction(DigestFunction.Value.SHA256)
      request.inlineOutputFiles.foreach: p =>
        b.addInlineOutputFiles(p)
      val req = b.build()
      val result = acStubWithDeadline.getActionResult(req)
      Right(toActionResult(result))
    catch case NonFatal(e) => Left(e)

  /**
   * https://github.com/bazelbuild/remote-apis/blob/9ff14cecffe5287ba337f857731ceadfc2d80de9/build/bazel/remote/execution/v2/remote_execution.proto#L1596
   */
  override def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult] =
    try
      val refs = putBlobsIfNeeded(request.outputFiles)
      val b = XUpdateActionResultRequest.newBuilder()
      b.setInstanceName(instanceName)
      b.setActionDigest(toXDigest(request.actionDigest))
      b.setDigestFunction(DigestFunction.Value.SHA256)
      b.setActionResult(toXActionResult(refs, request.exitCode))
      val req = b.build()
      val result = acStubWithDeadline.updateActionResult(req)
      Right(toActionResult(result))
    catch case NonFatal(e) => Left(e)

  /**
   * https://github.com/bazelbuild/remote-apis/blob/9ff14cecffe5287ba337f857731ceadfc2d80de9/build/bazel/remote/execution/v2/remote_execution.proto#L403
   */
  override def syncBlobs(refs: Seq[HashedVirtualFileRef], outputDirectory: Path): Seq[Path] =
    val digests = refs.map(Digest(_))
    val totalBytes = digests.map(_.sizeBytes).sum
    if refs.isEmpty then Nil
    else if totalBytes <= chunkSizeBytes then
      val result = batchReadBlobs(refs)
      val blobs = result.getResponsesList().asScala.toList
      requireAllRead(blobs)
      // do not assume the responses to come in order
      val lookupResponse: Map[Digest, BatchReadBlobsResponse.Response] =
        Map(blobs.map(res => toDigest(res.getDigest) -> res)*)
      refs.map: r =>
        val digest = Digest(r)
        val blob = lookupResponse(digest)
        val casFile = disk.putBlob(blob.getData().newInput(), digest)
        disk.syncFile(r, casFile, outputDirectory)
    else
      val paths = Await.result(
        downloadBlobs(digests, outputDirectory).recover: e =>
          e.printStackTrace()
          throw e
        ,
        awaitTimeout
      )
      refs
        .zip(digests)
        .zip(paths)
        .map { case ((r, digest), p) =>
          val casFile = disk.putBlobInternal(p, digest)
          disk.syncFile(r, casFile, outputDirectory)
        }
    end if
  end syncBlobs

  /**
   * https://github.com/bazelbuild/remote-apis/blob/9ff14cecffe5287ba337f857731ceadfc2d80de9/build/bazel/remote/execution/v2/remote_execution.proto#L379
   */
  override def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] =
    val totalBytes = blobs.map(_.sizeBytes).sum
    if blobs.isEmpty then Nil
    else if totalBytes <= chunkSizeBytes then batchUpdateBlobs(blobs)
    else
      try
        Await
          .result(
            uploadBlobs(blobs).recover: e =>
              e.printStackTrace()
              throw e
            ,
            awaitTimeout
          )
      catch case _: TimeoutException => Nil

  override private[sbt] def putBlobsWithReasons(
      blobs: Seq[VirtualFile]
  ): (Seq[HashedVirtualFileRef], Map[String, String]) =
    if blobs.nonEmpty && blobs.map(_.sizeBytes).sum <= chunkSizeBytes then batchUpdate(blobs)
    else (putBlobs(blobs), Map.empty)

  def batchUpdateBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] =
    batchUpdate(blobs)._1

  private def batchUpdate(
      blobs: Seq[VirtualFile]
  ): (Seq[HashedVirtualFileRef], Map[String, String]) =
    val b = BatchUpdateBlobsRequest.newBuilder()
    b.setInstanceName(instanceName)
    b.setDigestFunction(DigestFunction.Value.SHA256)
    blobs.foreach: blob =>
      val bb = BatchUpdateBlobsRequest.Request.newBuilder()
      bb.setDigest(toXDigest(Digest(blob)))
      bb.setData(toByteString(blob))
      bb.setCompressor(Compressor.Value.IDENTITY)
      b.addRequests(bb.build())
    val req = b.build()
    val result = casTransferStubWithDeadline.batchUpdateBlobs(req)
    storedBlobs(blobs, result.getResponsesList().asScala.toList)
  end batchUpdate

  def uploadBlobs(blobs: Seq[VirtualFile]): Future[Seq[HashedVirtualFileRef]] =
    Future.sequence(blobs.map(uploadBlob))

  def uploadBlob(blob: VirtualFile): Future[HashedVirtualFileRef] =
    val d = Digest(blob)
    withSingleResponse[ByteStreamProto.WriteResponse, HashedVirtualFileRef]: (p, resObs) =>
      val reqObs = byteStreamStubWithDeadline.write(resObs)
      val un = uploadName(d, UUID.randomUUID())
      var off: Long = 0L
      try
        Using.resource(blob.input()): input =>
          val chunks = chunkBytes(d.sizeBytes)
          chunks.zipWithIndex.foreach: (chunk, idx) =>
            val b = WriteRequest.newBuilder()
            if idx == 0 then b.setResourceName(un)
            else ()
            b.setWriteOffset(off)
            b.setData(toByteString(input, chunk))
            if idx == chunks.size - 1 then b.setFinishWrite(true)
            else ()
            val req = b.build()
            off = off + chunk
            reqObs.onNext(req)
      catch
        case NonFatal(e) =>
          reqObs.onError(e)
          p.failure(e)
      reqObs.onCompleted()
      p.future.map: _ =>
        HashedVirtualFileRef.of(blob.id(), d.contentHashStr, d.sizeBytes)
  end uploadBlob

  private def downloadBlobs(digests: Seq[Digest], outputDirectory: Path): Future[Seq[Path]] =
    Future.sequence(digests.map: x =>
      downloadBlob(x, outputDirectory))

  private def downloadBlob(digest: Digest, outputDirectory: Path): Future[Path] =
    val p = Promise[Path]()
    val uuid = UUID.randomUUID()
    val tempFile = outputDirectory.toFile() / s"$uuid.part"
    val resObs = new StreamObserver[ByteStreamProto.ReadResponse]:
      val out = new BufferedOutputStream(new FileOutputStream(tempFile))
      override def onCompleted(): Unit =
        out.close()
        p.success(tempFile.toPath())
      override def onError(e: Throwable): Unit =
        out.close()
        p.failure(e)
      override def onNext(res: ByteStreamProto.ReadResponse): Unit =
        transfer(res.getData(), out)
    val b = ReadRequest.newBuilder()
    val dn = downloadName(digest)
    b.setResourceName(dn)
    b.setReadOffset(0L)
    val req = b.build()
    byteStreamStubWithDeadline.read(req, resObs)
    p.future
  end downloadBlob

  // helper function for many-to-one gRPC streaming
  // https://grpc.io/docs/languages/java/basics/#client-side-streaming-rpc-1
  private def withSingleResponse[A1, A2](
      f: (Promise[A1], StreamObserver[A1]) => Future[A2]
  ): Future[A2] =
    val p = Promise[A1]()
    val observer = new StreamObserver[A1]:
      var o: Option[A1] = None
      override def onCompleted(): Unit =
        if o.isDefined then p.success(o.get)
        else p.failure(new RuntimeException("unexpected onCompleted"))
      override def onError(e: Throwable): Unit = p.failure(e)
      override def onNext(res: A1): Unit =
        o = Some(res)
    f(p, observer)

  /**
   * resource name is load-bearing.
   * https://github.com/bazelbuild/remote-apis/blob/main/build/bazel/remote/execution/v2/remote_execution.proto#L219-L220
   */
  private def uploadName(d: Digest, uuid: UUID): String =
    s"$instanceName/uploads/$uuid/blobs/${d.hashHexString}/${d.sizeBytes}"

  /**
   * resource name is load-bearing.
   * https://github.com/bazelbuild/remote-apis/blob/main/build/bazel/remote/execution/v2/remote_execution.proto#L294-L295
   */
  private def downloadName(d: Digest): String =
    s"$instanceName/blobs/${d.hashHexString}/${d.sizeBytes}"

  /**
   * https://github.com/bazelbuild/remote-apis/blob/96942a2107c702ed3ca4a664f7eeb7c85ba8dc77/build/bazel/remote/execution/v2/remote_execution.proto#L1629
   */
  override def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef] =
    val b = FindMissingBlobsRequest.newBuilder()
    b.setInstanceName(instanceName)
    refs.foreach: r =>
      b.addBlobDigests(toXDigest(Digest(r)))
    b.setDigestFunction(DigestFunction.Value.SHA256)
    val req = b.build()
    val res = casStubWithDeadline.findMissingBlobs(req)
    val missing = res.getMissingBlobDigestsList().asScala.map(toDigest).toSet
    refs.flatMap: r =>
      if missing(Digest(r)) then None
      else Some(r)

  private def batchReadBlobs(refs: Seq[HashedVirtualFileRef]): BatchReadBlobsResponse =
    val b = BatchReadBlobsRequest.newBuilder()
    b.setInstanceName(instanceName)
    refs.foreach: ref =>
      b.addDigests(toXDigest(Digest(ref)))
    b.setDigestFunction(DigestFunction.Value.SHA256)
    b.addAcceptableCompressors(Compressor.Value.IDENTITY)
    val req = b.build()
    casTransferStubWithDeadline.batchReadBlobs(req)

  private def toXActionResult(
      refs: Seq[HashedVirtualFileRef],
      exitCode: Option[Int]
  ): XActionResult =
    BazelRemote.toXActionResult(refs, exitCode)

  def toActionResult(ar: XActionResult): ActionResult =
    BazelRemote.toActionResult(ar, storeName)

  def toXDigest(d: Digest): XDigest = BazelRemote.toXDigest(d)

  def toDigest(d: XDigest): Digest = BazelRemote.toDigest(d)

  private def toByteString(blob: VirtualFile): ByteString =
    val out = ByteString.newOutput()
    IO.transfer(blob.input(), out)
    out.toByteString()

  private def toByteString(input: InputStream, size: Long): ByteString =
    val BufferSize = 8192
    val out = ByteString.newOutput()
    if size <= 0 then out.toByteString()
    else
      var buf = new Array[Byte](BufferSize)
      var remaining = size
      while
        if remaining >= BufferSize then
          if buf.size != BufferSize then buf = new Array[Byte](BufferSize)
          else ()
        else buf = new Array[Byte](remaining.toInt)
        val readBytes = input.read(buf)
        if readBytes > 0 then out.write(buf, 0, readBytes)
        else ()
        remaining = remaining - readBytes
        readBytes > 0
      do ()
      out.toByteString()

  private def transfer(data: ByteString, out: OutputStream): Unit =
    val bufferSize = 8192
    Using.resource(data.newInput()): input =>
      val buf = new Array[Byte](bufferSize)
      while
        val readBytes = input.read(buf)
        if readBytes >= 0 then out.write(buf, 0, readBytes)
        readBytes >= 0
      do ()
end GrpcActionCacheStore
