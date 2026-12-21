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
import java.util.concurrent.Callable

import scala.concurrent.duration.FiniteDuration
import sbt.Def.ScopedKey
import sbt.internal.librarymanagement.*
import sbt.librarymanagement.*
import sbt.librarymanagement.syntax.*
import sbt.util.{ CacheStore, CacheStoreFactory, Level, Logger, Tracked }
import sbt.io.IO
import sbt.io.syntax.*
import sbt.ProjectExtra.*
import sjsonnew.JsonFormat

private[sbt] object LibraryManagement:
  given linter: sbt.dsl.LinterLevel.Ignore.type = sbt.dsl.LinterLevel.Ignore

  // The fourth element is transitive dependency stamps for cross-command cache invalidation
  private type UpdateInputs = (Long, ModuleSettings, UpdateConfiguration, Vector[String])

  def cachedUpdate(
      lm: DependencyResolution,
      module: ModuleDescriptor,
      cacheStoreFactory: CacheStoreFactory,
      label: String,
      updateConfig: UpdateConfiguration,
      transform: UpdateReport => UpdateReport,
      skip: Boolean,
      force: Boolean,
      transitiveUpdates: Seq[UpdateReport],
      uwConfig: UnresolvedWarningConfiguration,
      evictionLevel: Level.Value,
      evictionWarningOptions: EvictionWarningOptions,
      versionSchemeOverrides: Seq[ModuleID],
      assumedEvictionErrorLevel: Level.Value,
      assumedVersionScheme: String,
      assumedVersionSchemeJava: String,
      mavenStyle: Boolean,
      compatWarning: CompatibilityWarningOptions,
      includeCallers: Boolean,
      includeDetails: Boolean,
      log: Logger
  ): UpdateReport =

    /* Resolve the module settings from the inputs. */
    def resolve: UpdateReport =
      import sbt.util.ShowLines.*

      log.debug(s"Updating $label...")
      val reportOrUnresolved: Either[UnresolvedWarning, UpdateReport] =
        lm.update(module, updateConfig, uwConfig, log)
      val report = reportOrUnresolved match
        case Right(report0)          => report0
        case Left(unresolvedWarning) =>
          unresolvedWarning.lines.foreach(log.warn(_))
          throw unresolvedWarning.resolveException
      log.debug(s"Done updating $label")
      val report1 = transform(report)

      // Warn of any eviction and compatibility warnings
      val evictionError = EvictionError(
        report1,
        module,
        versionSchemeOverrides,
        assumedVersionScheme,
        assumedVersionSchemeJava,
        assumedEvictionErrorLevel,
        evictionWarningOptions.configurations,
      )
      def extraLines = List(
        "",
        "this can be overridden using libraryDependencySchemes or evictionErrorLevel"
      )
      val errorLines: Seq[String] =
        (if evictionError.incompatibleEvictions.isEmpty
           || evictionLevel != Level.Error
         then Nil
         else evictionError.lines) ++
          (if evictionError.assumedIncompatibleEvictions.isEmpty
             || assumedEvictionErrorLevel != Level.Error
           then Nil
           else evictionError.toAssumedLines)
      if errorLines.nonEmpty then
        sys.error((errorLines ++ extraLines).mkString(System.lineSeparator))
      else
        if evictionError.incompatibleEvictions.isEmpty then ()
        else evictionError.lines.foreach(log.log(evictionLevel, _: String))
        if evictionError.assumedIncompatibleEvictions.isEmpty then ()
        else evictionError.toAssumedLines.foreach(log.log(assumedEvictionErrorLevel, _: String))
      CompatibilityWarning.run(compatWarning, module, mavenStyle, log)
      val report2 = transformDetails(report1, includeCallers, includeDetails)
      report2
    end resolve

    /* Check if a update report is still up to date or we must resolve again. */
    def upToDate(inChanged: Boolean, out: UpdateReport): Boolean =
      // Transitive dependency stamps are now part of UpdateInputs, so inChanged
      // will be true if any transitive stamp changed (cross-command invalidation).
      !force &&
        !inChanged &&
        out.allFiles.forall(f => fileUptodate(f.toString, out.stamps, log)) &&
        fileUptodate(out.cachedDescriptor.toString, out.stamps, log)

    /* Skip resolve if last output exists, otherwise error. */
    def skipResolve(cache: CacheStore)(inputs: UpdateInputs): UpdateReport =
      UpdateReportPersistence.readFrom(cache) match
        case Some(cached) =>
          markAsCached(UpdateReportPersistence.fromCache(cached))
        case None =>
          sys.error("Skipping update requested, but update has not previously run successfully.")

    // Mark UpdateReport#stats as "cached." This is used by the dependers later
    // to determine whether they now need to run update in the above `upToDate`.
    def markAsCached(ur: UpdateReport): UpdateReport =
      ur.withStats(ur.stats.withCached(true))

    def doResolve(cache: CacheStore): UpdateInputs => UpdateReport =
      val doCachedResolve = (inChanged: Boolean, updateInputs: UpdateInputs) =>
        try
          val previous =
            UpdateReportPersistence.readFrom(cache).map(UpdateReportPersistence.fromCache)
          val (isCached, report) = previous match
            case Some(out) if upToDate(inChanged, out) =>
              (true, out)
            case _ =>
              log.debug(s"""not up to date. inChanged = $inChanged, force = $force""")
              val resolved = resolve
              UpdateReportPersistence.writeTo(cache, UpdateReportPersistence.toCache(resolved))
              (false, resolved)
          if isCached then markAsCached(report) else report
        catch
          case r: ResolveException if r.failed.exists(isMissingScalaLib) =>
            module.scalaModuleInfo match
              case Some(info) if info.scalaBinaryVersion == "2.13" => informSandwich()
              case Some(info) if info.scalaBinaryVersion == "3"    =>
                r.failed
                  .find(m =>
                    isMissingScalaLib(m) &&
                      scala3VersionMismatchWarning(info.scalaFullVersion, m.revision).nonEmpty
                  )
                  .flatMap(m => scala3VersionMismatchWarning(info.scalaFullVersion, m.revision))
                  .foreach(_.linesIterator.foreach(log.warn(_)))
              case _ => ()
            throw r
          case t: (NullPointerException | OutOfMemoryError) =>
            val resolvedAgain = resolve
            val culprit = t.getClass.getSimpleName
            log.warn(s"Update task caching failed due to $culprit.")
            log.warn("Report the following output to sbt:")
            resolvedAgain.toString.linesIterator.foreach(log.warn(_))
            log.trace(t)
            resolvedAgain
      import LibraryManagementCodec.given
      Tracked.inputChanged(cacheStoreFactory.make("inputs"))(doCachedResolve)
    end doResolve

    def informSandwich(): Unit =
      log.warn("[sbt-8728] Smorrebrod - the end of Scala 2.13-3.x sandwich")
      log.warn("")
      log.warn("Scala 3.8+ cannot be used in a Scala 2.13 subproject.")
      log.warn(
        "Dependency resolution failed because scala-reflect or -compiler 3.x does not exist."
      )
      log.warn(
        "This happens when a Scala 2.13 subproject depends on Scala 3.8+ directly or transitively."
      )
      log.warn("To fix this, either")
      log.warn("  - Keep Scala 3 subproject or transitive dependency to 3.7 or below, or")
      log.warn("  - Migrate the Scala 2.13 subproject to Scala 3.x")
      log.warn("See https://github.com/sbt/sbt/discussions/8728")

    def isMissingScalaLib(m: ModuleID): Boolean =
      m.organization == "org.scala-lang" &&
        (m.name == "scala-compiler" || m.name == "scala-reflect") &&
        (m.revision.startsWith("3."))

    // Get the handler to use and feed it in the inputs
    // This is lm-engine specific input hashed into Long
    val extraInputHash = module.extraInputHash
    val settings = module.moduleSettings
    val outStore = cacheStoreFactory.makeCompressed("output")
    val handler = if skip && !force then skipResolve(outStore)(_) else doResolve(outStore)
    // Remove clock for caching purpose
    val withoutClock = updateConfig.withLogicalClock(LogicalClock.unknown)
    // Collect transitive stamps for cross-command cache invalidation
    val transitiveStamps = transitiveUpdates.flatMap(_.stats.stamp).toVector
    handler((extraInputHash, settings, withoutClock, transitiveStamps))
  end cachedUpdate

  private[sbt] def scala3VersionMismatchWarning(
      projectVersion: String,
      dependencyVersion: String
  ): Option[String] =
    (
      CrossVersion.partialVersion(projectVersion),
      CrossVersion.partialVersion(dependencyVersion)
    ) match
      case (Some((3, projectMinor)), Some((3, dependencyMinor)))
          if dependencyMinor > projectMinor =>
        Some(
          s"""[sbt-6694] Scala 3 minor-version incompatibility
             |
             |Scala dependency resolution failed because this project uses Scala $projectVersion but a dependency requires Scala $dependencyVersion.
             |Scala 3 binary compatibility is backward-only across minor versions.
             |See https://docs.scala-lang.org/overviews/core/binary-compatibility-of-scala-releases.html for details.
             |
             |A library built with Scala $dependencyVersion cannot be used by a project using Scala $projectVersion.
             |To fix this, either
             |  - Upgrade scalaVersion to at least $dependencyVersion, or
             |  - Use a dependency built with Scala $projectVersion or earlier.
             |Run `evicted` to find which dependency brings in the newer Scala library.""".stripMargin
        )
      case _ => None

  private def fileUptodate(file0: String, stamps: Map[String, Long], log: Logger): Boolean =
    val file = File(file0)
    val exists = file.exists
    // https://github.com/sbt/sbt/issues/5292 warn the user that the file is missing since this indicates
    // that UpdateReport was persisted but Coursier cache was not.
    if !exists then log.warn(s"${file.getName} no longer exists at $file")
    // coursier doesn't populate stamps
    val timeStampIsSame = stamps
      .get(file0)
      .forall(_ == IO.getModifiedTimeOrZero(file))
    exists && timeStampIsSame

  private[sbt] def transitiveScratch(
      lm: DependencyResolution,
      label: String,
      config: GetClassifiersConfiguration,
      uwconfig: UnresolvedWarningConfiguration,
      log: Logger
  ): Either[UnresolvedWarning, UpdateReport] =
    import config.{ updateConfiguration, module }
    import module.{ id, dependencies, scalaModuleInfo }
    val base = restrictedCopy(id, true).withName(id.name + "$" + label)
    val mod = lm.moduleDescriptor(base, dependencies, scalaModuleInfo)
    val report = lm.update(mod, updateConfiguration, uwconfig, log) match
      case Right(r) => r
      case Left(w)  =>
        throw w.resolveException
    val key = (m: ModuleID) => (m.organization, m.name, m.revision)
    val originalKeys = dependencies.map(key).toSet
    val transitiveOnly = report.allModules.filterNot(m => originalKeys contains key(m))
    val mergedDependencies = dependencies ++ transitiveOnly
    val newConfig = config
      .withModule(module.withDependencies(mergedDependencies))
    lm.updateClassifiers(newConfig, uwconfig, Vector(), log)
  end transitiveScratch

  private[sbt] def restrictedCopy(m: ModuleID, confs: Boolean) =
    ModuleID(m.organization, m.name, m.revision)
      .withCrossVersion(m.crossVersion)
      .withExtraAttributes(m.extraAttributes)
      .withConfigurations(if confs then m.configurations else None)
      .branch(m.branchName)

  private def transformDetails(
      ur: UpdateReport,
      includeCallers: Boolean,
      includeDetails: Boolean
  ): UpdateReport =
    val crs0 = ur.configurations
    val crs1 =
      if includeDetails then crs0
      else crs0 map { _.withDetails(Vector()) }
    val crs2 =
      if includeCallers then crs1
      else
        crs1 map { cr =>
          val mrs0 = cr.modules
          // Re-intern what stripping rebuilds: dropping the callers is what makes two projects'
          // reports of the same coordinate value-equal, so this is where they collapse to one.
          val mrs1 = mrs0 map { mr =>
            if mr.callers.isEmpty then mr
            else UpdateReportInterner.intern(mr.withCallers(Vector()))
          }
          cr.withModules(mrs1)
        }
    ur.withConfigurations(crs2)
  end transformDetails

  val moduleIdJsonKeyFormat: sjsonnew.JsonKeyFormat[ModuleID] =
    new sjsonnew.JsonKeyFormat[ModuleID]:
      import LibraryManagementCodec.given
      import sjsonnew.support.scalajson.unsafe.*
      val moduleIdFormat: JsonFormat[ModuleID] = implicitly[JsonFormat[ModuleID]]
      def write(key: ModuleID): String =
        CompactPrinter(Converter.toJsonUnsafe(key)(using moduleIdFormat))
      def read(key: String): ModuleID =
        Converter.fromJsonUnsafe[ModuleID](Parser.parseUnsafe(key))(using moduleIdFormat)

  /**
   * Resolves and optionally retrieves classified artifacts, such as javadocs and sources,
   * for dependency definitions, transitively.
   */
  def updateClassifiersTask: Def.Initialize[Task[UpdateReport]] =
    TupleWrap[
      (
          DependencyResolution,
          State,
          Keys.TaskStreams,
          UpdateConfiguration,
          Option[Level.Value],
          Seq[ScopedKey[?]],
          ScopedKey[?],
          Option[FiniteDuration],
          ModuleSettings,
          String,
          ProjectRef,
          Boolean,
          Seq[UpdateReport],
          UnresolvedWarningConfiguration,
          Boolean,
          CompatibilityWarningOptions,
          GetClassifiersModule,
          File,
          xsbti.AppConfiguration,
          Seq[String],
          Seq[String],
      )
    ](
      Keys.dependencyResolution,
      Keys.state,
      Keys.streams,
      Keys.updateConfiguration.toTaskable,
      (Keys.update / Keys.logLevel).?.toTaskable,
      Keys.executionRoots,
      Keys.resolvedScoped.toTaskable,
      Keys.forceUpdatePeriod.toTaskable,
      Keys.moduleSettings.toTaskable,
      Keys.updateCacheName.toTaskable,
      Keys.thisProjectRef.toTaskable,
      (Keys.update / Keys.skip).toTaskable,
      Keys.transitiveUpdate,
      (Keys.update / Keys.unresolvedWarningConfiguration).toTaskable,
      Keys.publishMavenStyle.toTaskable,
      Keys.compatibilityWarningOptions.toTaskable,
      Keys.classifiersModule,
      Keys.dependencyCacheDirectory,
      Keys.appConfiguration.toTaskable,
      Keys.sourceArtifactTypes.toTaskable,
      Keys.docArtifactTypes.toTaskable,
    ).mapN {
      (
          lm,
          state0,
          s,
          conf,
          maybeUpdateLevel,
          er,
          rs,
          fup,
          ms,
          ucn,
          thisRef,
          sk,
          tu,
          uwConfig,
          mavenStyle,
          cwo,
          mod,
          dcd,
          app,
          srcTypes,
          docTypes,
      ) =>
        import Keys.*
        val cacheDirectory = s.cacheDirectory
        val isRoot = er.contains(rs)
        // following copied from https://github.com/coursier/sbt-coursier/blob/9173406bb399879508aa481fed16efda72f55820/modules/sbt-lm-coursier/src/main/scala/sbt/hack/Foo.scala
        val shouldForce = isRoot || {
          fup match
            case None         => false
            case Some(period) =>
              val fullUpdateOutput = cacheDirectory / "output"
              val now = System.currentTimeMillis
              val diff = now - fullUpdateOutput.lastModified()
              val elapsedDuration = new FiniteDuration(
                diff,
                java.util.concurrent.TimeUnit.MILLISECONDS
              )
              fullUpdateOutput.exists() && elapsedDuration > period
        }
        val updateConf =
          import UpdateLogging.{ Full, DownloadOnly, Default }
          val conf1 = maybeUpdateLevel.orElse(state0.get(logLevel.key)) match
            case Some(Level.Debug) if conf.logging == Default => conf.withLogging(logging = Full)
            case Some(_) if conf.logging == Default => conf.withLogging(logging = DownloadOnly)
            case _                                  => conf
          // logical clock is folded into UpdateConfiguration
          conf1.withLogicalClock(LogicalClock(state0.hashCode))
        cachedUpdate(
          lm = lm,
          module = lm.moduleDescriptor(ms.asInstanceOf[ModuleDescriptorConfiguration]),
          s.cacheStoreFactory.sub(ucn),
          Reference.display(thisRef),
          updateConf,
          identity,
          skip = sk,
          force = shouldForce,
          transitiveUpdates = tu,
          uwConfig = uwConfig,
          evictionLevel = Level.Debug,
          evictionWarningOptions = EvictionWarningOptions.default,
          versionSchemeOverrides = Nil,
          assumedEvictionErrorLevel = Level.Debug,
          assumedVersionScheme = VersionScheme.Always,
          assumedVersionSchemeJava = VersionScheme.Always,
          mavenStyle = mavenStyle,
          compatWarning = cwo,
          includeCallers = false,
          includeDetails = false,
          log = s.log
        )
    }.tag(Tags.Update, Tags.Network)

  // Used by Defaults.withExcludes
  def withExcludes(out: File, classifiers: Seq[String], lock: xsbti.GlobalLock)(
      f: Map[ModuleID, Vector[ConfigRef]] => UpdateReport
  ): UpdateReport =
    import sbt.librarymanagement.LibraryManagementCodec.given
    import sbt.util.FileBasedStore
    val exclName = "exclude_classifiers"
    val file = out / exclName
    val store = new FileBasedStore(file)
    lock(
      out / (exclName + ".lock"),
      new Callable[UpdateReport]:
        def call =
          given midJsonKeyFmt: sjsonnew.JsonKeyFormat[ModuleID] = moduleIdJsonKeyFormat
          val excludes =
            store
              .read[Map[ModuleID, Vector[ConfigRef]]](
                default = Map.empty[ModuleID, Vector[ConfigRef]]
              )
          val report = f(excludes)
          val allExcludes: Map[ModuleID, Vector[ConfigRef]] = excludes ++
            UpdateClassifiersUtil
              .extractExcludes(report)
              .view
              .mapValues(cs => cs.map(c => ConfigRef(c)).toVector)
          store.write(allExcludes)
          UpdateClassifiersUtil
            .addExcluded(
              report,
              classifiers.toVector,
              allExcludes.view.mapValues(_.map(_.name).toSet).toMap
            )
    )
  end withExcludes

  def lock(app: xsbti.AppConfiguration): xsbti.GlobalLock =
    app.provider.scalaProvider.launcher.globalLock

  // Pattern for Scala 3 release candidates: X.Y.Z-RCN (not nightlies)
  private val Scala3RCPattern = """^(\d+)\.(\d+)\.(\d+)-RC(\d+)$""".r

  // Cache for the latest Scala 3 RC version lookup (24-hour TTL)
  private var cachedScala3RC: Option[(String, Long)] = None
  private val scala3RCCacheLock = new Object
  private val cacheTtlMillis = 24L * 60 * 60 * 1000 // 24 hours

  /**
   * Fetches the latest Scala 3 release candidate version from Maven Central.
   * Results are cached for 24 hours.
   *
   * @param sbtVersion The running sbt version, sent in the User-Agent
   * @param log Logger for debug output
   * @return The latest Scala 3 RC version string (e.g., "3.8.1-RC1")
   */
  def fetchLatestScala3RC(sbtVersion: String, log: Logger): String =
    scala3RCCacheLock.synchronized {
      val now = System.currentTimeMillis()
      cachedScala3RC match
        case Some((version, timestamp)) if (now - timestamp) < cacheTtlMillis =>
          log.debug(s"Using cached Scala 3 RC version: $version")
          version
        case _ =>
          log.info("Fetching latest Scala 3 release candidate from Maven Central...")
          val version =
            fetchScala3RCFromMaven(scala3MetadataUrl, UserAgent.default(sbtVersion), log)
          cachedScala3RC = Some((version, now))
          version
    }

  private val scala3MetadataUrl =
    "https://repo1.maven.org/maven2/org/scala-lang/scala3-library_3/maven-metadata.xml"

  private[sbt] def fetchScala3RCFromMaven(
      metadataUrl: String,
      userAgent: String,
      log: Logger
  ): String =
    import scala.util.Using
    import java.net.{ HttpURLConnection, URI }
    import scala.xml.XML

    val uri = new URI(metadataUrl)
    val conn = uri.toURL.openConnection().asInstanceOf[HttpURLConnection]
    conn.setConnectTimeout(10000)
    conn.setReadTimeout(30000)
    conn.setRequestProperty("User-Agent", userAgent)

    try
      val xml = Using.resource(conn.getInputStream) { is =>
        XML.load(is)
      }
      val versions = (xml \\ "version").map(_.text)

      // Filter for RC versions (not nightlies) and sort to get the latest
      val rcVersions = versions.flatMap { v =>
        v match
          case Scala3RCPattern(major, minor, patch, rc) =>
            Some((major.toInt, minor.toInt, patch.toInt, rc.toInt, v))
          case _ => None
      }

      if rcVersions.isEmpty then sys.error("No Scala 3 release candidates found in Maven Central")

      // Sort by version components (major, minor, patch, rc) descending
      val latestRC =
        rcVersions.minBy { case (maj, min, pat, rc, _) => (-maj, -min, -pat, -rc) }._5
      log.info(s"Latest Scala 3 release candidate: $latestRC")
      latestRC
    finally conn.disconnect()
    end try
  end fetchScala3RCFromMaven

  /**
   * Resolves a dynamic Scala version string to a concrete version.
   * Currently supports:
   * - "3-latest.candidate" - resolves to the latest Scala 3 RC
   *
   * @param version The version string (may be dynamic or concrete)
   * @param sbtVersion The running sbt version, sent in the User-Agent
   * @param log Logger for debug output
   * @return The resolved concrete version string
   */
  def resolveDynamicScalaVersion(version: String, sbtVersion: String, log: Logger): String =
    version match
      case "3-latest.candidate" => fetchLatestScala3RC(sbtVersion, log)
      case other                => other

  /**
   * Resolves a dynamic Scala version string to a concrete version.
   * Uses a silent logger for background resolution.
   */
  def resolveDynamicScalaVersion(version: String, sbtVersion: String): String =
    resolveDynamicScalaVersion(version, sbtVersion, Logger.Null)

  /**
   * Checks if a version string is a dynamic version that needs resolution.
   */
  def isDynamicScalaVersion(version: String): Boolean =
    version == "3-latest.candidate"
end LibraryManagement
