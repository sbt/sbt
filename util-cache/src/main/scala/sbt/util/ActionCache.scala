/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.util

import java.io.{ File, PrintWriter }
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, NoSuchFileException, Path, Paths }
import java.util.concurrent.atomic.AtomicInteger
import sbt.internal.util.{
  ActionCacheEvent,
  CacheEventLog,
  MessageOnlyException,
  SpawnExec,
  SpawnInput,
  StringVirtualFile1
}
import sbt.io.syntax.*
import sbt.io.IO
import sbt.internal.io.Retry
import sbt.io.IO.Implicits.zipContext
import sbt.nio.file.{ **, FileTreeView }
import sbt.nio.file.syntax.*
import sbt.util.CacheImplicits
import scala.reflect.ClassTag
import scala.annotation.{ meta, tailrec, StaticAnnotation }
import scala.collection.concurrent.TrieMap
import scala.collection.mutable
import scala.util.control.NonFatal
import sjsonnew.{ HashWriter, JsonFormat }
import sjsonnew.support.scalajson.unsafe.{ CompactPrinter, Converter, Parser, PrettyPrinter }
import scala.quoted.{ Expr, FromExpr, ToExpr, Quotes }
import xsbti.{ CompileFailed, FileConverter, HashedVirtualFileRef, VirtualFile, VirtualFileRef }

