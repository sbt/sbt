package sbt
package internal

import build.bazel.remote.execution.v2.ActionResult as XActionResult
import gigahorse.{ Config, HttpVersionPolicy, InMemoryBody, Request, StatusError }
import gigahorse.shaded.apache.org.apache.hc.core5.http.Header as XHeader
import gigahorse.support.apachehttp.{ ApacheByteStreamHandler, ApacheHttpClient, Gigahorse }
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path, StandardOpenOption }
import java.util.{ Base64, UUID }
import sbt.io.IO
import sbt.util.{
  AbstractActionCacheStore,
  ActionResult,
  Digest,
  DiskActionCacheStore,
  GetActionResultRequest,
  UpdateActionResultRequest,
}
import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.concurrent.duration.*
import scala.util.{ Failure, Using }
import scala.util.control.NonFatal
import xsbti.{ HashedVirtualFileRef, PathBasedFile, VirtualFile }

object HttpActionCacheStore:
  val maxConnections = 64

  def apply(
      uri: URI,
      remoteHeaders: List[String],
      disk: DiskActionCacheStore,
      requestTimeout: FiniteDuration,
      userAgent: String,
  ): HttpActionCacheStore =
    val config = Config()
      .withHttpVersionPolicy(HttpVersionPolicy.Http1_1)
      .withMaxConnections(maxConnections)
      .withMaxConnectionsPerHost(maxConnections)
      .withRequestTimeout(requestTimeout)
      .withReadTimeout(requestTimeout)
    new HttpActionCacheStore(
      ApacheHttpClient(config),
      baseUrl(uri),
      withUserAgent(requestHeaders(uri, remoteHeaders), userAgent),
      disk,
      requestTimeout,
    )

  /** The endpoint without credentials or a trailing slash; the path is the instance name. */
  private[internal] def baseUrl(uri: URI): String =
    val path = Option(uri.getPath()).getOrElse("").reverse.dropWhile(_ == '/').reverse
    val scheme = uri.getScheme() match
      case s @ ("http" | "https") => s
      case _                      => sys.error(s"unsupported ${redact(uri)}")
    URI(scheme, null, uri.getHost(), uri.getPort(), path, null, null).toString

  /** Removes the userinfo so that the URI is safe to log. */
  private[sbt] def redact(uri: URI): URI =
    if uri.getRawUserInfo() == null then uri
    else
      URI(
        uri.getScheme(),
        null,
        uri.getHost(),
        uri.getPort(),
        uri.getPath(),
        uri.getQuery(),
        uri.getFragment()
      )

  /** Explicit headers win over the credentials embedded in the URI. */
  private[internal] def requestHeaders(
      uri: URI,
      remoteHeaders: List[String]
  ): List[(String, String)] =
    val explicit = BazelRemote.parseHeaders(remoteHeaders)
    val hasAuthorization = explicit.exists(_._1.equalsIgnoreCase("authorization"))
    Option(uri.getUserInfo()) match
      case Some(userInfo) if !hasAuthorization =>
        val encoded =
          Base64.getEncoder().encodeToString(userInfo.getBytes(StandardCharsets.UTF_8))
        ("Authorization" -> s"Basic $encoded") :: explicit
      case _ => explicit

  /** Explicit headers win over the sbt User-Agent. */
  private[internal] def withUserAgent(
      headers: List[(String, String)],
      userAgent: String
  ): List[(String, String)] =
    if headers.exists(_._1.equalsIgnoreCase("user-agent")) then headers
    else headers :+ ("User-Agent" -> userAgent)

  /**
   * A failed download from the host a blob was redirected to. It fails only that restore, so it
   * is not a StatusError, and its message leaves out the URL, which may be signed.
   */
  private[sbt] final class RedirectTargetError(reason: String)
      extends RuntimeException(s"Redirect target $reason")

  private final case class Redirect(status: Int, location: String)

  private val redirectStatuses = Set(301, 302, 303, 307, 308)
  private val maxRedirects = 5

  /** Completes with a redirect on the left, or on the right the file, or None for a 404. */
  private class DownloadHandler(target: Path)
      extends ApacheByteStreamHandler[Either[Redirect, Option[Path]]]
      with AutoCloseable:
    private var status: Int = 0
    private var location: Option[String] = None
    private var channel: Option[FileChannel] = None

    override def onHeadersReceived(headers: List[XHeader]): Unit =
      location = headers.find(_.getName().equalsIgnoreCase("Location")).map(_.getValue())

    override def onStatusReceived(code: Int): Unit =
      status = code
      if code == 200 then
        channel = Some(
          FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        )

    override def onByteReceived(buf: ByteBuffer): Unit =
      channel.foreach: ch =>
        while buf.hasRemaining() do ch.write(buf)

    override def onCompleted(): Either[Redirect, Option[Path]] =
      close()
      (status, location) match
        case (200, _)                              => Right(Some(target))
        case (404, _)                              => Right(None)
        case (s, Some(loc)) if redirectStatuses(s) => Left(Redirect(s, loc))
        case _                                     => throw StatusError(status)

    override def close(): Unit =
      channel.foreach(_.close())
      channel = None
  end DownloadHandler
