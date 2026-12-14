package sbt.util

import com.github.benmanes.caffeine.cache.{ Cache, Caffeine }
import java.io.{ ByteArrayInputStream, IOException }
import java.nio.ByteBuffer
import java.nio.file.{
  Files,
  FileSystemException,
  LinkOption,
  NoSuchFileException,
  Path,
  Paths,
  StandardCopyOption
}
import java.nio.file.attribute.{ BasicFileAttributes, FileTime, PosixFilePermission }
import java.util.concurrent.atomic.AtomicBoolean
import sjsonnew.support.scalajson.unsafe.{ CompactPrinter, Converter, Parser }
import sjsonnew.shaded.scalajson.ast.unsafe.JValue

import scala.collection.mutable
import scala.collection.parallel.ForkJoinTaskSupport
import scala.collection.parallel.CollectionConverters.*
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal
import sbt.internal.io.Retry
import sbt.io.IO
import sbt.io.syntax.*
import sbt.nio.file.{ **, FileTreeView }
import sbt.nio.file.syntax.*
import sbt.internal.util.{ StringVirtualFile1, Util }
import sbt.internal.util.codec.ActionResultCodec.given
import xsbti.{ FileConverter, HashedVirtualFileRef, PathBasedFile, VirtualFile }
import java.io.InputStream
import scala.util.Using

/**
 * An abstraction of a remote or local cache store.
 */
trait ActionCacheStore:
  /**
   * A named used to identify the cache store.
   */
  def storeName: String

  /**
   * Put a value and blobs to the cache store for later retrieval,
   * based on the `actionDigest`.
   */
  def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult]

  /**
   * Get the value for the key from the cache store.
   * `inlineContentPaths` - paths whose contents would be inlined.
   */
  def get(request: GetActionResultRequest): Either[Throwable, ActionResult]

  /**
   * Put VirtualFile blobs to the cache store for later retrieval.
   */
  def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef]

  /**
   * Materialize blobs to the output directory.
   */
  def syncBlobs(refs: Seq[HashedVirtualFileRef], outputDirectory: Path): Seq[Path]

  /**
   * Find if blobs are present in the storage.
   */
  def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef]
end ActionCacheStore

trait AbstractActionCacheStore extends ActionCacheStore:
  /** Like putBlobs, also giving the reason each blob that was not stored was refused, by id. */
  private[sbt] def putBlobsWithReasons(
      blobs: Seq[VirtualFile]
  ): (Seq[HashedVirtualFileRef], Map[String, String]) =
    (putBlobs(blobs), Map.empty)

  def putBlobsIfNeeded(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] =
    // Read each blob's hash and size once, up front, and return only these plain value refs:
    // serializing the ActionResult afterwards does no file I/O, and nothing re-stats a blob
    // after its CAS entry is written.
    val materialized: Seq[HashedVirtualFileRef] = blobs.map: blob =>
      HashedVirtualFileRef.of(blob.id, blob.contentHashStr, blob.sizeBytes)
    // Stores may return plain HashedVirtualFileRef values for the task's VirtualFiles, and the
    // two never compare equal (https://github.com/sbt/zinc/pull/1916), so match the blobs by id.
    val found = findBlobs(blobs).map(_.id).toSet
    val missing = blobs.filterNot(blob => found(blob.id))
    val (uploaded, reasons) = putBlobsWithReasons(missing)
    val storedIds = found ++ uploaded.map(_.id)
    val (stored, failed) = materialized.partition(ref => storedIds(ref.id))
    // Recording an action result for blobs that did not land leaves an entry its key cannot be
    // served from, so the caller has to see the failure rather than a shorter output list.
    if failed.nonEmpty then
      val maxListed = 5
      val details = failed
        .take(maxListed)
        .map(ref => s"${ref.id} (${reasons.getOrElse(ref.id, "not stored")})")
      val more =
        if failed.size > maxListed then s", and ${failed.size - maxListed} more" else ""
      throw IOException(
        s"failed to store ${failed.size} of ${blobs.size} blobs: ${details.mkString(", ")}$more"
      )
    stored
  end putBlobsIfNeeded

  def notFound: Throwable =
    new RuntimeException("not found")
