/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package internal

import java.io.File
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ Files, Path }
import java.util.concurrent.{ ConcurrentHashMap, ForkJoinPool }
import Keys.{ fileConverter, fullClasspath, streams }
import sbt.Def.Initialize
import sbt.internal.inc.Analysis
import sbt.internal.util.{ ActionCacheEvent, Attributed, StringVirtualFile1 }
import sbt.internal.util.Types.const
import sbt.io.{ GlobFilter, IO, NameFilter }
import sbt.nio.FileStamp
import sbt.protocol.testing.TestResult
import sbt.std.TaskExtra.*
import sbt.util.{
  ActionCache,
  ActionResult,
  BuildWideCacheConfiguration,
  Digest,
  DigestHasher,
  Logger,
  UpdateActionResultRequest
}
import sbt.util.CacheImplicits
import sbt.util.CacheImplicits.given
import scala.collection.concurrent
import scala.collection.mutable
import scala.collection.parallel.CollectionConverters.*
import scala.collection.parallel.ForkJoinTaskSupport
import scala.util.DynamicVariable
import scala.util.control.NonFatal
import xsbti.{ FileConverter, HashedVirtualFileRef, VirtualFileRef }

object IncrementalTest:
  private val cacheTestResultOverride = DynamicVariable[Option[Boolean]](None)
  private val activeSession = DynamicVariable[Option[CacheLookupSession]](None)

  private val lookupTaskSupport: ForkJoinTaskSupport =
    ForkJoinTaskSupport(
      new ForkJoinPool(math.min(32, math.max(8, Runtime.getRuntime().availableProcessors() * 4)))
    )

  private[sbt] final class CacheLookupSession:
    @volatile private var recorded: Option[
      (Map[String, Digest], BuildWideCacheConfiguration, Seq[String], Map[String, ActionResult])
    ] = None

    def record(
        digests: Map[String, Digest],
        config: BuildWideCacheConfiguration,
        options: Seq[String],
        hits: Map[String, ActionResult],
    ): Unit =
      recorded = Some((digests, config, options, hits))

    def reuse(
        digests: Map[String, Digest],
        config: BuildWideCacheConfiguration,
        options: Seq[String],
    ): Option[Map[String, ActionResult]] =
      recorded.collect:
        case (d, c, opts, hits)
            if ((d eq digests) || d == digests) && ActionCache.sameStores(c.store, config.store) &&
              c.cacheVersion == config.cacheVersion && opts == options =>
          hits
  end CacheLookupSession

  private[sbt] def withCacheTestResult[A](enabled: Boolean)(f: => A): A =
    cacheTestResultOverride.withValue(Some(enabled))(f)

  private[sbt] def withCacheLookupSession[A](enabled: Boolean)(f: => A): (A, CacheLookupSession) =
    val session = new CacheLookupSession
    val result =
      cacheTestResultOverride.withValue(Some(enabled)):
        activeSession.withValue(Some(session))(f)
    (result, session)

  private[sbt] def lookupCachedResults(
      digests: Map[String, Digest],
      config: BuildWideCacheConfiguration,
      taskName: String,
      candidateNames: Seq[String],
      frameworkOptions: Seq[String],
      cacheTestResult: Boolean,
  ): Map[String, ActionResult] =
    if !cacheTestResult || candidateNames.isEmpty || ActionCache.hasNoStore(config.store) ||
      ActionCache.markScopePending(taskName)
    then Map.empty
    else
      def lookupOne(name: String): Option[(String, ActionResult)] =
        digests
          .get(name)
          .flatMap: ts =>
            val input = cacheInput(ts, frameworkOptions)
            val inputDigest = ActionCache.mkInput(input._1, input._2, input._3, config.cacheVersion)
            ActionCache.findActionResult(inputDigest, config).toOption.map(name -> _)
      if candidateNames.size == 1 then lookupOne(candidateNames.head).toMap
      else
        val par = candidateNames.par
        par.tasksupport = lookupTaskSupport
        par.flatMap(lookupOne).seq.toMap

  private[sbt] def filterForArgs(
      digests: Map[String, Digest],
      config: BuildWideCacheConfiguration,
      taskName: String,
      args: Seq[String],
  ): Seq[String => Boolean] =
    val cacheTestResult = cacheTestResultOverride.value.getOrElse(SysProp.cacheTestResult)
    val (pattern, options) =
      args.indexOf("--") match
        case idx if idx >= 0 =>
          val (s1, s2) = args.splitAt(idx)
          (s1, s2.drop(1))
        case _ => (args, Nil)
    val filters = selectedFilter(pattern)
    val candidates =
      if !cacheTestResult then Vector.empty
      else digests.keysIterator.filter(name => filters.exists(_(name))).toVector
    val hits =
      lookupCachedResults(digests, config, taskName, candidates, options, cacheTestResult)
    activeSession.value.foreach(_.record(digests, config, options, hits))
    for filter <- filters
    yield (test: String) => filter(test) && !hits.contains(test)
  end filterForArgs

  def filterTask: Initialize[Task[Seq[String] => Seq[String => Boolean]]] =
    Def.task {
      val cp = (Keys.test / fullClasspath).value
      val digests = (Keys.definedTestDigests).value
      val config = Def.cacheConfiguration.value
      val taskName = Def.resolvedScopedStr.value
      args => filterForArgs(digests, config, taskName, args)
    }

  // cache the test digests against the fullClasspath.
  def definedTestDigestTask: Initialize[Task[Map[String, Digest]]] = Def.cachedTask {
    val s = (Keys.test / streams).value
    val cp = (Keys.test / fullClasspath).value
    val testNames = Keys.definedTests.value.map(_.name).toVector.distinct
    val opts = (Keys.test / Keys.testOptionDigests).value
    val converter = fileConverter.value
    val rds = Keys.resourceDigests.value
    val extra = Keys.extraTestDigests.value
    val stamper = ClassStamper(cp, converter)
    val scope = DigestHasher.hashUnsafe(Def.setting {
      val project = Keys.thisProject.value
      (
        project.id,
        fileConverter.value.toVirtualFileRef(project.base.toPath).id,
        Keys.configuration.value.name,
        Keys.platform.value,
      )
    }.value)
    val testDigestExtra = Vector(scope, externalClasspathDigest(cp)) ++ extra ++ rds ++ opts
    // TODO: Potentially do something about JUnit 5 and others which might not use class name
    Map((testNames.flatMap: name =>
      stamper.transitiveStamp(name, testDigestExtra, s.log) match
        case Some(ts) => Seq(name -> ts)
        case None     => Nil
    )*)
  }

  private[sbt] def externalClasspathDigest(
      classpath: Seq[Attributed[HashedVirtualFileRef]],
  ): Digest =
    val entries = classpath.iterator.collect:
      case entry if entry.get(Keys.analysis).isEmpty =>
        val ref = entry.data
        CacheImplicits.hashedVirtualFileRefToStr(ref).stripPrefix(s"${ref.id()}>")
    DigestHasher.hashUnsafe(entries.toVector)

  /**
   * The resource digests of this configuration and of the configurations on its classpath, also of
   * other projects, once per task. The classpath configuration can be another one.
   */
  def classpathResourceDigestsTask: Initialize[Task[Seq[Digest]]] =
    Def
      .task:
        (
          Keys.thisProjectRef.value,
          Keys.classpathConfiguration.value,
          Keys.configuration.value,
          Keys.settingsData.value,
          Keys.buildDependencies.value,
        )
      .flatMapTask: (ref, conf, self, data, deps) =>
        Def.value[Task[Seq[Digest]]]:
          val configs =
            ((ref, self.name) +: ClasspathImpl.interSort(ref, conf, data, deps)).distinct
          configs
            .map((p, c) => ClasspathImpl.getClasspath(Keys.ownResourceDigests, p, c, data))
            .distinct
            .join
            .map(_.flatten)

  /**
   * Digests of resources by their path on the classpath, as copyResources maps them, and content,
   * ordered by that path and then by the position of their resource directory.
   */
  def resourceDigests(stamps: Seq[(Path, FileStamp)], dirs: Seq[File]): Seq[Digest] =
    val sortedDirs = dirs.sorted
    def name(p: Path): String =
      sortedDirs.iterator
        .flatMap(IO.relativize(_, p.toFile))
        .nextOption()
        .getOrElse(p.getFileName.toString)
        .replace('\\', '/')
    def dirIndex(p: Path): Int =
      val i = dirs.indexWhere(d => p.startsWith(d.toPath))
      if i < 0 then dirs.size else i
    stamps
      .map((p, stamp) => (name(p), dirIndex(p), FileStamp.toDigest(p, stamp)))
      .sortBy((n, i, _) => (n, i))
      .map((n, _, d) => Digest.sha256Hash(Digest.sha256Hash(n.getBytes(UTF_8)), d))

  def extraTestDigestsTask: Initialize[Task[Seq[Digest]]] = Def.cachedTask {
    // by default this captures JVM version
    val extraInc = Keys.extraIncOptions.value
    // throw in any information useful for runtime invalidation
    val salt = s"""${extraInc.mkString(",")}
"""
    Vector(Digest.sha256Hash(salt.getBytes("UTF-8")))
  }

  /** Expands `...` to `**` in glob patterns. */
  def expandGlob(pattern: String): String = pattern.replace("...", "**")

  def selectedFilter(args: Seq[String]): Seq[String => Boolean] =
    def matches(nfs: Seq[NameFilter], s: String) = nfs.exists(_.accept(s))
    val (excludeArgs, includeArgs) = args.takeWhile(_ != "--").partition(_.startsWith("-"))
    val includeFilters = includeArgs.map(expandGlob).map(GlobFilter.apply)
    val excludeFilters = excludeArgs.map(_.substring(1)).map(expandGlob).map(GlobFilter.apply)
    (includeFilters, excludeArgs) match
      case (Nil, Nil) => Seq(const(true))
      case (Nil, _)   => Seq((s: String) => !matches(excludeFilters, s))
      case _          =>
        includeFilters.map(f => (s: String) => (f.accept(s) && !matches(excludeFilters, s)))

  private[sbt] def cacheInput(
      value: Digest,
      frameworkOptions: Seq[String]
  ): (Seq[String], Digest, Digest) = (frameworkOptions, value, Digest.zero)

  /**
   * Defined tests whose passing result was reused from the action cache in
   * the current run: selected by `selected` (same glob semantics as
   * `filterTask`), carrying a cached success for `frameworkOptions`, and not
   * re-executed (`executed` is the suite-name set of the run's
   * `Tests.Output.events`, which keeps this empty for `testOnly` /
   * `testFull` variants that rerun cached tests).
   */
  private[sbt] def cachedTestNames(
      digests: Map[String, Digest],
      config: BuildWideCacheConfiguration,
      taskName: String,
      executed: Set[String],
      selected: Seq[String],
      frameworkOptions: Seq[String],
      cacheTestResult: Boolean,
  ): Vector[String] =
    cachedTestResults(
      digests,
      config,
      taskName,
      executed,
      selected,
      frameworkOptions,
      cacheTestResult,
      prefetched = None,
    )._1

  private[sbt] def cachedTestResults(
      digests: Map[String, Digest],
      config: BuildWideCacheConfiguration,
      taskName: String,
      executed: Set[String],
      selected: Seq[String],
      frameworkOptions: Seq[String],
      cacheTestResult: Boolean,
      prefetched: Option[Map[String, ActionResult]],
  ): (Vector[String], Map[String, ActionResult]) =
    if !cacheTestResult then (Vector.empty, Map.empty)
    else
      val filters = selectedFilter(selected)
      prefetched match
        case Some(hits) =>
          val names = hits.keysIterator
            .filter(n => !executed.contains(n) && digests.contains(n) && filters.exists(_(n)))
            .toVector
            .sorted
          (names, hits)
        case None =>
          val candidates = digests.keysIterator
            .filter(name => !executed.contains(name) && filters.exists(_(name)))
            .toVector
          val hits =
            lookupCachedResults(digests, config, taskName, candidates, frameworkOptions, true)
          (hits.keysIterator.toVector.sorted, hits)
  end cachedTestResults

  private[sbt] def restoreCachedReports(
      reporters: Seq[TestStatusReporter],
      digests: Map[String, Digest],
      cached: Seq[String],
      hits: Map[String, ActionResult],
      config: BuildWideCacheConfiguration,
      frameworkOptions: Seq[String],
  ): Unit =
    reporters.foreach: r =>
      val reusable =
        if ((r.digests eq digests) || r.digests == digests) &&
          ActionCache.sameStores(r.cacheConfiguration.store, config.store) &&
          r.cacheConfiguration.cacheVersion == config.cacheVersion &&
          r.getArgs == frameworkOptions
        then hits
        else Map.empty[String, ActionResult]
      r.restoreReports(cached, reusable)