end HttpActionCacheStore

/**
 * A cache store that speaks the HTTP/1.1 REST API of bazel-remote:
 * `/ac/<hash>` holds ActionResult protobuf messages, and `/cas/<hash>` holds blobs.
 * Hashes may be SHA-1, SHA-256, SHA-384, or SHA-512; a server that does not accept
 * the algorithm in use rejects the request, which is treated as not cached.
 *
 * https://github.com/buchgr/bazel-remote#http11-rest-api
 */
class HttpActionCacheStore private (
    http: ApacheHttpClient,
    baseUrl: String,
    headers: List[(String, String)],
    disk: DiskActionCacheStore,
    requestTimeout: FiniteDuration,
) extends AbstractActionCacheStore
    with AutoCloseable:
  import HttpActionCacheStore.{ DownloadHandler, Redirect, RedirectTargetError, maxRedirects }

  private val awaitTimeout = requestTimeout + 2.seconds
  private given ExecutionContext = ExecutionContext.parasitic

  override def storeName: String = "remote"

  override def close(): Unit = http.close()

  override def get(request: GetActionResultRequest): Either[Throwable, ActionResult] =
    try
      val res = await(http.processFull(acRequest(request.actionDigest)))
      res.status match
        case 200 =>
          val xar = XActionResult.parseFrom(res.bodyAsByteBuffer)
          Right(BazelRemote.toActionResult(xar, storeName))
        case 404    => Left(notFound)
        case status => Left(StatusError(status))
    catch case NonFatal(e) => Left(e)

  override def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult] =
    try
      val refs = putBlobsIfNeeded(request.outputFiles)
      val xar = BazelRemote.toXActionResult(refs, request.exitCode)
      val req = acRequest(request.actionDigest)
        .withMethod("PUT")
        .withBody(InMemoryBody(xar.toByteArray()))
      await(statusOf(req)) match
        case status if isOk(status) =>
          Right(ActionResult(refs.toVector, Some(storeName), request.exitCode))
        case status => Left(StatusError(status))
    catch case NonFatal(e) => Left(e)

  /**
   * A refused upload is reported as the status the remote gave, so that a caller classifying the
   * failure can tell a withheld permission from an outage.
   */
  override def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] =
    val supported = blobs.filter(BazelRemote.isSupported)
    val uploads = supported
      .map(b => Digest(b) -> b)
      .distinctBy(_._1)
      .map: (digest, blob) =>
        statusOf(uploadRequest(digest, blob))
    val refused = await(Future.sequence(uploads)).filterNot(isOk)
    if refused.nonEmpty then throw StatusError(RemoteCacheFailure.worstHttpStatus(refused))
    supported.map(b => HashedVirtualFileRef.of(b.id, b.contentHashStr, b.sizeBytes))

  override def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef] =
    val lookups = refs
      .filter(BazelRemote.isSupported)
      .map(Digest(_))
      .distinct
      .map: digest =>
        statusOf(casRequest(digest).head).map(status => digest -> (status == 200))
    val found = await(Future.sequence(lookups)).collect { case (digest, true) => digest }.toSet
    refs.filter(r => BazelRemote.isSupported(r) && found(Digest(r)))

  /**
   * A blob the remote reports missing is skipped, whereas any other failure, including a missing
   * blob at a redirect target, is thrown so that the caller falls back to running the task.
   */
  override def syncBlobs(refs: Seq[HashedVirtualFileRef], outputDirectory: Path): Seq[Path] =
    val digests = refs.filter(BazelRemote.isSupported).map(Digest(_)).distinct
    if digests.nonEmpty then Files.createDirectories(disk.casBase)
    val downloads = digests.map: digest =>
      downloadBlob(digest).map(_.map(digest -> _))
    val casFiles = await(Future.sequence(downloads)).flatten.toMap
    refs.flatMap: r =>
      if BazelRemote.isSupported(r) then
        casFiles.get(Digest(r)).map(disk.syncFile(r, _, outputDirectory))
      else None

  /**
   * Every redirect is followed here, so the headers go only to the cache's own host and other hosts
   * get just the User-Agent. A failure at a target fails only this restore, and its error message
   * leaves out the URL.
   */
  private def downloadBlob(digest: Digest): Future[Option[Path]] =
    val req = casRequest(digest).withFollowRedirects(false)
    download(req, digest).flatMap:
      case Right(found)   => Future.successful(found)
      case Left(redirect) =>
        followRedirect(URI(req.url), redirect.location, digest, maxRedirects).transform:
          case Failure(e: RedirectTargetError) => Failure(e)
          case Failure(e: StatusError) => Failure(RedirectTargetError(s"returned ${e.status}"))
          case Failure(e) => Failure(RedirectTargetError(s"failed: ${e.getClass.getSimpleName}"))
          case found      => found

  private def followRedirect(
      from: URI,
      location: String,
      digest: Digest,
      hopsLeft: Int
  ): Future[Option[Path]] =
    Future(from.resolve(location)).flatMap: target =>
      download(redirectRequest(target), digest).flatMap:
        case Right(Some(path))          => Future.successful(Some(path))
        case Right(None)                => Future.failed(RedirectTargetError("returned 404"))
        case Left(next) if hopsLeft > 1 =>
          followRedirect(target, next.location, digest, hopsLeft - 1)
        case Left(_) =>
          Future.failed(RedirectTargetError(s"redirected more than $maxRedirects times"))

  private def redirectRequest(target: URI): Request =
    val cache = URI(baseUrl)
    val sameHost = target.getScheme == cache.getScheme &&
      cache.getHost.equalsIgnoreCase(target.getHost) && portOf(target) == portOf(cache)
    val kept = headers.filter((name, _) => sameHost || name.equalsIgnoreCase("user-agent"))
    Gigahorse.url(target.toString).addHeaders(kept*).withFollowRedirects(false)

  private def portOf(uri: URI): Int =
    if uri.getPort != -1 then uri.getPort else if uri.getScheme == "https" then 443 else 80

  private def download(req: Request, digest: Digest): Future[Either[Redirect, Option[Path]]] =
    val tempFile = disk.casBase.resolve(s"${UUID.randomUUID()}.part")
    val handler = DownloadHandler(tempFile)
    http
      .processByteStream(req, handler)
      .recover { case e: StatusError if e.status == 404 => Right(None) }
      .map(_.map(_.map(disk.putBlobInternal(_, digest))))
      .andThen: _ =>
        handler.close()
        Files.deleteIfExists(tempFile)

  private def uploadRequest(digest: Digest, blob: VirtualFile): Request =
    blob match
      case p: PathBasedFile => casRequest(digest).put(p.toPath().toFile())
      case _                =>
        val bytes = Using.resource(blob.input())(IO.readBytes)
        casRequest(digest).withMethod("PUT").withBody(InMemoryBody(bytes))

  private def acRequest(digest: Digest): Request =
    if !BazelRemote.isSupported(digest.algo) then sys.error(s"unsupported action digest: $digest")
    else Gigahorse.url(s"$baseUrl/ac/${digest.hashHexString}").addHeaders(headers*)

  private def casRequest(digest: Digest): Request =
    Gigahorse.url(s"$baseUrl/cas/${digest.hashHexString}").addHeaders(headers*)

  private def statusOf(req: Request): Future[Int] =
    http
      .processFull(req)
      .map(_.status)
      .recover { case e: StatusError => e.status }

  private def isOk(status: Int): Boolean = status >= 200 && status < 300

  private def await[A](f: Future[A]): A = Await.result(f, awaitTimeout)
end HttpActionCacheStore