end AbstractActionCacheStore

/**
 * An aggregate ActionCacheStore.
 */
case class AggregateActionCacheStore(stores: Seq[ActionCacheStore])
    extends AbstractActionCacheStore:
  override def storeName: String = "aggregate"

  override def get(request: GetActionResultRequest): Either[Throwable, ActionResult] =
    // unlike collectFirst we operate on A1 => Option[A2]
    stores.foldLeft(Left(notFound): Either[Throwable, ActionResult]): (res, store) =>
      if res.isRight then res
      else store.get(request)

  override def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult] =
    stores
      .foldLeft(Left(notFound): Either[Throwable, ActionResult]): (res, store) =>
        // put the value into all stores
        val v = store.put(request)
        res.orElse(v)

  /**
   * Offers the blobs to every store, so that one store refusing them neither keeps the others
   * from holding them nor discards what a store before it took. A refusal is reported only when
   * no store took the blobs, because only then has the caller nothing to serve a hit from.
   */
  override def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] =
    val attempts = stores.map: store =>
      try Right(store.putBlobs(blobs))
      catch case NonFatal(e) => Left(e)
    attempts.collectFirst { case Right(xs) if xs.nonEmpty => xs } match
      case Some(xs) => xs
      case None     =>
        attempts.collectFirst { case Left(e) => e } match
          case Some(e) => throw e
          case None    => Nil

  /**
   * Syncs each blob from the first store that has it, asking a store only for the blobs the
   * stores before it did not sync, and returns the paths in the order of `refs`.
   */
  override def syncBlobs(refs: Seq[HashedVirtualFileRef], outputDirectory: Path): Seq[Path] =
    val synced = stores.foldLeft(Map.empty[(String, String), Path]): (synced, store) =>
      val remaining = refs.filterNot(r => synced.contains(blobKey(r)))
      if remaining.isEmpty then synced
      else
        val paths = store.syncBlobs(remaining, outputDirectory)
        // A store syncs the blobs it has, in order. On a partial sync, find out which those were.
        val from = if paths.size == remaining.size then remaining else store.findBlobs(remaining)
        if from.size == paths.size then synced ++ from.map(blobKey).zip(paths) else synced
    refs.flatMap(r => synced.get(blobKey(r)))

  /** Asks each store only for the blobs the stores before it did not find. */
  override def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef] =
    val found = stores.foldLeft(Set.empty[(String, String)]): (found, store) =>
      val remaining = refs.filterNot(r => found.contains(blobKey(r)))
      if remaining.isEmpty then found else found ++ store.findBlobs(remaining).map(blobKey)
    refs.filter(r => found.contains(blobKey(r)))

  private def blobKey(ref: HashedVirtualFileRef): (String, String) =
    (ref.id(), ref.contentHashStr())
end AggregateActionCacheStore

object AggregateActionCacheStore:
  lazy val empty: AggregateActionCacheStore = AggregateActionCacheStore(Nil)
end AggregateActionCacheStore

/**
 * Passes reads through to `underlying` and drops writes, for a cache this build may read but not
 * write. Short-circuiting in `put` also skips the `findBlobs` call `putBlobsIfNeeded` would make.
 */