end IncrementalTest

private[sbt] case class TestStatusReporter(
    digests: Map[String, Digest],
    cacheConfiguration: BuildWideCacheConfiguration,
    reportListeners: Seq[JUnitXmlTestsListener],
) extends TestsListener:
  // int value to represent success
  private final val successfulTest = 0
  private var _args: Seq[String] = Nil
  private var _cacheTestResult: Boolean = SysProp.cacheTestResult
  def getArgs: Seq[String] = _args
  def setArguments(args: Seq[String]): Unit =
    _args = args
  def setCacheTestResult(enabled: Boolean): Unit =
    _cacheTestResult = enabled
  def doInit(): Unit = ()
  def startGroup(name: String): Unit = ()
  def testEvent(event: TestEvent): Unit = ()
  def endGroup(name: String, t: Throwable): Unit = ()

  /**
   * If the test has succeeded, record the fact that it has using its unique digest,
   * together with its reports, so we can skip the test later and restore the reports.
   */
  def endGroup(name: String, result: TestResult): Unit =
    if result == TestResult.Passed && _cacheTestResult then
      digests.get(name) match
        case Some(ts) =>
          val input = IncrementalTest.cacheInput(ts, getArgs)
          storeResult(input, reportPaths(name))
        case None => ()
    else ()

  private def reportPaths(name: String): Seq[Path] =
    val outDir = cacheConfiguration.outputDirectory.toAbsolutePath.normalize
    reportListeners
      .map(_.reportFile(name).toPath.toAbsolutePath.normalize)
      .filter(p => p.startsWith(outDir) && Files.isRegularFile(p))

  /** Stores unconditionally, since a cache hit here would restore stale reports over fresh ones. */
  private def storeResult(input: (Seq[String], Digest, Digest), reports: Seq[Path]): Unit =
    import cacheConfiguration.*
    try
      val inputDigest = ActionCache.mkInput(input._1, input._2, input._3, cacheVersion)
      val valueFile =
        StringVirtualFile1(ActionCache.mkValuePath(inputDigest), successfulTest.toString)
      val outputs = Vector(valueFile) ++ reports.map(cacheConfiguration.fileConverter.toVirtualFile)
      cacheEventLog.append(ActionCacheEvent.OnsiteTask)
      store.put(UpdateActionResultRequest(inputDigest, outputs, exitCode = Some(successfulTest)))
      ()
    catch case NonFatal(e) => logger.debug(s"Skipping test result storage: ${e.getMessage}")

  /** Restores the reports of suites reused from the cache, marked as cached. */
  def restoreReports(cachedNames: Seq[String]): Unit =
    restoreReports(cachedNames, Map.empty)

  def restoreReports(
      cachedNames: Seq[String],
      prefetched: Map[String, ActionResult],
  ): Unit =
    if reportListeners.nonEmpty && _cacheTestResult && cachedNames.nonEmpty &&
      !ActionCache.hasNoStore(cacheConfiguration.store)
    then
      val hits =
        if prefetched.nonEmpty then prefetched
        else
          IncrementalTest.lookupCachedResults(
            digests,
            cacheConfiguration,
            taskName = "",
            cachedNames,
            getArgs,
            cacheTestResult = true,
          )
      val entries = cachedNames.flatMap(name => hits.get(name).map(name -> _))
      ActionCache
        .restoreBatch[String, Int](entries, cacheConfiguration)
        .foreach: (name, _) =>
          try reportListeners.foreach(_.markCached(name))
          catch
            case NonFatal(e) =>
              cacheConfiguration.logger.debug(
                s"Ignoring test report marking failure for $name: ${e.getMessage}"
              )
  def doComplete(finalResult: TestResult): Unit = ()