object ActionCache:
  private[sbt] val dirZipExt = ".sbtdir.zip"
  private[sbt] val manifestFileName = "sbtdir_manifest.json"
  private[sbt] val failureFileName = "failure.json"
  private[sbt] val failureExitCode = 1
  private[sbt] var execLog: Option[PrintWriter] = None
  private[sbt] def setExecLog(log: Path): PrintWriter =
    val writer = PrintWriter(log.toFile, "UTF-8")
    execLog = Option(writer)
    writer

  /** Internal state used for clean support. */
  private[sbt] enum ScopeInvalidation:
    /** Set by clean. */
    case Invalidated(cycle: Int)

    /** Set by running a cached task. */
    case Pending

  private[sbt] val commandCycle = new AtomicInteger(0)
  private[sbt] val invalidatedScopes: TrieMap[String, ScopeInvalidation] =
    TrieMap.empty

  /**
   * This is a key function that drives remote caching.
   * This is intended to be called from the cached task macro for the most part.
   *
   * - key: This represents the input key for this action, typically consists
   *   of all the input into the action. For the purpose of caching,
   *   all we need from the input is to generate some hash value.
   * - codeContentHash: This hash represents the Scala code of the task.
   *   Even if the input tasks are the same, the code part needs to be tracked.
   * - extraHash: Extra hash for cache invalidation (combined with config.cacheVersion).
   * - tags: Tags to track cache level.
   * - config: The configuration that's used to store where the cache backends are.
   *   config.cacheVersion is incorporated into the cache key to allow global invalidation.
   * - action: The actual action to be cached.
   */
  def cache[I: HashWriter, O: JsonFormat](
      key: I,
      codeContentHash: Digest,
      extraHash: Digest,
      tags: List[CacheLevelTag],
      config: BuildWideCacheConfiguration,
  )(
      action: I => InternalActionResult[O],
  ): O = cache(taskName = "", key, codeContentHash, extraHash, tags, config)(action)

  /**
   * This is a key function that drives remote caching.
   * This is intended to be called from the cached task macro for the most part.
   *
   * - taskName: Slash representation of the current task.
   * - key: This represents the input key for this action, typically consists
   *   of all the input into the action. For the purpose of caching,
   *   all we need from the input is to generate some hash value.
   * - codeContentHash: This hash represents the Scala code of the task.
   *   Even if the input tasks are the same, the code part needs to be tracked.
   * - extraHash: Extra hash for cache invalidation (combined with config.cacheVersion).
   * - tags: Tags to track cache level.
   * - config: The configuration that's used to store where the cache backends are.
   *   config.cacheVersion is incorporated into the cache key to allow global invalidation.
   * - action: The actual action to be cached.
   */
  def cache[I: HashWriter, O: JsonFormat](
      taskName: String,
      key: I,
      codeContentHash: Digest,
      extraHash: Digest,
      tags: List[CacheLevelTag],
      config: BuildWideCacheConfiguration,
  )(
      action: I => InternalActionResult[O],
  ): O =
    import config.*

    lazy val inputDigest = mkInput(key, codeContentHash, extraHash, cacheVersion)

    def cacheFailure(e: CompileFailed): Nothing =
      // Cache the failure so subsequent builds don't re-run failed compilation
      // This fixes https://github.com/sbt/sbt/issues/7662
      // Use the same input digest as success, distinguished by exitCode
      cacheEventLog.append(ActionCacheEvent.OnsiteTask)
      val cachedFailure = CachedCompileFailure.fromException(e)
      val json = Converter.toJsonUnsafe(cachedFailure)
      val valuePath = mkValuePath(inputDigest)
      val failureFile = StringVirtualFile1(valuePath, CompactPrinter(json))
      store.put(
        UpdateActionResultRequest(inputDigest, Vector(failureFile), exitCode = failureExitCode)
      )
      throw e

    def organicTask: O =
      // run action(...) and combine the newResult with outputs
      val InternalActionResult(result, outputs) =
        try action(key): @unchecked
        catch
          case e: CompileFailed =>
            if CachedCompileFailure.hasSufficientInfo(e) && !hasNoStore(store) then cacheFailure(e)
            else
              cacheEventLog.append(ActionCacheEvent.OnsiteTask)
              throw e
          case e: Exception =>
            cacheEventLog.append(ActionCacheEvent.Error)
            logExec(
              SpawnExec(input = spawnInput, cacheHit = false, exitCode = 1)
            )
            throw e
      try
        lazy val json = Converter.toJsonUnsafe(result)
        val normalizedOutputDir = outputDirectory.toAbsolutePath.normalize()
        lazy val uncacheableOutputs =
          outputs.filter(f =>
            f match
              case vf if vf.id.endsWith(ActionCache.dirZipExt) =>
                false
              case _ =>
                val outputPath = fileConverter.toPath(f).toAbsolutePath.normalize()
                !outputPath.startsWith(normalizedOutputDir)
          )
        if hasNoStore(store) then
          cacheEventLog.append(ActionCacheEvent.OnsiteTask)
          result
        else if uncacheableOutputs.nonEmpty then
          cacheEventLog.append(ActionCacheEvent.Error)
          logger.error(
            s"Cannot cache task because its output files are outside the output directory: \n" +
              uncacheableOutputs.mkString("  - ", "\n  - ", "")
          )
          result
        else
          cacheEventLog.append(ActionCacheEvent.OnsiteTask)
          val valuePath = mkValuePath(inputDigest)
          val valueFile = StringVirtualFile1(valuePath, CompactPrinter(json))
          val newOutputs = Vector(valueFile) ++ outputs.toVector
          store.put(UpdateActionResultRequest(inputDigest, newOutputs, exitCode = 0)) match
            case Right(cachedResult) =>
              store.syncBlobs(cachedResult.outputFiles, outputDirectory)
              logExec(
                SpawnExec(
                  input = spawnInput,
                  cacheHit = false,
                  exitCode = 0,
                  outputs = cachedResult.outputFiles,
                )
              )
              result
            case Left(e) => throw e
        end if
      catch
        case NonFatal(e) =>
          logger.debug(s"Skipping cache storage due to error: ${e.getMessage}")
          cacheEventLog.append(ActionCacheEvent.Error)
          result
      end try
    end organicTask

    def spawnInput = SpawnInput(
      digest = inputDigest,
      codeContentHash = codeContentHash,
      extraHash = extraHash,
      cacheVersion = if cacheVersion != 0 then Some(cacheVersion) else None,
      str = Some(key.toString()),
    )
    inline def logExec(inline event: SpawnExec): Unit =
      execLog.foreach: log =>
        logEvent(event, log)
    // Single cache lookup - use exitCode to distinguish success from failure
    getWithFailure(taskName, inputDigest, tags, config) match
      case Right((value, result)) =>
        logExec(
          SpawnExec(
            input = spawnInput,
            cacheHit = true,
            exitCode = result.exitCode,
            outputs = result.outputFiles,
            origin = result.origin,
          )
        )
        value
      case Left(Some((failure, result)))
          if CachedCompileFailure.hasSufficientInfo(failure.toException) =>
        config.cacheEventLog.append(ActionCacheEvent.Found("cached-failure"))
        val rebased = failure.rebase(fileConverter)
        // Replay problems to the logger so users see the cached errors/warnings
        rebased.replay(config.logger)
        logExec(
          SpawnExec(
            input = spawnInput,
            cacheHit = true,
            exitCode = Some(1),
            outputs = Vector.empty,
            origin = result.origin,
          )
        )
        throw rebased.toException
      case Left(_) => organicTask
    end match
  end cache

  private[sbt] def hasNoStore(store: ActionCacheStore): Boolean =
    store match
      case a: AggregateActionCacheStore => a.stores.isEmpty
      case _                            => false

  private[sbt] def sameStores(a: ActionCacheStore, b: ActionCacheStore): Boolean =
    (a eq b) || ((a, b) match
      case (x: AggregateActionCacheStore, y: AggregateActionCacheStore) =>
        x.stores.size == y.stores.size && x.stores.lazyZip(y.stores).forall(sameStores)
      case (x: ReadOnlyCacheStore, y: ReadOnlyCacheStore) =>
        sameStores(x.underlying, y.underlying)
      case _ => false)

  /**
   * Retrieves the cached value or failure with a single cache lookup.
   * Returns Right(value) for cached success, Left(Some((failure, result))) for cached failure,
   * or Left(None) for cache miss.
   */
  private def getWithFailure[O: JsonFormat](
      taskName: String,
      inputDigest: => Digest,
      tags: List[CacheLevelTag],
      config: BuildWideCacheConfiguration,
  ): Either[Option[(CachedCompileFailure, ActionResult)], (O, ActionResult)] =
    if markScopePending(taskName) || hasNoStore(config.store) then Left(None)
    else getWithFailure0(inputDigest, tags, config)

  private def getWithFailure0[O: JsonFormat](
      inputDigest: Digest,
      tags: List[CacheLevelTag],
      config: BuildWideCacheConfiguration,
  ): Either[Option[(CachedCompileFailure, ActionResult)], (O, ActionResult)] =
    import config.store
    def valueFromStr(str: String, origin: Option[String]): O =
      config.cacheEventLog.append(ActionCacheEvent.Found(origin.getOrElse("unknown")))
      val json = Parser.parseUnsafe(str)
      Converter.fromJsonUnsafe[O](json)

    def failureFromStr(str: String): CachedCompileFailure =
      val json = Parser.parseUnsafe(str)
      Converter.fromJsonUnsafe[CachedCompileFailure](json)

    def parseCachedValue(
        str: String,
        result: ActionResult,
        isFailure: Boolean,
    ): Option[Either[Option[(CachedCompileFailure, ActionResult)], (O, ActionResult)]] =
      try
        if isFailure then Some(Left(Some((failureFromStr(str), result))))
        else Some(Right((valueFromStr(str, result.origin), result)))
      catch case _: Exception => None

    findActionResult(inputDigest, config) match
      case Right(result) =>
        try
          val isFailure = result.exitCode.contains(failureExitCode)
          // syncBlobs skips an output whose blob is gone from the store. Such a hit cannot be
          // served: the outputs it would not sync are whatever the output directory held before.
          val missing = result.outputFiles.size - store.findBlobs(result.outputFiles).size
          if missing > 0 then
            config.logger.debug(s"Ignoring cache hit with $missing blobs missing, will recompute")
            Left(None)
          else
            val paths = store.syncBlobs(result.outputFiles, config.outputDirectory)
            result.contents.headOption match
              case Some(head) =>
                val str = String(head.array(), StandardCharsets.UTF_8)
                parseCachedValue(str, result, isFailure).getOrElse(Left(None))
              case _ =>
                if paths.isEmpty || paths.size != result.outputFiles.size then Left(None)
                else
                  val str = IO.read(paths.head.toFile())
                  parseCachedValue(str, result, isFailure).getOrElse(Left(None))
        catch
          case NonFatal(e) =>
            config.logger.debug(
              s"Ignoring cache retrieval failure, will recompute: ${e.getMessage}"
            )
            Left(None)
      case Left(_) => Left(None)
    end match
  end getWithFailure0

  /**
   * Retrieves the cached value.
   */
  def get[I: HashWriter, O: JsonFormat](
      key: I,
      codeContentHash: Digest,
      extraHash: Digest,
      tags: List[CacheLevelTag],
      config: BuildWideCacheConfiguration,
  ): Option[O] =
    val inputDigest = mkInput(key, codeContentHash, extraHash, config.cacheVersion)
    getWithFailure(taskName = "", inputDigest, tags, config) match
      case Right(value) => Some(value._1)
      case Left(_)      => None

  private final val maxRestoreBatchEntries = 64
  private final val maxRestoreBatchBytes = 512L * 1024L

  /** Restores prefetched results in bounded batches, returning decoded `(key, value)` pairs. */
  private[sbt] def restoreBatch[K, O: JsonFormat](
      entries: Seq[(K, ActionResult)],
      config: BuildWideCacheConfiguration,
  ): Vector[(K, O)] =
    import config.{ cacheEventLog, logger, outputDirectory, store }
    def blobKey(ref: HashedVirtualFileRef): (String, String) = (ref.id(), ref.contentHashStr())
    def decode(result: ActionResult, syncedByKey: Map[(String, String), Path]): Option[O] =
      try
        val strOpt =
          result.contents.headOption
            .map(buf => StandardCharsets.UTF_8.decode(buf.duplicate()).toString)
            .orElse:
              result.outputFiles.headOption
                .flatMap(r => syncedByKey.get(blobKey(r)))
                .map(p => IO.read(p.toFile()))
        strOpt.map: str =>
          val value = Converter.fromJsonUnsafe[O](Parser.parseUnsafe(str))
          cacheEventLog.append(ActionCacheEvent.Found(result.origin.getOrElse("unknown")))
          value
      catch
        case NonFatal(e) =>
          logger.debug(s"Ignoring cache retrieval failure, will recompute: ${e.getMessage}")
          None

    def restoreSingle(entry: (K, ActionResult)): Option[(K, O)] =
      val (k, result) = entry
      try
        val found = store.findBlobs(result.outputFiles).iterator.map(blobKey).toSet
        if !result.outputFiles.forall(r => found.contains(blobKey(r))) then None
        else
          val paths = store.syncBlobs(result.outputFiles, outputDirectory)
          if paths.size != result.outputFiles.size then None
          else
            val synced = result.outputFiles.iterator.map(blobKey).zip(paths.iterator).toMap
            decode(result, synced).map(k -> _)
      catch
        case NonFatal(e) =>
          logger.debug(s"Ignoring cache retrieval failure, will recompute: ${e.getMessage}")
          None

    val valid = entries.iterator
      .filter((_, res) => !res.exitCode.contains(failureExitCode) && res.outputFiles.nonEmpty)
      .toVector
    if valid.isEmpty || hasNoStore(store) then Vector.empty
    else
      try
        val present = store.findBlobs(valid.flatMap(_._2.outputFiles)).iterator.map(blobKey).toSet
        val complete =
          valid.filter((_, res) => res.outputFiles.forall(r => present.contains(blobKey(r))))
        chunkRestoreEntries(complete).flatMap: batch =>
          try
            val refs = batch.flatMap(_._2.outputFiles)
            val paths = store.syncBlobs(refs, outputDirectory)
            if paths.size != refs.size then batch.flatMap(restoreSingle)
            else
              val synced = refs.iterator.map(blobKey).zip(paths.iterator).toMap
              batch.flatMap((k, res) => decode(res, synced).map(k -> _))
          catch
            case NonFatal(e) =>
              logger.debug(s"Batched cache sync failed, falling back per entry: ${e.getMessage}")
              batch.flatMap(restoreSingle)
      catch
        case NonFatal(e) =>
          logger.debug(s"Batched cache restore failed, falling back per entry: ${e.getMessage}")
          valid.flatMap(restoreSingle)
    end if
  end restoreBatch

  private[sbt] def chunkRestoreEntries[K](
      entries: Vector[(K, ActionResult)]
  ): Vector[Vector[(K, ActionResult)]] =
    val (done, current, _) =
      entries.foldLeft(
        (Vector.empty[Vector[(K, ActionResult)]], Vector.empty[(K, ActionResult)], 0L)
      ):
        case ((acc, cur, bytes), entry) =>
          val entryBytes = entry._2.outputFiles.iterator.map(_.sizeBytes()).sum
          if cur.nonEmpty &&
            (cur.size >= maxRestoreBatchEntries || bytes + entryBytes > maxRestoreBatchBytes)
          then (acc :+ cur, Vector(entry), entryBytes)
          else (acc, cur :+ entry, bytes + entryBytes)
    if current.nonEmpty then done :+ current else done

  /**
   * Checks if the ActionResult exists in the cache.
   */
  def exists[I: HashWriter](
      key: I,
      codeContentHash: Digest,
      extraHash: Digest,
      config: BuildWideCacheConfiguration,
  ): Boolean = exists(taskName = "", key, codeContentHash, extraHash, config)

  /**
   * Checks if the ActionResult exists in the cache,
   * treating it as absent when `taskName` falls under a scope invalidated by `clean`.
   */
  def exists[I: HashWriter](
      taskName: String,
      key: I,
      codeContentHash: Digest,
      extraHash: Digest,
      config: BuildWideCacheConfiguration,
  ): Boolean =
    !markScopePending(taskName) && {
      val inputDigest = mkInput(key, codeContentHash, extraHash, config.cacheVersion)
      findActionResult(inputDigest, config).isRight
    }

  inline private[sbt] def findActionResult(
      inputDigest: Digest,
      config: BuildWideCacheConfiguration,
  ): Either[Throwable, ActionResult] =
    // val logger = config.logger
    CacheImplicits.setCacheSize(config.localDigestCacheByteSize)
    val getRequest =
      GetActionResultRequest(
        inputDigest,
        inlineStdout = false,
        inlineStderr = false,
        Vector(mkValuePath(inputDigest))
      )
    config.store.get(getRequest)

  inline private[sbt] def findActionResult[I: HashWriter](
      key: I,
      codeContentHash: Digest,
      extraHash: Digest,
      config: BuildWideCacheConfiguration,
  ): Either[Throwable, ActionResult] =
    // val logger = config.logger
    CacheImplicits.setCacheSize(config.localDigestCacheByteSize)
    val inputDigest = mkInput(key, codeContentHash, extraHash, config.cacheVersion)
    val getRequest =
      GetActionResultRequest(
        inputDigest,
        inlineStdout = false,
        inlineStderr = false,
        Vector(mkValuePath(inputDigest))
      )
    config.store.get(getRequest)

  private[sbt] def mkInput[I: HashWriter](
      key: I,
      codeContentHash: Digest,
      extraHash: Digest,
      cacheVersion: Long,
  ): Digest =
    // Hashing serializes every task input; surface a missing input file directly rather than as an
    // opaque serialization failure that buries it.
    val inputDigest = Retry(
      try DigestHasher.hashUnsafe[I](key)
      catch
        case NonFatal(t) =>
          findMissingFile(t) match
            case Some(path) =>
              throw MessageOnlyException(s"file referenced by the build does not exist: $path")
            case None => throw t
      ,
      2,
      classOf[MessageOnlyException]
    )
    Digest.sha256Hash(
      (Vector(
        codeContentHash,
        inputDigest,
        extraHash
      ) ++ {
        if cacheVersion == 0 then Vector.empty
        else Vector(Digest.dummy(cacheVersion))
      })*
    )
  end mkInput

  /** Walks `t`'s cause chain for a `NoSuchFileException`, returning the missing file's path. */
  @tailrec
  private[sbt] def findMissingFile(t: Throwable): Option[String] =
    t match
      case null                   => None
      case e: NoSuchFileException => Option(e.getFile)
      case _                      => findMissingFile(t.getCause)

  private[sbt] inline def mkValuePath(inputDigest: Digest): String =
    s"$${OUT}/value/${inputDigest}.json"

  def manifestFromFile(manifest: Path): Manifest =
    import sbt.internal.util.codec.ManifestCodec.given
    val json = Parser.parseFromFile(manifest.toFile()).get
    Converter.fromJsonUnsafe[Manifest](json)

  private val default2010Timestamp: Long = 1262304000000L

  /** Appends a declared output; called from code generated by the cached-task macro. */
  def registerOutput(
      vf: VirtualFile,
      outputs: mutable.ListBuffer[VirtualFile],
  ): VirtualFile =
    outputs += vf
    vf

  /**
   * Packages `dir` into a zip next to it, so the directory can be stored as a single blob.
   * Without a cache store there is nothing to store, so `dir` itself is returned unpackaged,
   * and a zip left by an earlier run is deleted since it no longer describes `dir`.
   */
  def packageDirectory(dir: VirtualFileRef, config: BuildWideCacheConfiguration): VirtualFile =
    if hasNoStore(config.store) then
      val dirPath = config.fileConverter.toPath(dir)
      Files.deleteIfExists(dirZipPath(dirPath))
      config.fileConverter.toVirtualFile(dirPath)
    else packageDirectory(dir, config.fileConverter, config.outputDirectory)

  /** The zip `packageDirectory` writes for `dirPath`, as a sibling of the directory itself. */
  def dirZipPath(dirPath: Path): Path =
    Paths.get(dirPath.toString + dirZipExt)

  def packageDirectory(
      dir: VirtualFileRef,
      conv: FileConverter,
      outputDirectory: Path,
  ): VirtualFile =
    import sbt.internal.util.codec.ManifestCodec.given
    val dirPath = conv.toPath(dir)
    // A restored output is a link into the CAS. Once its blob is gone the link dangles and can
    // neither be hashed nor packaged, so it is deleted: the task that reruns writes a fresh file
    // where one is still needed. The views disagree on the attributes of a dangling link, so the
    // check asks the filesystem; deleteIfExists tolerates another packager of the same directory
    // having removed the link first.
    val allPaths = FileTreeView.default
      .list(dirPath.toGlob / ** / "*")
      .flatMap: (p, attrs) =>
        if attrs.isDirectory then None
        else if !attrs.isRegularFile && !Files.exists(p) then
          Files.deleteIfExists(p)
          None
        else Some(p)
      .sortBy(_.toString())
    // create a manifest of files and their hashes here
    def makeManifest(manifestFile: Path): Unit =
      val vfs = (allPaths
        .map: p =>
          (conv.toVirtualFile(p): HashedVirtualFileRef))
        .toVector
      val manifest = Manifest(
        version = "0.1.0",
        outputFiles = vfs,
      )
      val str = CompactPrinter(Converter.toJsonUnsafe(manifest))
      IO.write(manifestFile.toFile(), str)
    IO.withTemporaryDirectory: tempDir =>
      val mPath = (tempDir / manifestFileName).toPath()
      makeManifest(mPath)
      val zipPath = dirZipPath(dirPath)
      val rebase: Path => Seq[(File, String)] =
        (p: Path) =>
          p match
            case p if p == dirPath => Nil
            case p if p == mPath   => (mPath.toFile() -> manifestFileName) :: Nil
            case f                 => (f.toFile() -> outputDirectory.relativize(f).toString) :: Nil
      // Create the zip in a temp directory to avoid overwriting the cache if `zipPath` is a symlink to the CAS
      val tempZipPath = (tempDir / (dirPath.getFileName.toString + dirZipExt)).toPath()
      IO.zipParallel(
        (allPaths ++ Seq(mPath)).flatMap(rebase),
        tempZipPath.toFile(),
        Some(default2010Timestamp)
      )
      // a parallel task reads this zip, and copyFile stages it and renames it into place
      IO.copyFile(tempZipPath.toFile, zipPath.toFile)

      conv.toVirtualFile(zipPath)
  end packageDirectory

  inline def actionResult[A1](inline value: A1): InternalActionResult[A1] =
    InternalActionResult(value, Nil)

  /**
   * Represents a value and output files, used internally by the macro.
   */
  class InternalActionResult[A1] private (
      val value: A1,
      val outputs: Seq[VirtualFile],
  )
  end InternalActionResult
  object InternalActionResult:
    def apply[A1](value: A1, outputs: Seq[VirtualFile]): InternalActionResult[A1] =
      new InternalActionResult(value, outputs)
    private[sbt] def unapply[A1](r: InternalActionResult[A1]): Option[(A1, Seq[VirtualFile])] =
      Some(r.value, r.outputs)
  end InternalActionResult

  private[sbt] def logEvent(event: SpawnExec, log: PrintWriter): Unit =
    import sbt.internal.util.codec.SpawnCodec.given
    val json = Converter.toJsonUnsafe(event)
    val s = PrettyPrinter(json)
    log.println(s)
    log.flush()

  /** Marks prefix so that subsequent cache lookups for a `taskName` starting with it are skipped. */
  private[sbt] def invalidateScope(prefix: String): Unit =
    if prefix.nonEmpty then
      invalidatedScopes.update(prefix, ScopeInvalidation.Invalidated(commandCycle.get))

  /** Checks whether `taskName` falls under a scope invalidated by `clean`. */
  private[sbt] def markScopePending(taskName: String): Boolean =
    taskName.nonEmpty && (invalidatedScopes.keys.exists: prefix =>
      taskName.startsWith(prefix) && {
        invalidatedScopes(prefix) match
          case ScopeInvalidation.Invalidated(n) if n < commandCycle.get =>
            invalidatedScopes.update(prefix, ScopeInvalidation.Pending)
          case _ => ()
        true
      })

  /** Removes every `Pending` scope prefix; called after each command finishes running. */
  private[sbt] def agePendingScopes(): Unit =
    commandCycle.incrementAndGet()
    invalidatedScopes.foreach: (prefix, state) =>
      if state == ScopeInvalidation.Pending then invalidatedScopes.remove(prefix)