final class ReadOnlyCacheStore(val underlying: ActionCacheStore)
    extends AbstractActionCacheStore,
      AutoCloseable:
  override def storeName: String = underlying.storeName

  override def get(request: GetActionResultRequest): Either[Throwable, ActionResult] =
    underlying.get(request)

  override def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef] =
    underlying.findBlobs(refs)

  override def syncBlobs(refs: Seq[HashedVirtualFileRef], outputDirectory: Path): Seq[Path] =
    underlying.syncBlobs(refs, outputDirectory)

  override def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult] =
    Left(RuntimeException(s"${underlying.storeName} is read-only"))

  override def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] = Nil

  /** Forwarded so that wrapping a store does not take away its ability to release a connection. */
  override def close(): Unit = underlying match
    case c: AutoCloseable => c.close()
    case _                => ()

  override def toString: String = s"ReadOnlyCacheStore($underlying)"
end ReadOnlyCacheStore

class InMemoryActionCacheStore extends AbstractActionCacheStore:
  private val underlying: mutable.Map[Digest, JValue] = mutable.Map.empty
  private val blobCache: mutable.Map[String, VirtualFile] = mutable.Map.empty

  override def storeName: String = "in-memory"
  override def get(request: GetActionResultRequest): Either[Throwable, ActionResult] =
    val optResult = underlying
      .get(request.actionDigest)
      .flatMap: j =>
        try
          val value = Converter.fromJsonUnsafe[ActionResult](j)
          if request.inlineOutputFiles.isEmpty then Some(value)
          else
            val inlineRefs = request.inlineOutputFiles.map: path =>
              value.outputFiles.find(_.id == path).get
            val contents = getBlobs(inlineRefs).toVector.map: b =>
              ByteBuffer.wrap(IO.readBytes(b.input))
            Some(value.withContents(contents))
        catch case NonFatal(_) => None
    optResult match
      case Some(r) => Right(r)
      case None    => Left(notFound)

  override def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult] =
    val refs = putBlobsIfNeeded(request.outputFiles).toVector
    val v = ActionResult(refs, storeName)
    val json = Converter.toJsonUnsafe(v)
    underlying(request.actionDigest) = json
    Right(v)

  override def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] =
    blobs.map: (b: VirtualFile) =>
      blobCache(b.contentHashStr()) = b
      (b: HashedVirtualFileRef)

  // we won't keep the blobs in-memory so return Nil
  private def getBlobs(refs: Seq[HashedVirtualFileRef]): Seq[VirtualFile] =
    refs.map: ref =>
      blobCache(ref.contentHashStr())

  // we won't keep the blobs in-memory so return Nil
  // to implement this correctly, we'd have to grab the content from the original file
  override def syncBlobs(refs: Seq[HashedVirtualFileRef], outputDirectory: Path): Seq[Path] =
    Nil

  override def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef] =
    refs.flatMap: r =>
      if blobCache.contains(r.contentHashStr()) then Some(r)
      else None

  override def toString(): String =
    underlying.toString()
end InMemoryActionCacheStore

