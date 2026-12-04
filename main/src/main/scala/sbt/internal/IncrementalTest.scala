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
import java.util.concurrent.ConcurrentHashMap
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
  BuildWideCacheConfiguration,
  CacheLevelTag,
  Digest,
  DigestHasher,
  Logger,
  UpdateActionResultRequest
}
import sbt.util.CacheImplicits
import sbt.util.CacheImplicits.given
import scala.collection.concurrent
import scala.collection.mutable
import scala.util.DynamicVariable
import scala.util.control.NonFatal
import xsbti.{ FileConverter, HashedVirtualFileRef, VirtualFileRef }

object IncrementalTest:
  private val cacheTestResultOverride = DynamicVariable[Option[Boolean]](None)

  private[sbt] def withCacheTestResult[A](enabled: Boolean)(f: => A): A =
    cacheTestResultOverride.withValue(Some(enabled))(f)

  def filterTask: Initialize[Task[Seq[String] => Seq[String => Boolean]]] =
    Def.task {
      val cp = (Keys.test / fullClasspath).value
      val digests = (Keys.definedTestDigests).value
      val config = Def.cacheConfiguration.value
      val taskName = Def.resolvedScopedStr.value
      def hasCachedSuccess(ts: Digest, options: Seq[String]): Boolean =
        val input = cacheInput(ts, options)
        ActionCache.exists(taskName, input._1, input._2, input._3, config)
      def hasSucceeded(
          className: String,
          options: Seq[String],
          cacheTestResult: Boolean
      ): Boolean =
        cacheTestResult && (digests.get(className) match
          case None     => false
          case Some(ts) => hasCachedSuccess(ts, options))
      args =>
        val cacheTestResult = cacheTestResultOverride.value.getOrElse(SysProp.cacheTestResult)
        val (pattern, options) =
          args.indexOf("--") match
            case idx if idx >= 0 =>
              val (s1, s2) = args.splitAt(idx)
              (s1, s2.drop(1))
            case _ => (args, Nil)
        for filter <- selectedFilter(pattern)
        yield (test: String) => filter(test) && !hasSucceeded(test, options, cacheTestResult)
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
      stamper.transitiveStamp(
        name,
        testDigestExtra :+ Digest.sha256Hash(name.getBytes(UTF_8)),
        s.log
      ) match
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
    val filters = selectedFilter(selected)
    digests.iterator
      .collect {
        case (name, ts)
            if cacheTestResult && !executed.contains(name) && filters.exists(_(name)) && {
              val input = cacheInput(ts, frameworkOptions)
              ActionCache.exists(taskName, input._1, input._2, input._3, config)
            } =>
          name
      }
      .toVector
      .sorted
  end cachedTestNames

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
    if reportListeners.nonEmpty && _cacheTestResult then
      cachedNames.foreach: name =>
        digests
          .get(name)
          .foreach: ts =>
            val input = IncrementalTest.cacheInput(ts, getArgs)
            ActionCache
              .get[Seq[String], Int](
                input._1,
                input._2,
                input._3,
                CacheLevelTag.all.toList,
                cacheConfiguration
              )
              .foreach(_ => reportListeners.foreach(_.markCached(name)))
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

  private val sourceStamps = mutable.Map.empty[VirtualFileRef, mutable.BitSet]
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
        val sources = analysesByProduct
          .getOrElse(javaClassName, Nil)
          .flatMap: analysis =>
            import analysis.relations
            relations.productClassName
              .reverse(javaClassName)
              .flatMap(relations.definesClass)
              .map(analysis -> _)
        sources match
          case Seq((analysis, src)) => internalSourceStamp(analysis, src, log)
          case _                    =>
            val builder = mutable.BitSet.empty
            sources.foreach((analysis, src) => builder |= internalSourceStamp(analysis, src, log))
            builder
      }
    )

  /**
   * Walks source files rather than classes, since Zinc records no dependency between classes
   * of the same file. Uses Tarjan's algorithm so a cycle is only memoized once complete.
   */
  private def internalSourceStamp(
      analysis: Analysis,
      root: VirtualFileRef,
      log: Logger,
  ): mutable.BitSet =
    import analysis.relations
    val index = mutable.Map.empty[VirtualFileRef, Int]
    val lowLink = mutable.Map.empty[VirtualFileRef, Int]
    val own = mutable.Map.empty[VirtualFileRef, mutable.BitSet]
    val stack = mutable.ArrayBuffer.empty[VirtualFileRef]
    val onStack = mutable.Set.empty[VirtualFileRef]

    def visit(src: VirtualFileRef): Unit =
      index(src) = index.size
      lowLink(src) = index(src)
      stack += src
      onStack += src
      val builder = mutable.BitSet.empty
      relations
        .classNames(src)
        .foreach: className =>
          relations
            .internalClassDeps(className)
            .flatMap(relations.definesClass)
            .foreach: dep =>
              if !sourceStamps.contains(dep) && !index.contains(dep) then
                visit(dep)
                lowLink(src) = lowLink(src).min(lowLink(dep))
              else if onStack(dep) then lowLink(src) = lowLink(src).min(index(dep))
              sourceStamps.get(dep).foreach(builder |= _)
          relations
            .externalDeps(className)
            .foreach: libClassName =>
              builder |= transitiveStamps(libClassName, log)
              relations.libraryClassName
                .reverse(libClassName)
                .foreach(vf => builder += idOf(stampVf(vf)))
          analysis.apis.internal
            .get(className)
            .foreach: analyzed =>
              builder += idOf(
                Digest.dummy(37 * (17 + analyzed.transitiveBytecodeHash) + analyzed.bytecodeHash)
              )
      own(src) = builder
      if lowLink(src) == index(src) then
        val members = stack.drop(stack.lastIndexOf(src))
        stack.dropRightInPlace(members.size)
        members.foreach: m =>
          builder |= own(m)
          own -= m
          onStack -= m
        members.foreach(sourceStamps(_) = builder)
    end visit

    if !sourceStamps.contains(root) then visit(root)
    sourceStamps(root)
  end internalSourceStamp
end ClassStamper