end ActionCache

class BuildWideCacheConfiguration(
    val store: ActionCacheStore,
    val outputDirectory: Path,
    val fileConverter: FileConverter,
    val logger: Logger,
    val cacheEventLog: CacheEventLog,
    val localDigestCacheByteSize: Long,
    val cacheVersion: Long,
):
  def this(
      store: ActionCacheStore,
      outputDirectory: Path,
      fileConverter: FileConverter,
      logger: Logger,
      cacheEventLog: CacheEventLog,
  ) =
    this(
      store,
      outputDirectory,
      fileConverter,
      logger,
      cacheEventLog,
      CacheImplicits.defaultLocalDigestCacheByteSize,
      0L,
    )

  def this(
      store: ActionCacheStore,
      outputDirectory: Path,
      fileConverter: FileConverter,
      logger: Logger,
      cacheEventLog: CacheEventLog,
      localDigestCacheByteSize: Long,
  ) =
    this(
      store,
      outputDirectory,
      fileConverter,
      logger,
      cacheEventLog,
      localDigestCacheByteSize,
      0L,
    )

  override def toString(): String =
    s"BuildWideCacheConfiguration(store = $store, outputDirectory = $outputDirectory)"
end BuildWideCacheConfiguration

object Uncached:
  /**
   * Marker function to make the task uncached.
   */
  def apply[A1](a: A1): A1 = a