case class DiskActionCacheStore(base: Path, converter: FileConverter)
    extends AbstractActionCacheStore:
  import DiskActionCacheStore.copyOnRestore

  lazy val casBase: Path =
    val dir = base.resolve("cas")
    IO.createDirectory(dir.toFile)
    dir

  lazy val acBase: Path =
    val dir = base.resolve("ac")
    IO.createDirectory(dir.toFile)
    dir

  // Files.copy clones on APFS, so a real file costs no extra disk while sparing every later
  // directory walk the CAS inode lookup that resolving a symlink pays.
  private lazy val symlinkSupported: AtomicBoolean = AtomicBoolean(!Util.isApfs(casBase))

  private case class BlobStamp(digest: Digest, lastModified: FileTime, fileKey: Object)

  private val completeBlobStamps: Cache[Path, BlobStamp] =
    Caffeine.newBuilder().maximumSize(100000).build()

  private def parBlobs[A](xs: Seq[A]): scala.collection.parallel.immutable.ParSeq[A] =
    val par = xs.par
    par.tasksupport = DiskActionCacheStore.blobTaskSupport
    par

  override def storeName: String = "disk"

  def clear(): Unit =
    completeBlobStamps.invalidateAll()
    if Files.exists(base) then IO.delete(base.toFile())
    else ()
  override def get(request: GetActionResultRequest): Either[Throwable, ActionResult] =
    val acFile = acBase.toFile / request.actionDigest.toString.replace("/", "-")
    if acFile.exists then
      try
        val str = IO.read(acFile)
        val json = Parser.parseUnsafe(str)
        val value = Converter.fromJsonUnsafe[ActionResult](json)
        if request.inlineOutputFiles.isEmpty then Right(value)
        else
          val inlineRefs = request.inlineOutputFiles.map: path =>
            value.outputFiles.find(_.id == path).get
          val contents = getBlobs(inlineRefs).toVector.map: b =>
            Using.resource(b.input)(in => ByteBuffer.wrap(IO.readBytes(in)))
          Right(value.withContents(contents))
      catch case NonFatal(e) => Left(e)
    else Left(notFound)

  override def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult] =
    try
      val acFile = acBase.toFile / request.actionDigest.toString.replace("/", "-")
      val refs = putBlobsIfNeeded(request.outputFiles).toVector
      val v = ActionResult(refs, Some(storeName), request.exitCode)
      val json = Converter.toJsonUnsafe(v)
      IO.write(acFile, CompactPrinter(json))
      Right(v)
    catch case e: IOException => Left(e)

  override def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] =
    val byDigest = blobs.map(b => Digest(b) -> b).distinctBy(_._1)
    parBlobs(byDigest).foreach:
      case (digest, b: PathBasedFile) => putBlob(b.toPath(), digest)
      case (digest, b)                => Using.resource(b.input)(putBlob(_, digest))
    blobs.map(b => (b: HashedVirtualFileRef))

  def toCasFile(digest: Digest): Path =
    (casBase.toFile / digest.toString.replace("/", "-")).toPath()

  /**
   * Local blobs are trusted, so the content is copied to the CAS without hashing;
   * the digest is verified lazily on the first lookup.
   */
  def putBlob(blob: Path, digest: Digest): Path =
    val casFile = toCasFile(digest)
    if isCompleteBlob(casFile, digest) then casFile
    else
      stageAndMove(casFile, digest, verified = false): tempFile =>
        Files.copy(blob, tempFile, StandardCopyOption.COPY_ATTRIBUTES)

  /** Move blob directly to CAS. Internal use only. */
  private[sbt] def putBlobInternal(blob: Path, digest: Digest): Path =
    val casFile = toCasFile(digest)
    if isCompleteBlob(casFile, digest) then casFile
    else
      IO.move(blob.toFile(), casFile.toFile())
      sealBlob(casFile)
      verifiedBlob(casFile, digest)

  /**
   * Blobs may come from a remote cache and are untrusted, so the digest is computed
   * while the stream is written out; on mismatch the staged file is discarded and the
   * caller fails rather than syncing tampered content into the build.
   */
  def putBlob(input: InputStream, digest: Digest): Path =
    val casFile = toCasFile(digest)
    if isCompleteBlob(casFile, digest) then casFile
    else stageAndMove(casFile, digest, verified = true)(writeVerified(input, _, digest))

  def putBlob(input: ByteBuffer, digest: Digest): Path =
    val casFile = toCasFile(digest)
    if isCompleteBlob(casFile, digest) then casFile
    else
      input.flip()
      val bytes = new Array[Byte](input.remaining())
      input.get(bytes)
      stageAndMove(casFile, digest, verified = true):
        writeVerified(new ByteArrayInputStream(bytes), _, digest)

  private def writeVerified(input: InputStream, tempFile: Path, digest: Digest): Unit =
    val actual = Digest.transferAndHash(input, tempFile, digest.algo)
    if actual != digest then
      throw new IOException(
        s"Refusing to cache blob for $digest: content does not match its digest"
      )

  private def stageAndMove(casFile: Path, digest: Digest, verified: Boolean)(
      write: Path => Unit
  ): Path =
    Files.createDirectories(casBase)
    val tempFile = casBase.resolve(s"${java.util.UUID.randomUUID()}.part")
    try
      write(tempFile)
      sealBlob(tempFile)
      IO.move(tempFile.toFile(), casFile.toFile())
      if verified then markComplete(casFile, digest)
      casFile
    finally Files.deleteIfExists(tempFile)

  /**
   * A blob is complete when its content matches its digest. A full re-hash is skipped
   * when the CAS file's (size, mtime, fileKey) still matches the state recorded the
   * last time this process wrote or verified it.
   */
  private def isCompleteBlob(casFile: Path, digest: Digest): Boolean =
    try
      val attrs = Files.readAttributes(casFile, classOf[BasicFileAttributes])
      if attrs.size != digest.sizeBytes then false
      else
        val stamp = BlobStamp(digest, attrs.lastModifiedTime, attrs.fileKey)
        if stamp == completeBlobStamps.getIfPresent(casFile) then true
        else if Digest.sameDigest(casFile, digest) then
          sealBlob(casFile)
          completeBlobStamps.put(casFile, stamp)
          true
        else false
    catch case _: IOException => false

  /**
   * Makes a CAS file read-only so that writing through a symlink fails instead of corrupting it.
   * POSIX only, since the read-only attribute on Windows would also block replace and delete.
   */
  private def sealBlob(p: Path): Unit =
    try
      val perms = Files.getPosixFilePermissions(p).asScala.toSet
      val sealedPerms = perms -- DiskActionCacheStore.writePermissions
      if sealedPerms != perms then Files.setPosixFilePermissions(p, sealedPerms.asJava)
    catch case _: UnsupportedOperationException | _: IOException => ()

  private def markComplete(casFile: Path, digest: Digest): Unit =
    try
      val attrs = Files.readAttributes(casFile, classOf[BasicFileAttributes])
      if attrs.size == digest.sizeBytes then
        completeBlobStamps.put(casFile, BlobStamp(digest, attrs.lastModifiedTime, attrs.fileKey))
    catch case _: IOException => ()

  /**
   * Verifies that a just-written CAS file matches its digest. These blobs come
   * from a remote cache, so their bytes are untrusted until re-hashed; on
   * mismatch the file is removed and the caller fails rather than syncing
   * tampered content into the build.
   */
  private def verifiedBlob(casFile: Path, digest: Digest): Path =
    if Digest.sameDigest(casFile, digest) then
      markComplete(casFile, digest)
      casFile
    else
      Files.deleteIfExists(casFile)
      throw new IOException(
        s"Refusing to cache blob for $digest: downloaded content does not match its digest"
      )

  private def requireWithinBase(base: Path, target: Path, ref: HashedVirtualFileRef): Path =
    val normalizedBase = base.toAbsolutePath.normalize()
    val normalizedTarget = target.toAbsolutePath.normalize()
    if normalizedTarget.startsWith(normalizedBase) then target
    else
      throw new IOException(
        s"Refusing to sync ${ref.id}: resolved path $normalizedTarget is outside $normalizedBase"
      )

  private def getBlobs(refs: Seq[HashedVirtualFileRef]): Seq[VirtualFile] =
    parBlobs(refs)
      .flatMap: r =>
        try
          val digest = Digest(r)
          val casFile = toCasFile(digest)
          if isCompleteBlob(casFile, digest) then
            r match
              case p: PathBasedFile => Some(p)
              case _                =>
                val content = IO.read(casFile.toFile())
                Some(StringVirtualFile1(r.id, content))
          else None
        // Digest(r) can throw NoSuchFileException
        catch case _: NoSuchFileException => None
      .seq

  override def syncBlobs(refs: Seq[HashedVirtualFileRef], outputDirectory: Path): Seq[Path] =
    parBlobs(refs)
      .flatMap: r =>
        // Only the blob-availability lookup may swallow NoSuchFileException (Digest(r) can throw it):
        // an absent blob is a cache miss for that entry. A write failure from syncFile, however, must
        // propagate so the caller can degrade to the onsite task (sbt/sbt#8890) instead of silently
        // leaving the output tree incomplete (sbt/sbt#9349).
        val casFileOpt =
          try
            val digest = Digest(r)
            val casFile = toCasFile(digest)
            if isCompleteBlob(casFile, digest) then Some(casFile) else None
          catch case _: NoSuchFileException => None
        casFileOpt.map(syncFile(r, _, outputDirectory))
      .seq

  def syncFile(ref: HashedVirtualFileRef, casFile: Path, outputDirectory: Path): Path =
    val d = Digest(ref)
    def copyFile(outPath: Path): Path =
      Files.copy(
        casFile,
        outPath,
        StandardCopyOption.COPY_ATTRIBUTES,
        StandardCopyOption.REPLACE_EXISTING,
      )
      outPath.toFile().setWritable(true)
      outPath
    // See https://github.com/sbt/sbt/issues/7656
    // On Windows, the program has be running under the Administrator privileges or the
    // user enable Developer Mode on Windows 10+ to create symbolic links.
    def linkOrCopy(outPath: Path): Path =
      Retry:
        if Files.isDirectory(outPath, LinkOption.NOFOLLOW_LINKS) then IO.delete(outPath.toFile())
        val staged =
          outPath.resolveSibling(s".${outPath.getFileName}.${java.util.UUID.randomUUID()}.tmp")
        try
          stageLinkOrCopy(outPath, staged)
          Files.move(staged, outPath, StandardCopyOption.ATOMIC_MOVE)
        finally Files.deleteIfExists(staged)
    def stageLinkOrCopy(outPath: Path, staged: Path): Path =
      if symlinkSupported.get() && !copyOnRestore(outPath) && Files.exists(casFile) then
        try Files.createSymbolicLink(staged, casFile)
        catch
          case e: FileSystemException =>
            val msg = Option(e.getMessage).getOrElse("")
            val isSymlinkNotSupported =
              msg.contains("privilege") ||
                msg.contains("Operation not permitted") ||
                msg.contains("A required privilege is not held")
            if isSymlinkNotSupported then
              if Util.isWindows then
                scala.Console.err.println(
                  "[info] failed to a create symbolic link. consider enabling Developer Mode"
                )
              symlinkSupported.set(false)
            copyFile(staged)
      else copyFile(staged)
    def writeFileAndNotify(outPath: Path): Path =
      Option(outPath.getParent()).foreach(parent => IO.createDirectory(parent.toFile()))
      val result = linkOrCopy(outPath)
      afterFileWrite(ref, result, outputDirectory)
      result
    val resolvedPath = requireWithinBase(
      outputDirectory,
      converter.toPath(ref) match
        case p if p.isAbsolute => p
        case p                 => outputDirectory.resolve(p),
      ref
    )
    resolvedPath match
      case p if !Files.exists(p) =>
        // println(s"- syncFile: $p does not exist")
        writeFileAndNotify(p)
      case p =>
        try
          if Digest.sameDigest(p, d) then
            val result =
              if copyOnRestore(p) then if Files.isSymbolicLink(p) then linkOrCopy(p) else p
              else if symlinkSupported.get() && !Files.isSymbolicLink(p) then linkOrCopy(p)
              else p
            afterFileUpToDate(ref, result, outputDirectory)
            result
          else
            // println(s"- syncFile: $p has different digest")
            writeFileAndNotify(p)
        catch
          // in theory, Fies.exists(...) should have caught this,
          // but in practice, NoSuchFileException is thrown often
          case _: NoSuchFileException =>
            writeFileAndNotify(p)
    end match
  end syncFile

  /**
   * Emulate virtual side effects.
   */
  def afterFileWrite(ref: HashedVirtualFileRef, path: Path, outputDirectory: Path): Unit =
    if path.toString().endsWith(ActionCache.dirZipExt) then unpackageDirZip(path, outputDirectory)
    else ()

  /** Re-extract a dirzip whose extracted directory is missing: one stat on the warm path. */
  private def afterFileUpToDate(
      ref: HashedVirtualFileRef,
      path: Path,
      outputDirectory: Path
  ): Unit =
    if path.toString().endsWith(ActionCache.dirZipExt) then
      val dirPath = Paths.get(path.toString.dropRight(ActionCache.dirZipExt.size))
      if !Files.isDirectory(dirPath) then Util.ignoreResult(unpackageDirZip(path, outputDirectory))

  /**
   * Given a dirzip, unzip it in a temp directory, and sync each items to the outputDirectory.
   */
  private def unpackageDirZip(dirzip: Path, outputDirectory: Path): Path =
    val dirPath = Paths.get(dirzip.toString.dropRight(ActionCache.dirZipExt.size))
    IO.createDirectory(dirPath.toFile())
    val allPaths = mutable.Set(
      FileTreeView.default
        .list(dirPath.toGlob / ** / "*")
        .withFilter(!_._2.isDirectory)
        .map(_._1)*
    )
    def doSync(ref: HashedVirtualFileRef, in: Path): Unit =
      val d = Digest(ref)
      val casFile = putBlob(in, d)
      syncFile(ref, casFile, outputDirectory)
    IO.withTemporaryDirectory: tempDir =>
      IO.unzip(dirzip.toFile(), tempDir)
      val mPath = (tempDir / ActionCache.manifestFileName).toPath()
      if !Files.exists(mPath) then sys.error(s"manifest is missing from $dirzip")
      // manifest contains the list of files in the dirzip, and their hashes
      val m = ActionCache.manifestFromFile(mPath)
      m.outputFiles.foreach: ref =>
        val currentItem = requireWithinBase(outputDirectory, converter.toPath(ref), ref)
        val shortPath = outputDirectory.relativize(currentItem).toString
        allPaths.remove(currentItem)
        val d = Digest(ref)
        def tempPath = tempDir.toPath.resolve(shortPath)
        currentItem match
          case p if !Files.exists(p)        => doSync(ref, tempPath)
          case p if Digest.sameDigest(p, d) =>
            if Files.isSymbolicLink(p) && copyOnRestore(p) then doSync(ref, tempPath)
          case p =>
            IO.delete(p.toFile())
            doSync(ref, tempPath)
    // sync deleted files
    allPaths.foreach: path =>
      IO.delete(path.toFile())
    dirPath
  end unpackageDirZip

  override def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef] =
    parBlobs(refs)
      .flatMap: r =>
        try
          val digest = Digest(r)
          val casFile = toCasFile(digest)
          if isCompleteBlob(casFile, digest) then Some(r)
          else None
        // Digest(r) can throw NoSuchFileException
        catch case _: NoSuchFileException => None
      .seq
end DiskActionCacheStore

object DiskActionCacheStore:
  /**
   * Whether a restored output must be a writable copy rather than a link into the read-only CAS.
   * SemanticDB writers, the semanticdb-scalac plugin and Scala 3's -Xsemanticdb, overwrite their
   * previous output in place, and Zinc does not move it aside since it is not a class file.
   */
  private[sbt] def copyOnRestore(path: Path): Boolean =
    path.getFileName.toString.endsWith(".semanticdb")

  private val writePermissions: Set[PosixFilePermission] = Set(
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.GROUP_WRITE,
    PosixFilePermission.OTHERS_WRITE,
  )
  private val blobTaskSupport: ForkJoinTaskSupport =
    ForkJoinTaskSupport(
      java.util.concurrent.ForkJoinPool(
        math.min(64, Runtime.getRuntime().availableProcessors() * 4)
      )
    )
end DiskActionCacheStore