end TestStatusReporter

private[sbt] object TestStatus:
  import java.util.Properties
  def read(f: File): concurrent.Map[String, Digest] =
    import scala.jdk.CollectionConverters.*
    val props = Properties()
    IO.load(props, f)
    val result = ConcurrentHashMap[String, Digest]()
    props.asScala.iterator.foreach { (k, v) => result.put(k, Digest(v)) }
    result.asScala

  def write(map: collection.Map[String, Digest], label: String, f: File): Unit =
    IO.writeLines(
      f,
      s"# $label" ::
        map.toList.sortBy(_._1).map { (k, v) =>
          s"$k=$v"
        }
    )
end TestStatus

/**
 * ClassStamper provides `transitiveStamp` method to calculate a unique
 * fingerprint, which will be used for runtime invalidation.
 */
class ClassStamper private[sbt] (
    analyses0: => Seq[Analysis],
    converter: FileConverter,
):
  def this(
      classpath: Seq[Attributed[HashedVirtualFileRef]],
      converter: FileConverter,
  ) =
    this(
      classpath
        .flatMap(a => BuildDef.extractAnalysis(a.metadata, converter))
        .collect { case analysis: Analysis => analysis },
      converter,
    )

  // Leaf digests (class bytecode hashes + library file digests) are interned to dense
  // ints so transitive digest sets can be held as bit sets: union is a word-parallel OR
  // and each member costs one bit instead of a 32-byte Digest.
  private val digestIds = mutable.HashMap.empty[Digest, Int]
  private val digestList = mutable.ArrayBuffer.empty[Digest]
  private def idOf(d: Digest): Int =
    digestIds.getOrElseUpdate(d, { val i = digestList.size; digestList += d; i })

  private val stamps = mutable.Map.empty[String, mutable.BitSet]
  // Memoizes the full transitive digest set per class name (excluding extraHashes), so the
  // re-entrant external-dep walk isn't recomputed for every reference. Mapping bits back to
  // digests and sorting is deferred to the root (`transitiveStamp`); intermediate results
  // are only ever OR-ed into another bit set, where order and identity are irrelevant.
  private val transitiveCache = mutable.Map.empty[String, mutable.BitSet]
  // Cached so by-name `analyses0` is only evaluated once
  private lazy val analyses = analyses0
  // Index of binary class name -> analyses that produce it, so a stamp can dispatch
  // straight to its owning analyses instead of scanning every analysis on the classpath.
  private lazy val analysesByProduct: Map[String, Seq[Analysis]] =
    val acc = mutable.HashMap.empty[String, mutable.ListBuffer[Analysis]]
    analyses.foreach: a =>
      a.relations.productClassName._2s.foreach: bin =>
        acc.getOrElseUpdate(bin, mutable.ListBuffer.empty) += a
    acc.iterator.map((k, v) => k -> v.toSeq).toMap
  // Memoized: virtualFileRefToDigest does a filesystem stat per call, and the same
  // library ref is referenced by many classes.
  private val vfDigests = mutable.Map.empty[VirtualFileRef, Digest]
  private def stampVf(vf: VirtualFileRef): Digest =
    vfDigests.getOrElseUpdate(vf, CacheImplicits.virtualFileRefToDigest(vf)(converter))

  /**
   * Given a classpath and a class name, this tries to create a SHA-256 digest.
   * @param javaClassName Java-enclded class name to stamp
   * @param extraHashes additional information to include into the returning digest
   */
  private[sbt] def transitiveStamp(
      javaClassName: String,
      extraHashes: Seq[Digest],
      log: Logger,
  ): Option[Digest] =
    val digests = sortedDigests(transitiveStamps(javaClassName, log)) ++ extraHashes
    if digests.nonEmpty then Some(Digest.sha256Hash(digests*))
    else None

  // Map a bit set back to its digests
  private def sortedDigests(bits: mutable.BitSet): Seq[Digest] =
    val buf = mutable.ArrayBuffer.empty[Digest]
    bits.foreach(i => buf += digestList(i))
    buf.sortInPlace()
    buf.toSeq

  private def transitiveStamps(
      javaClassName: String,
      log: Logger,
  ): mutable.BitSet =
    transitiveCache.getOrElseUpdate(
      javaClassName, {
        val builder = mutable.BitSet.empty
        analysesByProduct
          .getOrElse(javaClassName, Nil)
          .foreach(internalStamp(builder, javaClassName, _, mutable.Set.empty, log))
        builder
      }
    )

  private def internalStamp(
      builder: mutable.BitSet,
      javaClassName: String,
      analysis: Analysis,
      alreadySeen: mutable.Set[String],
      log: Logger,
  ): Unit =
    import analysis.relations

    // log.debug(s"test: internalStamp($javaClassName)")
    def internalStamp0(className: String): Unit =
      // Use a new bit set so we can cache the result in `stamps`
      val newBuilder = mutable.BitSet.empty

      // Zinc doesn't fully track the transitive dependencies
      relations
        .internalClassDeps(className)
        .foreach: otherCN =>
          internalStamp(newBuilder, otherCN, analysis, alreadySeen, log)
      // log.debug(s"  internalStamp: internalDeps: $className = $internalDeps")
      relations
        .externalDeps(className)
        .foreach: libClassName =>
          newBuilder |= transitiveStamps(libClassName, log)
          relations.libraryClassName
            .reverse(libClassName)
            .foreach: vf =>
              newBuilder += idOf(stampVf(vf))
      analysis.apis.internal
        .get(className)
        .foreach: analyzed =>
          newBuilder += idOf(
            Digest.dummy(37 * (17 + analyzed.transitiveBytecodeHash) + analyzed.bytecodeHash)
          )

      if newBuilder.nonEmpty then stamps(className) = newBuilder
      else ()

      builder |= newBuilder
    end internalStamp0

    if alreadySeen.contains(javaClassName) then ()
    else
      stamps.get(javaClassName) match
        case Some(xs) => builder |= xs
        case _        =>
          alreadySeen += javaClassName
          // Note: internalClassDeps uses Scala-encoded class name for companion objects
          val classNames = relations.productClassName.reverse(javaClassName)
          classNames.foreach(internalStamp0)
  end internalStamp
end ClassStamper