@meta.getter
class cacheLevel(
    include: Array[CacheLevelTag],
) extends StaticAnnotation

enum CacheLevelTag:
  case Local
  case Remote

  /**
   * The task is not cached, so it runs every time,
   * but its value still takes part in the cache key of the tasks that read it.
   */
  case InputOnly
end CacheLevelTag

object CacheLevelTag:
  private[sbt] val all: Array[CacheLevelTag] = Array(CacheLevelTag.Local, CacheLevelTag.Remote)

  private[sbt] def isStored(tags: Seq[CacheLevelTag]): Boolean =
    tags.exists(_ != CacheLevelTag.InputOnly)

  private[sbt] def storedLevels(tags: Seq[CacheLevelTag]): Set[CacheLevelTag] =
    val stored = tags.filterNot(_ == CacheLevelTag.InputOnly).toSet
    if stored.isEmpty then all.toSet else stored

  given CacheLevelTagToExpr: ToExpr[CacheLevelTag] with
    def apply(tag: CacheLevelTag)(using Quotes): Expr[CacheLevelTag] =
      tag match
        case CacheLevelTag.Local     => '{ CacheLevelTag.Local }
        case CacheLevelTag.Remote    => '{ CacheLevelTag.Remote }
        case CacheLevelTag.InputOnly => '{ CacheLevelTag.InputOnly }

  given CacheLevelTagFromExpr: FromExpr[CacheLevelTag] with
    def unapply(expr: Expr[CacheLevelTag])(using Quotes): Option[CacheLevelTag] =
      expr match
        case '{ CacheLevelTag.Local }     => Some(CacheLevelTag.Local)
        case '{ CacheLevelTag.Remote }    => Some(CacheLevelTag.Remote)
        case '{ CacheLevelTag.InputOnly } => Some(CacheLevelTag.InputOnly)
        case _                            => None
end CacheLevelTag
