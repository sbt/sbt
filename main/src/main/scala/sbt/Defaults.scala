/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt

import java.io.File
import java.nio.file.{ Files, Path as NioPath }
import java.util.{ Optional, UUID }
import java.util.concurrent.TimeUnit
import lmcoursier.CoursierDependencyResolution
import lmcoursier.definitions.Configuration as CConfiguration
import sbt.Def.{ Initialize, ScopedKey, Setting, SettingsDefinition, parsed }
import sbt.Keys.*
import sbt.OptionSyntax.*
import sbt.Project.{ inScope, inTask }
import sbt.ProjectExtra.*
import sbt.Scope.{ GlobalScope, ThisBuildScope, ThisScope, fillTaskAxis }
import sbt.ScopeAxis.{ Select, This, Zero }
import sbt.State.StateOpsImpl
import sbt.coursierint.*
import sbt.internal.CommandStrings.ExportStream
import sbt.internal.CompileDebugLogger
import sbt.internal.*
import sbt.internal.classpath.AlternativeZincUtil
import sbt.internal.inc.classpath.ClasspathFilter
import sbt.internal.inc.{ CompileOutput, MappedFileConverter, Stamps, ZincLmUtil, ZincUtil }
import sbt.internal.librarymanagement.mavenint.{ PomExtraAttributeKeys, SbtPomExtraProperties }
import sbt.internal.librarymanagement.*
import sbt.internal.nio.{ CheckBuildSources, Globs }
import sbt.internal.server.{
  BspCompileProgress,
  BspCompileTask,
  BuildServerProtocol,
  Definition,
  LanguageServerProtocol,
  ServerHandler,
  VirtualTerminal
}
import sbt.internal.sona.Sona
import sbt.internal.testing.TestLogger
import sbt.internal.util.Attributed.data
import sbt.internal.util.Types.*
import sbt.internal.util.{ Terminal as ITerminal, * }
import sbt.internal.util.complete.*
import sbt.io.Path.*
import sbt.io.*
import sbt.io.syntax.*
import sbt.librarymanagement.Artifact.{ DocClassifier, SourceClassifier }
import sbt.librarymanagement.Configurations.{ Compile, CompilerPlugin, Provided, Runtime, Test }
import sbt.librarymanagement.CrossVersion.{ binarySbtVersion, binaryScalaVersion, partialVersion }
import sbt.librarymanagement.*
import sbt.librarymanagement.syntax.*
import sbt.librarymanagement.LibraryManagementCodec.given
import sbt.nio.FileStamp
import sbt.nio.Keys.*
import sbt.nio.file.syntax.*
import sbt.nio.file.{ FileTreeView, Glob, RecursiveGlob }
import sbt.nio.Watch
import sbt.protocol.testing.TestResult
import sbt.std.TaskExtra.*
import sbt.testing.{ AnnotatedFingerprint, Framework, Runner, SubclassFingerprint }
import sbt.util.CacheImplicits.given
import sbt.util.InterfaceUtil.{ t2, toJavaFunction as f1 }
import sbt.util.*
import sjsonnew.*

import scala.annotation.nowarn
import scala.collection.immutable.ListMap
import scala.concurrent.duration.*
import scala.jdk.OptionConverters.*
import scala.util.control.NonFatal
import scala.xml.NodeSeq

// incremental compiler
import sbt.SlashSyntax0.*
import sbt.internal.inc.{ Analysis, AnalyzingCompiler, ManagedLoggedReporter, ScalaInstance }
import sbt.internal.io.Retry
import xsbti.{
  AppConfiguration,
  CompileFailed,
  CrossValue,
  FileConverter,
  HashedVirtualFileRef,
  Position,
  VirtualFile,
  VirtualFileRef
}
import xsbti.compile.{
  AnalysisContents,
  AnalysisStore,
  ClassFileManagerType,
  ClasspathOptionsUtil,
  CompileAnalysis,
  CompileOptions,
  CompileOrder,
  CompileResult,
  CompileProgress,
  CompilerCache,
  Compilers,
  DefinesClass,
  IncOptions,
  Inputs,
  MiniSetup,
  PerClasspathEntryLookup,
  PreviousResult,
  Setup,
  TastyFiles,
  TransactionalManagerType
}

object Defaults extends BuildCommon with DefExtra:
  final val CacheDirectoryName = "cache"
  private final val OWNER_DACL = 1

  def configSrcSub(key: SettingKey[File]): Initialize[File] =
    Def.setting {
      (ThisScope.copy(config = Zero) / key).value / nameForSrc(configuration.value.name)
    }
  def nameForSrc(config: String) = if config == Configurations.Compile.name then "main" else config
  def prefix(config: String) = if config == Configurations.Compile.name then "" else config + "-"

  def lock(app: xsbti.AppConfiguration): xsbti.GlobalLock = LibraryManagement.lock(app)

  private[sbt] def globalDefaults(ss: Seq[Setting[?]]): Seq[Setting[?]] =
    Def.defaultSettings(inScope(GlobalScope)(ss))

  lazy val buildCore: Seq[Setting[?]] = thisBuildCore ++ globalCore
  private def thisBuildCore: Seq[Setting[?]] =
    inScope(ThisBuildScope)(
      Seq(
        managedDirectory := baseDirectory.value / "lib_managed"
      )
    )
  private[sbt] lazy val globalCore: Seq[Setting[?]] = globalDefaults(
    defaultTestTasks(test) ++ defaultTestTasks(testOnly) ++ defaultTestTasks(
      testSelected
    ) ++ defaultTestTasks(testQuick) ++ Seq(
      excludeFilter :== HiddenFileFilter,
      fileInputs :== Nil,
      fileInputIncludeFilter :== AllPassFilter.toNio,
      fileInputExcludeFilter :== DirectoryFilter.toNio || HiddenFileFilter,
      fileOutputIncludeFilter :== AllPassFilter.toNio,
      fileOutputExcludeFilter :== NothingFilter.toNio,
      inputFileStamper :== sbt.nio.FileStamper.Hash,
      outputFileStamper :== sbt.nio.FileStamper.LastModified,
      onChangedBuildSource :== SysProp.onChangedBuildSource,
      clean := { () },
      unmanagedFileStampCache := Def.uncached(
        state.value.get(persistentFileStampCache).getOrElse(new sbt.nio.FileStamp.Cache)
      ),
      managedFileStampCache := Def.uncached(new sbt.nio.FileStamp.Cache),
    ) ++ globalIvyCore ++ globalJvmCore ++ Watch.defaults
  ) ++ globalSbtCore

  private[sbt] lazy val globalJvmCore: Seq[Setting[?]] =
    Seq(
      compilerCache := Def.uncached(
        state.value
          .get(Keys.stateCompilerCache)
          .getOrElse(CompilerCache.fresh)
      ),
      sourcesInBase :== true,
      autoAPIMappings := false,
      apiMappings := Map.empty,
      autoScalaLibrary :== true,
      managedScalaInstance :== true,
      allowUnsafeScalaLibUpgrade :== false,
      allowMismatchScala :== false,
      classpathEntryDefinesClass := Def.uncached { (file: File) =>
        sys.error("use classpathEntryDefinesClassVF instead")
      },
      extraIncOptions :== Seq("JAVA_CLASS_VERSION" -> sys.props("java.class.version")),
      allowMachinePath :== true,
      reportAbsolutePath := true,
      run / traceLevel :== 0,
      runMain / traceLevel :== 0,
      bgRun / traceLevel :== 0,
      fgRun / traceLevel :== 0,
      console / traceLevel :== Int.MaxValue,
      consoleProject / traceLevel :== Int.MaxValue,
      autoCompilerPlugins :== true,
      scalaHome :== None,
      apiURL := None,
      releaseNotesURL := None,
      javaHome :== None,
      discoveredJavaHomes := CrossJava.discoverJavaHomes,
      javaHomes :== ListMap.empty,
      fullJavaHomes := CrossJava.expandJavaHomes(discoveredJavaHomes.value ++ javaHomes.value),
      testForkedParallel :== true,
      testForkedParallelism :== None,
      workerMaxInstances :== SysProp.workerMaxInstances,
      testPersistentWorker :== SysProp.testPersistentWorker,
      javaOptions :== Nil,
      sbtPlugin :== false,
      isMetaBuild :== false,
      reresolveSbtArtifacts :== false,
      crossPaths :== true,
      sourcePositionMappers :== Nil,
      packageSrc / artifactClassifier :== Some(SourceClassifier),
      packageDoc / artifactClassifier :== Some(DocClassifier),
      includeFilter :== NothingFilter,
      unmanagedSources / includeFilter :== ("*.java" | "*.scala"),
      unmanagedJars / includeFilter :== "*.jar" | "*.so" | "*.dll" | "*.jnilib" | "*.zip",
      unmanagedResources / includeFilter :== AllPassFilter,
      bgList := Def.uncached { bgJobService.value.jobs },
      ps := Def.uncached(psTask.value),
      bgStop := bgStopTask.evaluated,
      bgWaitFor := bgWaitForTask.evaluated,
      bgCopyClasspath :== true,
      closeClassLoaders :== SysProp.closeClassLoaders,
      allowZombieClassLoaders :== true,
      packageTimestamp :== Pkg.defaultTimestamp,
      scriptedRepository := rootOutputDirectory.value.resolve("scripted-repo").toFile,
      rootPaths := {
        val app = appConfiguration.value
        val coursierCache = csrCacheDirectory.value.toPath
        val out = rootOutputDirectory.value
        getRootPaths(out, app) + ("CSR_CACHE" -> coursierCache)
      },
      fileConverter := MappedFileConverter(rootPaths.value, allowMachinePath.value)
    ) ++ BuildServerProtocol.globalSettings

  private[sbt] def getRootPaths(out: NioPath, app: AppConfiguration): ListMap[String, NioPath] =
    val base = app.baseDirectory.getCanonicalFile.toPath
    val boot = app.provider.scalaProvider.launcher.bootDirectory.toPath
    val ih = app.provider.scalaProvider.launcher.ivyHome.toPath
    ListMap(
      "OUT" -> out,
      "BASE" -> base,
      "SBT_BOOT" -> boot,
      "IVY_HOME" -> ih,
      "JAVA_HOME" -> Util.javaHome,
    )

  private[sbt] lazy val globalIvyCore: Seq[Setting[?]] =
    Seq(
      internalConfigurationMap :== Configurations.internalMap,
      credentials :== SysProp.sbtCredentialsEnv.toList,
      exportJars :== true,
      dependencyMode :== DependencyMode.Transitive,
      trackInternalDependencies :== TrackLevel.TrackAlways,
      exportToInternal :== TrackLevel.TrackAlways,
      retrieveManaged :== false,
      retrieveManagedSync :== false,
      configurationsToRetrieve :== None,
      scalaOrganization :== ScalaArtifacts.Organization,
      scalaArtifacts :== ScalaArtifacts.Artifacts,
      sbtResolver := {
        val v = sbtVersion.value
        if v.endsWith("-SNAPSHOT") || v.contains("-bin-") then Classpaths.sbtMavenSnapshots
        else Resolver.DefaultMavenRepository
      },
      sbtResolvers := Vector(sbtResolver.value),
      crossVersion :== Disabled(),
      buildDependencies := Classpaths.constructBuildDependencies.value,
      version :== "0.1.0-SNAPSHOT",
      versionScheme :== None,
      classpathTypes :== Set(
        "jar",
        "bundle",
        "maven-plugin",
        "test-jar"
      ) ++ PomExtraAttributeKeys.JarPackagings,
      artifactClassifier :== None,
      checksums := Classpaths.bootChecksums(appConfiguration.value),
      conflictManager := ConflictManager.default,
      pomExtra :== NodeSeq.Empty,
      pomPostProcess :== idFun,
      pomAllRepositories :== false,
      pomIncludeRepository :== Classpaths.defaultRepositoryFilter,
      updateOptions := None, // overridden by IvyDependencyPlugin with UpdateOptions()
      forceUpdatePeriod :== None,
      platform :== Platform.jvm,
      // coursier settings
      csrExtraCredentials :== Nil,
      csrLogger := Def.uncached(LMCoursier.coursierLoggerTask.value),
      csrMavenProfiles :== Set.empty,
      csrReconciliations :== LMCoursier.relaxedForAllModules,
      csrMavenDependencyOverride :== true,
      csrLocalArtifactsShouldBeCached :== false,
      csrCacheDirectory := LMCoursier.defaultCacheLocation,
      csrSameVersions :== Nil,
      stagingDirectory := (ThisBuild / baseDirectory).value / "target" / "sona-staging",
      localStaging := Some(Resolver.file("local-staging", stagingDirectory.value)),
      sonaBundle := Publishing
        .makeBundle(
          stagingDirectory.value.toPath(),
          ((ThisBuild / baseDirectory).value / "target" / "sona-bundle" / "bundle.zip").toPath()
        )
        .toFile(),
      sonaBundle / aggregate :== false,
      sonaUploadRequestTimeout :== 10.minutes,
      commands ++= Seq(Publishing.sonaRelease, Publishing.sonaUpload),
    )

  /** Core non-plugin settings for sbt builds.  These *must* be on every build or the sbt engine will fail to run at all. */
  private[sbt] lazy val globalSbtCore: Seq[Setting[?]] = globalDefaults(
    Seq(
      outputStrategy :== None, // TODO - This might belong elsewhere.
      buildStructure := Def.uncached(Project.structure(state.value)),
      settingsData := Def.uncached(buildStructure.value.data),
      allScopes := ScopeFilter.allScopes.value,
      checkBuildSources / aggregate :== false,
      checkBuildSources / changedInputFiles / aggregate := false,
      checkBuildSources / Continuous.dynamicInputs := Def.uncached(None),
      checkBuildSources / fileInputs := CheckBuildSources.buildSourceFileInputs.value,
      checkBuildSources := Def.uncached(CheckBuildSources.needReloadImpl.value),
      fileCacheSize := "128M",
      trapExit :== true,
      connectInput :== false,
      cancelable :== true,
      taskCancelStrategy := { (state: State) =>
        if cancelable.value then TaskCancellationStrategy.Signal
        else TaskCancellationStrategy.Null
      },
      envVars :== Map.empty,
      repositoryUpdateStrategy :== RepositoryUpdateStrategy.Manual,
      sbtVersion := appConfiguration.value.provider.id.version,
      sbtBinaryVersion := binarySbtVersion(sbtVersion.value),
      pluginCrossBuild / sbtVersion := sbtVersion.value,
      onLoad := idFun[State],
      onUnload := idFun[State],
      onUnload := { s =>
        try onUnload.value(s)
        finally IO.delete(taskTemporaryDirectory.value)
      },
      extraAppenders :== {
        new AppenderSupplier:
          def apply(s: ScopedKey[?]): Seq[Appender] = Nil
      },
      // Although this is deprecated, it can't be removed or it breaks += for legacy builds.
      ((watchSources :== Nil): @nowarn("cat=deprecation")),
      skip :== false,
      taskTemporaryDirectory := {
        val base = BuildPaths.globalTaskDirectoryStandard(appConfiguration.value.baseDirectory)
        val dir = IO.createUniqueDirectory(base)
        ShutdownHooks.add(() => IO.delete(dir))
        dir
      },
      onComplete := {
        val tempDirectory = taskTemporaryDirectory.value
        () => Clean.deleteContents(tempDirectory, _ => false)
      },
      turbo :== SysProp.turbo,
      usePipelining :== SysProp.pipelining,
      exportPipelining := usePipelining.value,
      useSuperShell := { if insideCI.value then false else ITerminal.console.isSupershellEnabled },
      superShellThreshold :== SysProp.supershellThreshold,
      superShellMaxTasks :== SysProp.supershellMaxTasks,
      superShellSleep :== SysProp.supershellSleep.millis,
      progressReports := {
        val rs = EvaluateTask.taskTimingProgress.toVector ++ EvaluateTask.taskTraceEvent.toVector
        rs map { Keys.TaskProgress(_) }
      },
      commandProgress := Seq(),
      // progressState is deprecated
      SettingKey[Option[ProgressState]]("progressState") := None,
      Previous.cache := Def.uncached(
        new Previous(
          Def.streamsManagerKey.value,
          Previous.references.value.getReferences
        )
      ),
      Previous.references :== new Previous.References,
      concurrentRestrictions := defaultRestrictions.value,
      parallelExecution :== true,
      fileTreeView :== FileTreeView.default,
      Continuous.dynamicInputs := Def.uncached(Continuous.dynamicInputsImpl.value),
      logBuffered :== false,
      commands :== Nil,
      showSuccess :== true,
      showTiming :== true,
      aggregate :== true,
      maxErrors :== 100,
      fork :== false,
      clientSide :== true,
      initialize :== {},
      templateResolverInfos :== Nil,
      templateDescriptions :== TemplateCommandUtil.defaultTemplateDescriptions,
      templateRunLocal := templateRunLocalInputTask(runLocalTemplate).evaluated,
      forcegc :== sys.props
        .get("sbt.task.forcegc")
        .map(java.lang.Boolean.parseBoolean)
        .getOrElse(GCUtil.defaultForceGarbageCollection),
      minForcegcInterval :== GCUtil.defaultMinForcegcInterval,
      interactionService :== CommandLineUIService,
      autoStartServer := true,
      serverHost := "127.0.0.1",
      serverIdleTimeout := Some(new FiniteDuration(7, TimeUnit.DAYS)),
      serverPort := 5000 + (Hash
        .toHex(Hash(appConfiguration.value.baseDirectory.toString))
        .## % 1000),
      serverConnectionType := ConnectionType.Local,
      serverAuthentication := {
        if serverConnectionType.value == ConnectionType.Tcp then Set(ServerAuthentication.Token)
        else Set()
      },
      serverHandlers :== Nil,
      ((windowsServerSecurityLevel := OWNER_DACL): @nowarn("cat=deprecation")),
      serverUseJni := SysProp.serverUseJni,
      fullServerHandlers := Nil,
      insideCI :== sys.env.contains("BUILD_NUMBER") ||
        sys.env.contains("CI") || SysProp.ci,
      // watch related settings
      pollInterval :== Watch.defaultPollInterval,
      canonicalInput :== true,
      echoInput :== true,
      terminal := Def.uncached(state.value.get(terminalKey).getOrElse(Terminal(ITerminal.get))),
      InstallSbtn.installSbtn := InstallSbtn.installSbtnImpl.evaluated,
      InstallSbtn.installSbtn / aggregate := false,
      checkBuildSources / pollInterval :== CheckBuildSources.defaultPollInterval,
    ) ++ LintUnused.lintSettings
      ++ DefaultBackgroundJobService.backgroundJobServiceSettings
      ++ RemoteCache.globalSettings
  )

  private[sbt] lazy val buildLevelJvmSettings: Seq[Setting[?]] = Seq(
    exportPipelining := usePipelining.value,
    sourcePositionMappers := Def.uncached(
      Nil
    ), // Never set a default sourcePositionMapper, see #6352! Whatever you are trying to solve, do it in the foldMappers method.
    // The virtual file value cache needs to be global or sbt will run out of direct byte buffer memory.
    classpathDefinesClassCache := VirtualFileValueCache.definesClassCache(fileConverter.value),
    fullServerHandlers := {
      // BSP has no authentication, so over TCP its handlers would be reachable without the
      // token handshake the other language-server calls require. Disable it there.
      val bspSupported = serverConnectionType.value != ConnectionType.Tcp
      if !bspSupported then
        sLog.value.warn(
          "BSP is not supported when serverConnectionType is Tcp; disabling the Build Server " +
            "Protocol handler for this session."
        )
      val bspHandler =
        if bspSupported then
          Seq(
            BuildServerProtocol.handler(
              loadedBuild.value,
              bspFullWorkspace.value,
              sbtVersion.value,
              semanticdbEnabled.value,
              semanticdbVersion.value
            )
          )
        else Nil
      (Seq(LanguageServerProtocol.handler(fileConverter.value)) ++
        bspHandler ++
        Seq(
          VirtualTerminal.handler,
          CommandExchange.idleHandler,
        )) ++ serverHandlers.value :+ ServerHandler.fallback
    },
    timeWrappedStamper := Stamps
      .timeWrapBinaryStamps(Stamps.uncachedStamps(fileConverter.value), fileConverter.value),
    reusableStamper := Def.uncached {
      val converter = fileConverter.value
      val unmanagedCache = unmanagedFileStampCache.value
      val managedCache = managedFileStampCache.value
      val backing = timeWrappedStamper.value
      new xsbti.compile.analysis.ReadStamps:
        def getAllLibraryStamps()
            : java.util.Map[xsbti.VirtualFileRef, xsbti.compile.analysis.Stamp] =
          backing.getAllLibraryStamps()
        def getAllProductStamps()
            : java.util.Map[xsbti.VirtualFileRef, xsbti.compile.analysis.Stamp] =
          backing.getAllProductStamps()
        def getAllSourceStamps()
            : java.util.Map[xsbti.VirtualFileRef, xsbti.compile.analysis.Stamp] =
          new java.util.HashMap[xsbti.VirtualFileRef, xsbti.compile.analysis.Stamp]
        def library(fr: xsbti.VirtualFileRef): xsbti.compile.analysis.Stamp = backing.library(fr)
        def product(fr: xsbti.VirtualFileRef): xsbti.compile.analysis.Stamp = backing.product(fr)
        def source(fr: xsbti.VirtualFile): xsbti.compile.analysis.Stamp =
          val path = converter.toPath(fr)
          unmanagedCache
            .get(path)
            .orElse(managedCache.getOrElseUpdate(path, sbt.nio.FileStamper.Hash))
            .map(_.stamp)
            .getOrElse(backing.source(fr))
    },
  )

  private[sbt] def toAbsoluteSource(fc: FileConverter)(pos: Position): Position =
    val newPath: Option[NioPath] = pos
      .sourcePath()
      .asScala
      .flatMap { path =>
        try Some(fc.toPath(VirtualFileRef.of(path)))
        catch
          // catch all to trap wierd path injected by compiler, users, or plugins
          case NonFatal(_) => None
      }

    newPath
      .map { path =>
        new Position:
          override def line(): Optional[Integer] = pos.line()

          override def lineContent(): String = pos.lineContent()

          override def offset(): Optional[Integer] = pos.offset()

          override def pointer(): Optional[Integer] = pos.pointer()

          override def pointerSpace(): Optional[String] = pos.pointerSpace()

          override def sourcePath(): Optional[String] = Optional.of(path.toAbsolutePath.toString)

          override def sourceFile(): Optional[File] =
            (try Some(path.toFile.getAbsoluteFile)
            catch case NonFatal(_) => None).toJava

          override def startOffset(): Optional[Integer] = pos.startOffset()

          override def endOffset(): Optional[Integer] = pos.endOffset()

          override def startLine(): Optional[Integer] = pos.startLine()

          override def startColumn(): Optional[Integer] = pos.startColumn()

          override def endLine(): Optional[Integer] = pos.endLine()

          override def endColumn(): Optional[Integer] = pos.endColumn()
      }
      .getOrElse(pos)
  end toAbsoluteSource

  def defaultTestTasks(key: Scoped): Seq[Setting[?]] =
    inTask(key)(
      Seq(
        tags := Seq(Tags.Test -> 1),
        logBuffered := true
      )
    )

  // TODO: This should be on the new default settings for a project.
  def projectCore: Seq[Setting[?]] = Seq(
    name := thisProject.value.id,
    logManager := LogManager.defaults(extraAppenders.value, ConsoleOut.terminalOut),
    onLoadMessage := (onLoadMessage or
      Def.setting {
        s"set current project to ${name.value} (in build ${thisProjectRef.value.build})"
      }).value
  )

  // Appended to JvmPlugin.projectSettings
  def paths: Seq[Setting[?]] = Seq(
    baseDirectory := thisProject.value.base,
    target := rootOutputDirectory.value.resolve(outputPath.value).toFile(),
    historyPath := (historyPath or rootOutputDirectory(t => Option(t.toFile() / ".history"))).value,
    sourceDirectory := baseDirectory.value / "src",
    sourceManaged := target.value / "src_managed",
    resourceManaged := target.value / "resource_managed",
    // Adds subproject build.sbt files to the global list of build files to monitor
    Scope.Global / checkBuildSources / fileInputs ++= {
      if (Scope.Global / onChangedBuildSource).value != IgnoreSourceChanges then
        Seq(baseDirectory.value.toGlob / "*.sbt")
      else Nil
    },
  )

  lazy val configPaths = sourceConfigPaths ++ resourceConfigPaths ++ outputConfigPaths
  lazy val sourceConfigPaths = Seq(
    sourceDirectory := configSrcSub(sourceDirectory).value,
    sourceManaged := configSrcSub(sourceManaged).value,
    scalaSource := sourceDirectory.value / "scala",
    javaSource := sourceDirectory.value / "java",
    unmanagedSourceDirectories := {
      val early = scalaEarlyVersion.value
      val epochVersion =
        if scalaVersion.value.startsWith("2.") then "2"
        else early
      makeCrossSources(
        scalaSource.value,
        javaSource.value,
        early,
        epochVersion,
        crossPaths.value
      ) ++
        makePluginCrossSources(
          sbtPlugin.value,
          scalaSource.value,
          (pluginCrossBuild / sbtBinaryVersion).value,
          crossPaths.value
        )
    },
    unmanagedSources / fileInputs := {
      val include = (unmanagedSources / includeFilter).value
      val filter = (unmanagedSources / excludeFilter).value match
        // Hidden files are already filtered out by the FileStamps method
        case NothingFilter | HiddenFileFilter => include
        case exclude                          => include -- exclude
      val baseSources =
        if sourcesInBase.value then
          Globs(baseDirectory.value.toPath, recursive = false, filter) :: Nil
        else Nil
      unmanagedSourceDirectories.value
        .map(d => Globs(d.toPath, recursive = true, filter)) ++ baseSources
    },
    unmanagedSources := Def.uncached((unmanagedSources / inputFileStamps).value.map(_._1.toFile)),
    unmanagedSourcesVF := Def.uncached {
      val conv = fileConverter.value
      unmanagedSources.value.toVector.map: x =>
        (conv.toVirtualFile(x.toPath()): HashedVirtualFileRef)
    },
    managedSourceDirectories := Seq(sourceManaged.value),
    managedSources := {
      val stamper = inputFileStamper.value
      val cache = managedFileStampCache.value
      val res = generate(sourceGenerators).value
      res.foreach { f =>
        cache.putIfAbsent(f.toPath, stamper)
      }
      Def.uncached(res)
    },
    managedSourcesVF := Def.uncached {
      val conv = fileConverter.value
      managedSources.value.toVector.map: x =>
        (conv.toVirtualFile(x.toPath()): HashedVirtualFileRef)
    },
    managedSourcePaths / outputFileStamper := sbt.nio.FileStamper.Hash,
    managedSourcePaths := managedSources.value.map(_.toPath),
    sourceGenerators :== Nil,
    sourceDirectories := Classpaths
      .concatSettings(unmanagedSourceDirectories, managedSourceDirectories)
      .value,
    sources := Classpaths.concatDistinct(unmanagedSources, managedSources).value,
    sourcesVF := Def.uncached {
      val conv = fileConverter.value
      val vs = sources.value.toVector.map: x =>
        (conv.toVirtualFile(x.toPath()): HashedVirtualFileRef)
      vs.sortBy(_.id)
    },
  )
  lazy val resourceConfigPaths = Seq(
    resourceDirectory := sourceDirectory.value / "resources",
    resourceManaged := configSrcSub(resourceManaged).value,
    unmanagedResourceDirectories := Seq(resourceDirectory.value),
    managedResourceDirectories := Seq(resourceManaged.value),
    resourceDirectories := Classpaths
      .concatSettings(unmanagedResourceDirectories, managedResourceDirectories)
      .value,
    unmanagedResources / fileInputs := {
      val include = (unmanagedResources / includeFilter).value
      val filter = (unmanagedResources / excludeFilter).value match
        // Hidden files are already filtered out by the FileStamps method
        case NothingFilter | HiddenFileFilter => include
        case exclude                          => include -- exclude
      unmanagedResourceDirectories.value.map(d => Globs(d.toPath, recursive = true, filter))
    },
    unmanagedResources := Def.uncached(
      (unmanagedResources / inputFileStamps).value.map(_._1.toFile)
    ),
    unmanagedResourcesVF := Def.uncached {
      val conv = fileConverter.value
      unmanagedResources.value.toVector.map: x =>
        (conv.toVirtualFile(x.toPath()): HashedVirtualFileRef)
    },
    resourceGenerators :== Nil,
    resourceGenerators += (Def.task {
      PluginDiscovery.writeDescriptors(discoveredSbtPlugins.value, resourceManaged.value)
    }).taskValue,
    managedResources := {
      val files = generate(resourceGenerators).value
      val dirs = managedResourceDirectories.value.map(_.toPath.toAbsolutePath.normalize)
      files.foreach: f =>
        val p = f.toPath.toAbsolutePath.normalize
        if !dirs.exists(p.startsWith) then
          sys.error(
            s"resourceGenerators produced $f outside managedResourceDirectories (${dirs.mkString(", ")}); " +
              "did you mean (Compile / resourceManaged).value instead of resourceManaged.value?"
          )
      files
    },
    managedResourcesVF := Def.uncached {
      val conv = fileConverter.value
      managedResources.value.toVector.map: x =>
        (conv.toVirtualFile(x.toPath()): HashedVirtualFileRef)
    },
    resources := Classpaths.concat(managedResources, unmanagedResources).value,
    resourcesVF := Def.uncached(
      managedResourcesVF.value ++ unmanagedResourcesVF.value
    ),
    ownResourceDigests := Def.uncached {
      val uifs = (unmanagedResources / inputFileStamps).value
      val mifs = (managedResources / inputFileStamps).value
      IncrementalTest.resourceDigests(uifs ++ mifs, resourceDirectories.value)
    },
    resourceDigests := Def.uncached(IncrementalTest.classpathResourceDigestsTask.value),
  )
  lazy val outputConfigPaths: Seq[Setting[?]] = Seq(
    classDirectory := target.value / (prefix(configuration.value.name) + "classes"),
    backendOutput := {
      val converter = fileConverter.value
      val dir = classDirectory.value
      converter.toVirtualFile(dir.toPath)
    },
    earlyOutput / artifactPath := configArtifactPathSetting(artifact, "early").value,
    earlyOutput := {
      (earlyOutput / artifactPath).value match
        case vf: VirtualFile => vf
    },
    semanticdbTargetRoot := target.value / (prefix(configuration.value.name) + "meta"),
    compileAnalysisTargetRoot := target.value / (prefix(configuration.value.name) + "zinc"),
    earlyCompileAnalysisTargetRoot := target.value / (prefix(
      configuration.value.name
    ) + "early-zinc"),
    doc / target := target.value / (prefix(configuration.value.name) + "api")
  )

  // This is included into JvmPlugin.projectSettings
  def compileBase =
    inTask(console)(
      Seq(
        scalaInstanceConfig := Compiler
          .scalaInstanceConfigTask(Some(Configurations.ScalaReplTool))
          .value,
        scalaInstance := Compiler.scalaInstanceTask(console / scalaInstanceConfig).value,
      ) ++ compilersSetting
    ) ++ compileBaseGlobal ++ Seq(
      exportPipelining := usePipelining.value,
      useScalaReplJLine :== false,
      scalaInstanceTopLoader := {
        val topLoader = if !useScalaReplJLine.value then
          // the JLineLoader contains the SbtInterfaceClassLoader
          classOf[org.jline.terminal.Terminal].getClassLoader
        else classOf[Compilers].getClassLoader // the SbtInterfaceClassLoader
        // Scala 2.10 shades jline in the console so we need to make sure that it loads a compatible
        // jansi version. Because of the shading, console does not work with the thin client for 2.10.x.
        if scalaVersion.value.startsWith("2.10.") then
          new ClassLoader(topLoader):
            override protected def loadClass(name: String, resolve: Boolean): Class[?] =
              if name.startsWith("org.fusesource") then throw new ClassNotFoundException(name)
              super.loadClass(name, resolve)
        else topLoader
      },
      scalaInstanceConfig := Def.uncached(Compiler.scalaInstanceConfigTask(None).value),
      scalaInstance := Def.uncached(Compiler.scalaInstanceTask(scalaInstanceConfig).value),
      crossVersion := (if crossPaths.value then CrossVersion.binary else CrossVersion.disabled),
      pluginCrossBuild / sbtBinaryVersion := binarySbtVersion(
        (pluginCrossBuild / sbtVersion).value
      ),
      // Use (pluginCrossBuild / sbtVersion) to pick the sbt module to depend from the plugin.
      // Because `pluginCrossBuild / sbtVersion` can be scoped to project level,
      // this setting needs to be set here too.
      pluginCrossBuild / sbtDependency := {
        val app = appConfiguration.value
        val id = app.provider.id
        val sv = (pluginCrossBuild / sbtVersion).value
        val scalaV = (pluginCrossBuild / scalaVersion).value
        val binVersion = (pluginCrossBuild / scalaBinaryVersion).value
        val cross = id.crossVersionedValue match
          case CrossValue.Disabled => Disabled()
          case CrossValue.Full     => CrossVersion.full
          case CrossValue.Binary   => CrossVersion.binary
        val base = ModuleID(id.groupID, id.name, sv).withCrossVersion(cross).platform(Platform.jvm)
        CrossVersion(scalaV, binVersion)(base).withCrossVersion(Disabled())
      },
      crossSbtVersions := Vector((pluginCrossBuild / sbtVersion).value),
      crossTarget := target.value,
      clean := {
        try
          val store = AnalysisUtil.staticCachedStore(
            analysisFile = (Compile / compileAnalysisFile).value.toPath,
            useTextAnalysis = false,
            useConsistent = true,
          )
          // TODO: Uncomment after Zinc update
          // store.clearCache()
        catch case NonFatal(_) => ()
        clean.value
        (ThisBuild / publish / clean).value
      },
      scalaCompilerBridgeBin := Def.uncached {
        if
          val sv = scalaVersion.value
          val hasSbtBridge = ScalaArtifacts.isScala3(sv) || ScalaArtifacts.hasScala2SbtBridge(sv)
          hasSbtBridge
        then Compiler.compilerBridgeFromUpdate.value
        else Vector.empty
      },
      scalaCompilerBridgeJars := (Def.taskDyn {
        val s = streams.value
        val b = scalaCompilerBridgeBin.value
        if b.nonEmpty then Def.task { b }
        else Compiler.scalaCompilerBridgeJarsTask(scalaCompilerBridgeSource, s.log)
      }).value,
      scalaCompilerBridgeSource := ZincLmUtil
        .getDefaultBridgeSourceModule(scalaOrganization.value, scalaVersion.value),
      auxiliaryClassFiles ++= {
        if ScalaArtifacts.isScala3(scalaVersion.value) then List(TastyFiles.instance)
        else Nil
      },
      consoleProject / scalaCompilerBridgeSource := ZincLmUtil.getDefaultBridgeSourceModule(
        ScalaArtifacts.Organization,
        appConfiguration.value.provider.scalaProvider.version
      ),
      // consoleProject compiles the *build definition*, which targets sbt's own
      // Scala version (the launcher's scalaProvider.version), not the project's.
      // The default `scalaCompilerBridgeBin` resolves via the `update` report,
      // which uses the project's scalaVersion; resolve the pre-built Scala 3
      // bridge directly for sbt's Scala version instead. See sbt/sbt#7722.
      consoleProject / scalaCompilerBridgeBin := Def.uncached {
        val sv = appConfiguration.value.provider.scalaProvider.version
        val st = state.value
        val g = BuildPaths.getGlobalBase(st)
        val zincDir = BuildPaths.getZincDirectory(st, g)
        val conv = fileConverter.value
        Compiler
          .scala3ConsoleProjectBridgeJar(
            scalaVersion = sv,
            scalaOrg = ScalaArtifacts.Organization,
            dr = (LocalRootProject / dependencyResolution).value,
            retrieveDir = zincDir,
            log = streams.value.log,
          )
          .toVector
          .map(jar => conv.toVirtualFile(jar.toPath()): HashedVirtualFileRef)
      },
      classpathOptions := ClasspathOptionsUtil.noboot(scalaVersion.value),
      console / classpathOptions := ClasspathOptionsUtil.replNoboot(scalaVersion.value),
    )

  private lazy val compileBaseGlobal: Seq[Setting[?]] = globalDefaults(
    Seq(
      auxiliaryClassFiles :== Nil,
      incOptions := Def.uncached(IncOptions.of()),
      compileOrder :== CompileOrder.Mixed,
      javacOptions :== Nil,
      scalacOptions :== Nil,
      scalaVersion := appConfiguration.value.provider.scalaProvider.version,
      derive(
        scalaDynVersion := {
          val sv = scalaVersion.value
          val log = streams.value.log
          LibraryManagement.resolveDynamicScalaVersion(sv, sbtVersion.value, log)
        }
      ),
      consoleProject := ConsoleProject.consoleProjectTask.value,
      consoleProject / scalaInstance := {
        // Use the classloader that has `ConsoleProjectBindings` as the top so
        // that code generated by `initialCommands` in the REPL sees the same
        // class instance that sbt has set fields on. See sbt/sbt#7722.
        val topLoader = classOf[ConsoleProjectBindings.type].getClassLoader
        val scalaProvider = appConfiguration.value.provider.scalaProvider
        val launcherJars = scalaProvider.jars
        val libraryJars = launcherJars.filter { jar =>
          jar.getName == "scala-library.jar" || jar.getName.startsWith("scala3-library_3")
        }
        // Scala 3.8+ extracted ReplDriver from scala3-compiler_3 into scala3-repl_3,
        // which the sbt launcher does not ship. Resolve it explicitly so that
        // consoleProject can start the Scala 3 REPL. See sbt/sbt#7722.
        val st = state.value
        val g = BuildPaths.getGlobalBase(st)
        val zincDir = BuildPaths.getZincDirectory(st, g)
        val replToolJars = Compiler.scala3ReplToolJars(
          scalaVersion = scalaProvider.version,
          scalaOrg = ScalaArtifacts.Organization,
          dr = (LocalRootProject / dependencyResolution).value,
          retrieveDir = zincDir,
          log = streams.value.log,
        )
        val allJars = (launcherJars.toSeq ++ replToolJars).distinct
        Compiler.makeScalaInstance(
          scalaProvider.version,
          libraryJars,
          allJars,
          replToolJars,
          st,
          topLoader,
        )
      },
      derive(crossScalaVersions := Seq(scalaVersion.value)),
      derive(compilersSetting),
      derive(scalaBinaryVersion := binaryScalaVersion(scalaVersion.value)),
      derive(scalaEarlyVersion := CrossVersion.earlyScalaVersion(scalaVersion.value)),
      derive(
        resolvedScalacOptions := Compiler
          .resolveVirtualizedScalacOptions(scalacOptions.value, rootPaths.value)
      ),
    )
  )

  def makeCrossSources(
      scalaSrcDir: File,
      javaSrcDir: File,
      sv: String,
      epochVersion: String,
      cross: Boolean
  ): Seq[File] =
    if cross then
      Seq(
        scalaSrcDir,
        scalaSrcDir.getParentFile / s"${scalaSrcDir.name}-$sv",
        scalaSrcDir.getParentFile / s"${scalaSrcDir.name}-$epochVersion",
        javaSrcDir,
      ).distinct
    else Seq(scalaSrcDir, javaSrcDir)

  def makeCrossSources(
      scalaSrcDir: File,
      javaSrcDir: File,
      sv: String,
      cross: Boolean
  ): Seq[File] =
    if cross then
      Seq(scalaSrcDir.getParentFile / s"${scalaSrcDir.name}-$sv", scalaSrcDir, javaSrcDir)
    else Seq(scalaSrcDir, javaSrcDir)

  def makePluginCrossSources(
      isPlugin: Boolean,
      scalaSrcDir: File,
      sbtBinaryV: String,
      cross: Boolean
  ): Seq[File] =
    if cross && isPlugin then
      Vector(scalaSrcDir.getParentFile / s"${scalaSrcDir.name}-sbt-$sbtBinaryV")
    else Vector()

  def makeCrossTarget(
      t: File,
      scalaVersion: String,
      scalaBinaryVersion: String,
      sbtv: String,
      plugin: Boolean,
      cross: Boolean
  ): File =
    val scalaSuffix =
      if ScalaArtifacts.isScala3(scalaVersion) then scalaVersion else scalaBinaryVersion
    val scalaBase = if cross then t / ("scala-" + scalaSuffix) else t
    if plugin then scalaBase / ("sbt-" + sbtv) else scalaBase

  def compilersSetting =
    compilers := Def.uncached {
      val st = state.value
      val g = BuildPaths.getGlobalBase(st)
      val zincDir = BuildPaths.getZincDirectory(st, g)
      val app = appConfiguration.value
      val launcher = app.provider.scalaProvider.launcher
      val dr = scalaCompilerBridgeDependencyResolution.value
      val conv = fileConverter.value
      val scalac =
        scalaCompilerBridgeBin.value.toList match
          case jar :: xs =>
            AlternativeZincUtil.scalaCompiler(
              scalaInstance = scalaInstance.value,
              classpathOptions = classpathOptions.value,
              compilerBridgeJar = conv.toPath(jar).toFile(),
              classLoaderCache = st.get(BasicKeys.classLoaderCache)
            )
          case Nil =>
            ZincLmUtil.scalaCompiler(
              scalaInstance = scalaInstance.value,
              classpathOptions = classpathOptions.value,
              globalLock = launcher.globalLock,
              componentProvider = app.provider.components,
              secondaryCacheDir = Option(zincDir),
              dependencyResolution = dr,
              compilerBridgeSource = scalaCompilerBridgeSource.value,
              scalaJarsTarget = zincDir,
              classLoaderCache = st.get(BasicKeys.classLoaderCache),
              log = streams.value.log
            )
      val compilers = ZincUtil.compilers(
        instance = scalaInstance.value,
        classpathOptions = classpathOptions.value,
        javaHome = javaHome.value.map(_.toPath),
        scalac
      )
      val classLoaderCache = state.value.classLoaderCache
      if java.lang.Boolean.getBoolean("sbt.disable.interface.classloader.cache") then compilers
      else
        compilers.withScalac(
          compilers.scalac match
            case x: AnalyzingCompiler => x.withClassLoaderCache(classLoaderCache)
            case x                    => x
        )
    }

  lazy val configTasks: Seq[Setting[?]] = docTaskSettings(doc) ++
    inTask(compile)(compileInputsSettings) ++
    inTask(compileJava)(
      Seq(
        compileInputs := Def.uncached {
          val opts = (compileJava / compileOptions).value
          (compile / compileInputs).value.withOptions(opts)
        },
        compileOptions := Def.uncached {
          val opts = (compile / compileOptions).value
          val cp0 = dependencyClasspath.value
          val converter = fileConverter.value
          // backendOutput is a settingKey: its listing is captured at project load, so re-convert
          val cp = converter.toVirtualFile(converter.toPath(backendOutput.value)) +:
            data(cp0).map(converter.toVirtualFile)
          opts.withClasspath(cp.toArray)
        },
        compileInputs2 := Def.uncached {
          compileScalaBackend.value
          val (_, _, packedBackendOutput) = compileIncremental.value
          val inputs = compileInputs.value
          val c = fileConverter.value
          CompileInputs2(
            packedBackendOutput +: data(dependencyClasspath.value).toVector,
            sourcesVF.value,
            inputs.options.scalacOptions.toVector,
            javacOptions.value.toVector,
            outputPath.value + prefix(configuration.value.name),
            c.toVirtualFile(inputs.setup.cacheFile.toPath),
            extraIncOptions.value.toVector,
            scalaVersion.value,
            compileOrder.value.name,
            incOptions.value.pipelining,
          )
        }
      )
    ) ++
    configGlobal ++ compileAnalysisSettings ++ Seq(
      compileOutputs := Def.uncached {
        import scala.jdk.CollectionConverters.*
        val c = fileConverter.value
        val (_, vfDir, packedDir) = compileIncremental.value
        val classFiles = compile.value.readStamps.getAllProductStamps.keySet.asScala
        classFiles.toSeq.map(c.toPath) :+
          compileAnalysisFile.value.toPath :+
          c.toPath(vfDir) :+
          c.toPath(packedDir)
      },
      compileOutputs := Def.uncached(compileOutputs.triggeredBy(compile).value),
      tastyFiles := Def.taskIf {
        if ScalaArtifacts.isScala3(scalaVersion.value) then
          val _ = compile.value
          val c = fileConverter.value
          val dir = c.toPath(backendOutput.value).toFile
          val tastyFiles = dir.**("*.tasty").get()
          tastyFiles.map(_.getAbsoluteFile)
        else Nil
      }.value,
      tastyFilesVF := Def.uncached {
        val conv = fileConverter.value
        tastyFiles.value.map: x =>
          (conv.toVirtualFile(x.toPath()): HashedVirtualFileRef)
      },
      clean := {
        (compileOutputs / clean).value
        (products / clean).value
      },
      earlyOutputPing := Def.uncached(Def.promise[Boolean]),
      compileProgress := Def.uncached {
        val s = streams.value
        val promise = earlyOutputPing.value
        val mn = moduleName.value
        val c = configuration.value
        new CompileProgress:
          override def afterEarlyOutput(isSuccess: Boolean): Unit =
            if isSuccess then s.log.debug(s"[$mn / $c] early output is success")
            else s.log.debug(s"[$mn / $c] early output can't be made because of macros")
            promise.complete(Result.Value(isSuccess))
      },
      compileEarly := Def.uncached(compileEarlyTask.value),
      compile := Def.uncached(compileTask.value),
      compileScalaBackend := Def.uncached(compileScalaBackendTask.value),
      compileJava := Def.uncached(compileJavaTask.value),
      compileJava / cacheStores := (compile / cacheStores).value,
      compileSplit := {
        // conditional task
        if incOptions.value.pipelining then Def.uncached(compileJava.value)
        else Def.uncached(compileScalaBackend.value)
      },
      internalDependencyConfigurations := InternalDependencies.configurations.value,
      manipulateBytecode := Def.uncached(compileSplit.value),
      printWarnings := printWarningsTask.value,
      compileAnalysisFilename := Def.uncached {
        // Here, if the user wants cross-scala-versioning, we also append it
        // to the analysis cache, so we keep the scala versions separated.
        val binVersion = scalaBinaryVersion.value
        val extra =
          if crossPaths.value then s"_$binVersion"
          else ""
        s"inc_compile$extra.zip"
      },
      earlyCompileAnalysisFile := {
        earlyCompileAnalysisTargetRoot.value / compileAnalysisFilename.value
      },
      compileAnalysisFile := {
        compileAnalysisTargetRoot.value / compileAnalysisFilename.value
      },
      externalHooks := Def.uncached(IncOptions.defaultExternal),
      zincCompilationListeners := Seq.empty,
      incOptions := Def.uncached {
        val old = incOptions.value
        val extHooks = externalHooks.value
        val newExtHooks = extHooks.withInvalidationProfiler(() =>
          new DefaultRunProfiler(zincCompilationListeners.value)
        )
        old
          .withAuxiliaryClassFiles(auxiliaryClassFiles.value.toArray)
          .withExternalHooks(newExtHooks)
          .withClassfileManagerType(
            Option(
              TransactionalManagerType
                .of( // https://github.com/sbt/sbt/issues/1673
                  crossTarget.value / s"${prefix(configuration.value.name)}classes.bak",
                  streams.value.log
                ): ClassFileManagerType
            ).toJava
          )
          .withPipelining(usePipelining.value)
      },
      scalacOptions := {
        val old = scalacOptions.value
        if sbtPlugin.value && VersionNumber(scalaVersion.value)
            .matchesSemVer(SemanticSelector("=2.12"))
        then old ++ Seq("-Wconf:cat=unused-nowarn:s", "-Xsource:3")
        else old
      },
      persistJarClasspath :== true,
      classpathEntryDefinesClassVF := Def.uncached {
        val cache =
          if persistJarClasspath.value then classpathDefinesClassCache.value
          else VirtualFileValueCache.definesClassCache(fileConverter.value)
        cache.get
      },
      compileIncSetup := Def.uncached(compileIncSetupTask.value),
      console := Compiler.consoleTask.value,
      // Strip pipelining flags before they reach the REPL (#8921).
      console / scalacOptions := Compiler.toConsoleScalacOptions(scalacOptions.value),
      console / forkOptions := Def.uncached(Compiler.consoleForkOptions.value),
      // fork when sbt is launched with --server
      console / fork := true,
      collectAnalyses := Definition.collectAnalysesTask.map(_ => ()).value,
      consoleQuick := consoleQuickTask.value,
      consoleQuick / scalacOptions := Compiler.toConsoleScalacOptions(scalacOptions.value),
      consoleQuick / forkOptions := Def.uncached((console / forkOptions).value),
      discoveredMainClasses := compile
        .map(discoverMainClasses)
        .storeAs(discoveredMainClasses)
        .triggeredBy(compile)
        .value,
      discoveredSbtPlugins := Def.uncached(discoverSbtPluginNames.value),
      // This fork options, scoped to the configuration is used for tests
      forkOptions := Def.uncached(forkOptionsTask.value),
      selectMainClass := mainClass.value orElse askForMainClass(discoveredMainClasses.value),
      run / mainClass := (run / selectMainClass).value,
      mainClass := Def.uncached {
        // Suppress warning for run/test commands (user is actively running, warning is noise)
        def isRunOrTestCommand(s: String): Boolean = s match
          case "run" | "runMain" | "bgRun" | "bgRunMain" | "fgRun" | "fgRunMain" => true
          case "test" | "testFull" | "testOnly" | "testQuick" | "testSelected"   => true
          case _                                                                 => false
        val logWarning = state.value.currentCommand.forall(!_.commandLine.split(" ").exists {
          case s if isRunOrTestCommand(s) => true
          case r                          =>
            // Handle both "/" (new syntax like Test/run) and ":" (old syntax like test:run)
            r.split("[/:]") match
              case Array(parts*) =>
                parts.lastOption match
                  case Some(s) if isRunOrTestCommand(s) => true
                  case _                                => false
        })
        pickMainClassOrWarn(discoveredMainClasses.value, streams.value.log, logWarning)
      },
      fgRun := runTask(fullClasspath, (run / mainClass), (run / runner)).evaluated,
      fgRunMain := runMainTask(fullClasspath, (run / runner)).evaluated,
      copyResources := copyResourcesTask.value,
    ) ++ RunUtil.configTasks(This, exportedProductJars) ++ inTask(run)(
      runnerSettings ++ newRunnerSettings
    ) ++ compileIncrementalTaskSettings

  private lazy val configGlobal = globalDefaults(
    Seq(
      initialCommands :== "",
      cleanupCommands :== "",
      asciiGraphWidth :== 80
    )
  )

  lazy val projectTasks: Seq[Setting[?]] = Seq(
    cleanFiles := cleanFilesTask.value,
    cleanKeepFiles := Vector.empty,
    cleanKeepGlobs ++= historyPath.value.map(_.toGlob).toVector,
    // clean := Def.taskDyn(Clean.task(resolvedScoped.value.scope, full = true)).value,
    clean := Clean.scopedTask.value,
    transitiveDynamicInputs := Def.uncached(WatchTransitiveDependencies.task.value),
  )

  def generate(generators: SettingKey[Seq[Task[Seq[File]]]]): Initialize[Task[Seq[File]]] =
    generators { _.join.map(_.flatten) }

  def transitiveUpdateTask: Initialize[Task[Seq[UpdateReport]]] =
    import ScopeFilter.Make.*
    val selectDeps = ScopeFilter(inDependencies(ThisProject, includeRoot = false))
    val allUpdates = update.?.all(selectDeps)
    // If I am a "build" (a project inside project/) then I have a globalPluginUpdate.
    Def.task { allUpdates.value.flatten ++ globalPluginUpdate.?.value }

  // Returns the ScalaInstance only if it was not constructed via `update`
  //  This is necessary to prevent cycles between `update` and `scalaInstance`
  private[sbt] def unmanagedScalaInstanceOnly: Initialize[Task[Option[ScalaInstance]]] =
    (Def.task { scalaHome.value }).flatMapTask { case h =>
      if h.isDefined then Def.task(Some(scalaInstance.value))
      else Def.task(None)
    }

  private def testDefaults =
    Defaults.globalDefaults(
      Seq(
        testFrameworks :== sbt.TestFrameworks.All,
        testListeners :== Nil,
        testOptions :== Nil,
        testOptionDigests :== Nil,
        testResultLogger :== TestResultLogger.SilentWhenNoTests,
        testSummary :== SysProp.testSummary,
        testSummaryLogger := TestResultLogger.Defaults.Summary(testSummary.value),
        testTopology :== TestTopology.default,
        testOnly / testFilter :== (IncrementalTest.selectedFilter),
        testSelected / testFilter :== (IncrementalTest.selectedFilter),
        extraTestDigests :== Nil,
      )
    )
  lazy val testTasks: Seq[Setting[?]] = Def.settings(
    testTaskOptions(test),
    testTaskOptions(testOnly),
    testTaskOptions(testSelected),
    testTaskOptions(testQuick),
    testDefaults,
    testQuick / cacheStores := (test / cacheStores).value,
    testFilter / cacheStores := (testQuick / cacheStores).value,
    testOnly / cacheStores := (test / cacheStores).value,
    testSelected / cacheStores := (testOnly / cacheStores).value,
    baseDirectory := {
      if testPersistentWorker.value then (ThisBuild / baseDirectory).value
      else baseDirectory.value
    },
    testLoader := Def.uncached(ClassLoaders.testTask.value),
    loadedTestFrameworks := Def.uncached {
      val loader = testLoader.value
      val log = streams.value.log
      testFrameworks.value.flatMap(f => f.create(loader, log).map(x => (f, x))).toMap
    },
    definedTests := Def.uncached(detectTests.value),
    definedTestNames := definedTests
      .map(_.map(_.name).distinct)
      .storeAs(definedTestNames)
      .triggeredBy(compile)
      .value,
    definedTestDigests := IncrementalTest.definedTestDigestTask.value,
    testQuick / testFilter := Def.uncached(IncrementalTest.filterTask.value),
    extraTestDigests ++= IncrementalTest.extraTestDigestsTask.value,
    executeTests := Def.uncached(Def.taskDyn {
      import sbt.TupleSyntax.*
      val fpm = testForkedParallelism.value
      val pw = testPersistentWorker.value
      // Reuse the ForkedTestGroup concurrency limit as the persistent worker pool cap: never keep
      // more idle worker JVMs around than the number of forked test groups allowed to run at once.
      val pwMax =
        Tags.effectiveLimit(concurrentRestrictions.value, Tags.ForkedTestGroup, 12)
      (
        test / streams,
        loadedTestFrameworks,
        testLoader,
        (test / testGrouping),
        (test / testExecution),
        (test / fullClasspath),
        testForkedParallel.toTaskable,
        (test / javaOptions),
        (classLoaderLayeringStrategy),
        thisProject,
        fileConverter,
      ).flatMapN { (s, lt, tl, gp, ex, cp, fp, jo, clls, thisProj, c) =>
        allTestGroupsTask(
          s,
          lt,
          tl,
          gp,
          ex,
          cp,
          fp,
          fpm,
          jo,
          clls,
          s"${Util.quoteIfNotScalaId(thisProj.id)} / ",
          c,
          pw,
          pwMax,
        )
      }
    }.value),
    // ((streams in test, loadedTestFrameworks, testLoader, testGrouping in test, testExecution in test, fullClasspath in test, javaHome in test, testForkedParallel, javaOptions in test) flatMap allTestGroupsTask).value,
    Test / testFull / testResultLogger :== TestResultLogger.SilentWhenNoTests, // https://github.com/sbt/sbt/issues/1185
    testFull := Def.uncached {
      val trl = (Test / testFull / testResultLogger).value
      val taskName = Project.showContextKey(state.value).show(resolvedScoped.value)
      try
        val output = executeTests.value
        TestSummary.append(taskName, output, cached = Vector.empty, adhocOptions = Vector.empty)
        trl.run(streams.value.log, output, taskName)
        // Throw with task name + Output so the aggregation boundary
        // (Aggregation.runTasks) can signal the failure. The throw lives here
        // rather than in TestResultLogger so user-overridden loggers
        // cannot accidentally suppress the failure signal.
        output.overall match
          case TestResult.Error | TestResult.Failed =>
            throw new TestsFailedException(taskName, Some(output))
          case _ => ()
        output.overall
      catch
        // Tag any no-detail TestsFailedException (legacy executeTests
        // adapters, third-party Tests.Setup actions, anything constructing
        // `new TestsFailedException()` via the back-compat ctor) with the
        // task name on its way out so error reporting has it to show.
        case e: TestsFailedException if e.taskName.isEmpty =>
          throw new TestsFailedException(taskName, e.testOutput)
      finally close(testLoader.value)
      end try
    },
    testSelected := {
      try inputTests(testSelected).evaluated
      finally close(testLoader.value)
    },
    testOnly := {
      try inputTests(testSelected).evaluated
      finally close(testLoader.value)
    },
    testQuick := {
      try inputTests(testQuick).evaluated
      finally close(testLoader.value)
    },
    test := testQuick.evaluated,
  )

  private def close(sbtLoader: ClassLoader): Unit = sbtLoader match
    case u: AutoCloseable   => u.close()
    case c: ClasspathFilter => c.close()
    case _                  =>

  /**
   * A scope whose task axis is set to Zero.
   */
  lazy val TaskZero: Scope = ThisScope.copy(task = Zero)

  /**
   * A scope whose configuration axis is set to Zero.
   */
  lazy val ConfigZero: Scope = ThisScope.copy(config = Zero)
  def testTaskOptions(key: Scoped): Seq[Setting[?]] =
    inTask(key)(
      Seq(
        testListeners := Def.uncached {
          val stateLogLevel = state.value.get(Keys.logLevel.key).getOrElse(Level.Info)
          val others = (TaskZero / testListeners).value
          TestLogger.make(
            streams.value.log,
            closeableTestLogger(
              streamsManager.value,
              (resolvedScoped.value.scope / test),
              logBuffered.value
            ),
            Keys.logLevel.?.value.getOrElse(stateLogLevel),
          ) +: (others :+ TestStatusReporter(
            definedTestDigests.value,
            Def.cacheConfiguration.value,
            others.collect { case l: JUnitXmlTestsListener => l },
          ))
        },
        testOptions := Def.uncached(
          Tests.Listeners(testListeners.value) +: (TaskZero / testOptions).value
        ),
        // This needs to be uncached since testOptions is uncahed.
        testOptionDigests := Def.uncached {
          (TaskZero / testOptions).value.flatMap {
            case Tests.Setup(_, digest)   => Seq(digest)
            case Tests.Cleanup(_, digest) => Seq(digest)
            case Tests.Argument(fm, args) =>
              Seq(
                Digest.sha256Hash(
                  (fm.toSeq.map(_.toString) ++ args).mkString("\n").getBytes("UTF-8")
                )
              )
            case _ => Nil
          }
        },
        testExecution := Def.uncached(testExecutionTask(key).value),
      )
    ) ++ inScope(GlobalScope)(
      Seq(
        derive(testGrouping := Def.uncached {
          if TestTopology.isSingleGroup(
              testTopology.value,
              fork.value
            ) || !parallelExecution.value || !testForkedParallel.value
          then singleTestGroupDefault.value
          else splitTestGroupDefault.value
        })
      )
    )

  private def closeableTestLogger(manager: Streams, baseKey: Scoped, buffered: Boolean)(
      tdef: TestDefinition
  ): TestLogger.PerTest =
    val scope = baseKey.scope
    val extra = scope.extra match
      case Select(x) => x;
      case _         => AttributeMap.empty
    val key = ScopedKey(scope.copy(extra = Select(testExtra(extra, tdef))), baseKey.key)
    val s = manager(key)
    new TestLogger.PerTest(s.log, () => s.close(), buffered)

  def testExtra(extra: AttributeMap, tdef: TestDefinition): AttributeMap =
    val mod = tdef.fingerprint match
      case f: SubclassFingerprint  => f.isModule
      case f: AnnotatedFingerprint => f.isModule
      case _                       => false
    extra.put(name.key, tdef.name).put(isModule, mod)

  def singleTestGroup(key: Scoped): Initialize[Task[Seq[Tests.Group]]] =
    inTask(key, singleTestGroupDefault)
  lazy val singleTestGroupDefault: Initialize[Task[Seq[Tests.Group]]] = Def.task {
    val tests = definedTests.value
    val fk = fork.value
    val opts = forkOptions.value
    Seq(
      new Tests.Group(
        "<default>",
        tests,
        if fk then Tests.SubProcess(opts) else Tests.InProcess,
        Seq.empty
      )
    )
  }

  def splitTestGroup(key: Scoped): Initialize[Task[Seq[Tests.Group]]] =
    inTask(key, splitTestGroupDefault)

  lazy val splitTestGroupDefault: Initialize[Task[Seq[Tests.Group]]] = Def.taskIf {
    if
      val tests = definedTests.value
      val byName = tests.groupBy(_.name).toVector.sortBy(_._1)
      val reqSplit = TestTopology.requestedSplit(testTopology.value)
      val n = math.max(
        1,
        math.min(math.min(workerMaxInstances.value, byName.size), reqSplit)
      )
      fork.value && n > 1
    then
      val tests = definedTests.value
      val opts = forkOptions.value
      val byName = tests.groupBy(_.name).toVector.sortBy(_._1)
      val reqSplit = TestTopology.requestedSplit(testTopology.value)
      val n = math.max(
        1,
        math.min(math.min(workerMaxInstances.value, byName.size), reqSplit)
      )
      val buckets = Array.fill(n)(Vector.newBuilder[TestDefinition])
      byName.zipWithIndex.foreach { case ((_, defs), i) => buckets(i % n) ++= defs }
      buckets.toVector.zipWithIndex.collect {
        case (b, i) if b.result().nonEmpty =>
          new Tests.Group(s"<split-$i>", b.result(), Tests.SubProcess(opts), Seq.empty)
      } else singleTestGroupDefault.value
  }

  def forkOptionsTask: Initialize[Task[ForkOptions]] =
    Def.task {
      val canUseArgumentsFile = sys.props
        .getOrElse("java.vm.specification.version", "1")
        .toFloat >= 9.0
      ForkOptions(
        javaHome = javaHome.value,
        outputStrategy = outputStrategy.value,
        // bootJars is empty by default because only jars on the user's classpath should be on the boot classpath
        bootJars = Vector(),
        workingDirectory = Some(baseDirectory.value),
        runJVMOptions = javaOptions.value.toVector,
        connectInput = connectInput.value,
        envVars = envVars.value,
        canUseArgumentsFile = Some(canUseArgumentsFile)
      )
    }

  /** Fork options for run-like tasks: the forked process inherits sbt's working directory. */
  private[sbt] def runForkOptionsTask: Initialize[Task[ForkOptions]] =
    Def.task {
      // this uses Compile / run / baseDirectory, which defaults to ThisBuild / baseDirectory
      forkOptionsTask.value
        .withWorkingDirectory(Some(baseDirectory.value))
    }

  def testExecutionTask(task: Scoped): Initialize[Task[Tests.Execution]] =
    Def.task {
      val topo = (task / testTopology).value
      new Tests.Execution(
        (task / testOptions).value,
        (task / parallelExecution).value,
        (topo match
          case TestTopology.SubprojectExclusive => Vector((Tags.ExclusiveTestGroup, 1))
          case _                                => Vector()
        ) ++ (task / tags).value
      )
    }

  def inputTests(key: InputKey[?]): Initialize[InputTask[TestResult]] =
    inputTests0.mapReferenced(Def.mapScope((s) => s.rescope(key.key)))

  private lazy val inputTests0: Initialize[InputTask[TestResult]] =
    val parser =
      loadForParser(definedTestNames)((s, i) => testOnlyParserWithOption(s, i getOrElse Nil))
    ParserGen(parser).flatMapTask { parsed =>
      val (selected, frameworkOptions, adhocOptions) = parsed
      val s = streams.value
      val filter = testFilter.value
      val config = testExecution.value
      val cacheTestResult = adhocOptions
        .collectFirst { case Tests.AdhocOption.CacheTestResult(enabled) =>
          enabled
        }
        .getOrElse(SysProp.cacheTestResult)
      val st = state.value
      given display: Show[ScopedKey[?]] = Project.showContextKey(st)
      val modifiedOpts =
        Tests.ExplicitlyRequestedNames(selected) +:
          Tests.Filters(
            IncrementalTest.withCacheTestResult(cacheTestResult)(
              filter(
                selected ++ (if frameworkOptions.nonEmpty then Seq("--") ++ frameworkOptions
                             else Nil)
              )
            )
          ) +:
          Tests.Argument(frameworkOptions*) +: config.options
      modifiedOpts.foreach: opt =>
        opt match
          case Tests.Listeners(listeners) =>
            listeners.toList.foreach: l =>
              l match
                case r: TestStatusReporter =>
                  r.setCacheTestResult(cacheTestResult)
                  if frameworkOptions.nonEmpty then r.setArguments(frameworkOptions)
                case _ => ()
          case _ => ()
      val statusReporters = modifiedOpts.flatMap:
        case Tests.Listeners(ls) => ls.collect { case r: TestStatusReporter => r }
        case _                   => Nil
      val newConfig = config.copy(options = modifiedOpts)
      val output = allTestGroupsTask(
        s,
        loadedTestFrameworks.value,
        testLoader.value,
        testGrouping.value,
        newConfig,
        fullClasspath.value,
        testForkedParallel.value,
        testForkedParallelism.value,
        javaOptions.value,
        classLoaderLayeringStrategy.value,
        projectId = s"${Util.quoteIfNotScalaId(thisProject.value.id)} / ",
        converter = fileConverter.value,
        persistentWorker = testPersistentWorker.value,
        persistentWorkerPoolMax =
          Tags.effectiveLimit(concurrentRestrictions.value, Tags.ForkedTestGroup, 12),
      )
      val taskName = display.show(resolvedScoped.value)
      val trl = testResultLogger.value
      val digests = definedTestDigests.value
      val cacheConfig = Def.cacheConfiguration.value
      val scopedStr = Def.resolvedScopedStr.value
      (Def
        .value[Task[Tests.Output]] { output })
        .map: out =>
          val cached = IncrementalTest.cachedTestNames(
            digests,
            cacheConfig,
            scopedStr,
            out.events.keySet,
            selected,
            frameworkOptions,
            cacheTestResult,
          )
          statusReporters.foreach(_.restoreReports(cached))
          TestSummary.append(taskName, out, cached, adhocOptions.toVector)
          try
            trl.run(s.log, out, taskName, cached)
            out.overall match
              case TestResult.Error | TestResult.Failed =>
                throw new TestsFailedException(taskName, Some(out))
              case _ => ()
            out.overall
          catch
            // Tag any no-detail TestsFailedException with the task name
            // on its way out, mirroring the catch in `testFull`.
            case e: TestsFailedException if e.taskName.isEmpty =>
              throw new TestsFailedException(taskName, e.testOutput)
    }
  end inputTests0

  def createTestRunners(
      frameworks: Map[TestFramework, Framework],
      loader: ClassLoader,
      config: Tests.Execution
  ): Map[TestFramework, Runner] =
    import Tests.Argument
    val opts = config.options.toList
    frameworks.map { (tf, f) =>
      val args = opts.flatMap {
        case Argument(None | Some(`tf`), args) => args
        case _                                 => Nil
      }
      val mainRunner = f.runner(args.toArray, Array.empty[String], loader)
      tf -> mainRunner
    }

  private[sbt] def allTestGroupsTask(
      s: TaskStreams,
      frameworks: Map[TestFramework, Framework],
      loader: ClassLoader,
      groups: Seq[Tests.Group],
      config: Tests.Execution,
      cp: Classpath,
      converter: FileConverter,
  ): Task[Tests.Output] =
    allTestGroupsTask(
      s,
      frameworks,
      loader,
      groups,
      config,
      cp,
      forkedParallelExecution = false,
      forkedParallelism = None,
      javaOptions = Nil,
      strategy = ClassLoaderLayeringStrategy.ScalaLibrary,
      projectId = "",
      converter = converter,
    )

  private[sbt] def allTestGroupsTask(
      s: TaskStreams,
      frameworks: Map[TestFramework, Framework],
      loader: ClassLoader,
      groups: Seq[Tests.Group],
      config: Tests.Execution,
      cp: Classpath,
      converter: FileConverter,
      forkedParallelExecution: Boolean,
  ): Task[Tests.Output] =
    allTestGroupsTask(
      s,
      frameworks,
      loader,
      groups,
      config,
      cp,
      forkedParallelExecution,
      forkedParallelism = None,
      javaOptions = Nil,
      strategy = ClassLoaderLayeringStrategy.ScalaLibrary,
      projectId = "",
      converter = converter,
    )

  // Binary compatibility overload for sbt 2.0.0-RC7
  private[sbt] def allTestGroupsTask(
      s: TaskStreams,
      frameworks: Map[TestFramework, Framework],
      loader: ClassLoader,
      groups: Seq[Tests.Group],
      config: Tests.Execution,
      cp: Classpath,
      forkedParallelExecution: Boolean,
      javaOptions: Seq[String],
      strategy: ClassLoaderLayeringStrategy,
      projectId: String,
      converter: FileConverter,
  ): Task[Tests.Output] =
    allTestGroupsTask(
      s,
      frameworks,
      loader,
      groups,
      config,
      cp,
      forkedParallelExecution,
      forkedParallelism = None,
      javaOptions,
      strategy,
      projectId,
      converter,
    )

  private[sbt] def allTestGroupsTask(
      s: TaskStreams,
      frameworks: Map[TestFramework, Framework],
      loader: ClassLoader,
      groups: Seq[Tests.Group],
      config: Tests.Execution,
      cp: Classpath,
      forkedParallelExecution: Boolean,
      forkedParallelism: Option[Int],
      javaOptions: Seq[String],
      strategy: ClassLoaderLayeringStrategy,
      projectId: String,
      converter: FileConverter,
  ): Task[Tests.Output] =
    allTestGroupsTask(
      s,
      frameworks,
      loader,
      groups,
      config,
      cp,
      forkedParallelExecution,
      forkedParallelism,
      javaOptions,
      strategy,
      projectId,
      converter,
      persistentWorker = false,
      persistentWorkerPoolMax = 1,
    )

  private[sbt] def allTestGroupsTask(
      s: TaskStreams,
      frameworks: Map[TestFramework, Framework],
      loader: ClassLoader,
      groups: Seq[Tests.Group],
      config: Tests.Execution,
      cp: Classpath,
      forkedParallelExecution: Boolean,
      forkedParallelism: Option[Int],
      javaOptions: Seq[String],
      strategy: ClassLoaderLayeringStrategy,
      projectId: String,
      converter: FileConverter,
      persistentWorker: Boolean,
      persistentWorkerPoolMax: Int,
  ): Task[Tests.Output] =
    val processedOptions: Map[Tests.Group, Tests.ProcessedOptions] =
      groups
        .map(group => group -> Tests.processOptions(config, group.tests.toVector, s.log))
        .toMap

    val testDefinitions: Iterable[TestDefinition] = processedOptions.values.flatMap(_.tests)

    val filteredFrameworks: Map[TestFramework, Framework] = frameworks.filter {
      case (_, framework) =>
        TestFramework.getFingerprints(framework).exists { t =>
          testDefinitions.exists { (test) =>
            TestFramework.matches(t, test.fingerprint)
          }
        }
    }

    val runners = createTestRunners(filteredFrameworks, loader, config)

    val exclusive = config.tags.exists(_._1 == Tags.ExclusiveTestGroup)
    // Under an exclusive topology, config.tags move to a Span-tagged bracket task holding
    // them for the whole setup/main/cleanup span; the inner tasks must not repeat them.
    val innerTags = if exclusive then Vector() else config.tags
    val groupTasks = groups map { group =>
      group.runPolicy match
        case Tests.SubProcess(opts) =>
          s.log.debug(s"javaOptions: ${opts.runJVMOptions}")
          val forkedConfig = config.copy(
            parallel = config.parallel && forkedParallelExecution,
            tags = innerTags
          )
          s.log.debug(
            s"Forking tests - parallelism = ${forkedConfig.parallel}, threads = ${forkedParallelism.getOrElse("auto")}"
          )
          ForkTests(
            runners,
            processedOptions(group),
            forkedConfig,
            data(cp),
            converter,
            opts,
            s.log,
            forkedParallelism,
            strategy != ClassLoaderLayeringStrategy.Raw,
            persistentWorker,
            persistentWorkerPoolMax,
            Vector((Tags.ForkedTestGroup, 1)) ++ innerTags ++ group.tags*
          )
        case Tests.InProcess =>
          if javaOptions.nonEmpty then
            s.log.warn("javaOptions will be ignored, fork is set to false")
          Tests(
            frameworks,
            loader,
            runners,
            processedOptions(group),
            config.copy(tags = innerTags ++ group.tags),
            s.log
          )
    }
    val folded = Tests.foldTasks(groupTasks, config.parallel)
    val output =
      if exclusive then nop.tagw((config.tags :+ (Tags.Span, 1))*).flatMap(_ => folded)
      else folded
    val result = output map { out =>
      out.events.foreachEntry { (suite, e) =>
        if strategy != ClassLoaderLayeringStrategy.Flat ||
          strategy != ClassLoaderLayeringStrategy.ScalaLibrary
        then
          (e.throwables ++ e.throwables.flatMap(t => Option(t.getCause)))
            .find { t =>
              t.isInstanceOf[NoClassDefFoundError] ||
              t.isInstanceOf[IllegalAccessError] ||
              t.isInstanceOf[ClassNotFoundException]
            }
            .foreach { t =>
              s.log.error(
                s"Test suite $suite failed with $t.\nThis may be due to the "
                  + s"ClassLoaderLayeringStrategy ($strategy) used by your task.\n"
                  + "To improve performance and reduce memory, sbt attempts to cache the"
                  + " class loaders used to load the project dependencies.\n"
                  + "The project class files are loaded in a separate class loader that is"
                  + " created for each test run.\nThe test class loader accesses the project"
                  + " dependency classes using the cached project dependency classloader.\nWith"
                  + " this approach, class loading may fail under the following conditions:\n\n"
                  + " * Dependencies use reflection to access classes in your project's"
                  + " classpath.\n   Java serialization/deserialization may cause this.\n"
                  + " * An open package is accessed across layers. If the project's classes"
                  + " access or extend\n   jvm package private classes defined in a"
                  + " project dependency, it may cause an IllegalAccessError\n   because the"
                  + " jvm enforces package private at the classloader level.\n\n"
                  + "These issues, along with others that were not enumerated above, may be"
                  + " resolved by changing the class loader layering strategy.\n"
                  + "The Flat and ScalaLibrary strategies bundle the full project classpath in"
                  + " the same class loader.\nTo use one of these strategies, set the "
                  + " ClassLoaderLayeringStrategy key\nin your configuration, for example:\n\n"
                  + s"set ${projectId}Test / classLoaderLayeringStrategy :="
                  + " ClassLoaderLayeringStrategy.ScalaLibrary\n"
                  + s"set ${projectId}Test / classLoaderLayeringStrategy :="
                  + " ClassLoaderLayeringStrategy.Flat\n\n"
                  + "See ClassLoaderLayeringStrategy.scala for the full list of options."
              )
            }
      }
      val summaries =
        runners.map: (tf, r) =>
          Tests.Summary(frameworks(tf).name, r.done())
      out.copy(summaries = summaries)
    }
    // Def.value[Task[Tests.Output]] {
    result
  end allTestGroupsTask

  def detectTests: Initialize[Task[Seq[TestDefinition]]] =
    Def.task {
      Tests.discover(loadedTestFrameworks.value.values.toList, compile.value, streams.value.log)._1
    }
  def defaultRestrictions: Initialize[Seq[Tags.Rule]] =
    Def.setting {
      val par = parallelExecution.value
      val max = EvaluateTask.SystemProcessors
      val maxWorker = workerMaxInstances.value
      if maxWorker < 1 then sys.error("workerMaxInstances must be >= 1")
      Tags.limitAll(if par then max else 1) ::
        Tags.limit(Tags.ForkedTestGroup, maxWorker) ::
        Tags.exclusiveWithin(Tags.ExclusiveTestGroup, Tags.Test) ::
        Tags.exclusiveGroup(Tags.Clean) ::
        Nil
    }

  lazy val packageBase: Seq[Setting[?]] = Seq(
    artifact := Artifact(moduleName.value)
  ) ++ Defaults.globalDefaults(
    Seq(
      packageOptions :== Nil,
      artifactName :== (Artifact.artifactName)
    )
  )

  lazy val packageConfig: Seq[Setting[?]] =
    inTask(packageBin)(
      Seq(
        packageOptions := {
          val n = name.value
          val ver = version.value
          val org = organization.value
          val orgName = organizationName.value
          val main = mainClass.value
          val ts = packageTimestamp.value
          val old = packageOptions.value

          Pkg.addSpecManifestAttributes(n, ver, orgName) +:
            Pkg.addImplManifestAttributes(n, ver, homepage.value, org, orgName) +:
            Pkg.setFixedTimestamp(ts) +:
            main.map(Pkg.MainClass.apply) ++: old
        }
      )
    ) ++
      inTask(packageSrc)(
        Seq(
          packageOptions := {
            val old = packageOptions.value
            val ts = packageTimestamp.value
            Pkg.addSpecManifestAttributes(
              name.value,
              version.value,
              organizationName.value
            ) +: Pkg.setFixedTimestamp(ts) +: old
          }
        )
      ) ++
      packageTaskSettings(packageBin, packageBinMappings) ++
      packageTaskSettings(packageSrc, packageSrcMappings) ++
      packageTaskSettings(packageDoc, packageDocMappings) ++
      packageTaskSettings(packageInternal, packageBin / mappings) ++
      inTask(packageInternal)(Seq(artifactName :== Artifact.internalArtifactName)) ++
      Seq(Keys.`package` := packageBin.value)

  def packageBinMappings: Initialize[Task[Seq[(HashedVirtualFileRef, String)]]] =
    Def.task {
      val converter = fileConverter.value
      val classDirPath = classDirectory.value.toPath.toAbsolutePath.normalize
      val xs = products.value
      val allMappings = xs
        .flatMap(Path.allSubpaths)
        .filter(_._1.isFile())
      val resourcePaths = allMappings.collect {
        case (p, path) if !p.toPath.toAbsolutePath.normalize.startsWith(classDirPath) => path
      }.toSet
      allMappings
        .filterNot { (p, path) =>
          (resourcePaths(path) || Compiler.stagedWriteTargets(path).exists(resourcePaths)) &&
          p.toPath.toAbsolutePath.normalize.startsWith(classDirPath)
        }
        .map { (p, path) =>
          val vf = converter.toVirtualFile(p.toPath())
          (vf: HashedVirtualFileRef) -> path
        }
    }

  def packageDocMappings: Initialize[Task[Seq[(HashedVirtualFileRef, String)]]] =
    Def.task {
      val converter = fileConverter.value
      val d = doc.value
      Path
        .allSubpaths(d)
        .toSeq
        .withFilter(_._1.isFile())
        .map { (p, path) =>
          val vf = converter.toVirtualFile(p.toPath())
          (vf: HashedVirtualFileRef) -> path
        }
    }

  def packageSrcMappings: Initialize[Task[Seq[(HashedVirtualFileRef, String)]]] =
    concatMappings(resourceMappings, sourceMappings)

  private type Mappings = Initialize[Task[Seq[(HashedVirtualFileRef, String)]]]
  def concatMappings(as: Mappings, bs: Mappings): Mappings =
    as.zipWith(bs) {
      (
          a: Task[Seq[(HashedVirtualFileRef, String)]],
          b: Task[Seq[(HashedVirtualFileRef, String)]]
      ) =>
        (a, b).mapN {
          case (
                seq1: Seq[(HashedVirtualFileRef, String)],
                seq2: Seq[(HashedVirtualFileRef, String)]
              ) =>
            seq1 ++ seq2
        }
    }

  // drop base directories, since there are no valid mappings for these
  def sourceMappings: Initialize[Task[Seq[(HashedVirtualFileRef, String)]]] =
    Def.task {
      val converter = fileConverter.value
      val sdirs = sourceDirectories.value
      val base = baseDirectory.value
      val relative = (f: File) => relativeTo(sdirs)(f).orElse(relativeTo(base)(f)).orElse(flat(f))
      val exclude = Set(sdirs, base)
      sources.value
        .flatMap {
          case s if !exclude(s) => relative(s).map(s -> _)
          case _                => None
        }
        .map { (p, path) =>
          val vf = converter.toVirtualFile(p.toPath())
          (vf: HashedVirtualFileRef) -> path
        }
    }

  def resourceMappings: Initialize[Task[Seq[(HashedVirtualFileRef, String)]]] =
    relativeMappings(resources, resourceDirectories)

  def relativeMappings(
      files: Taskable[Seq[File]],
      dirs: Taskable[Seq[File]]
  ): Initialize[Task[Seq[(HashedVirtualFileRef, String)]]] =
    Def.task {
      val converter = fileConverter.value
      val rdirs = dirs.toTask.value.toSet
      val relative = (f: File) => relativeTo(rdirs)(f).orElse(flat(f))
      files.toTask.value
        .flatMap {
          case r if !rdirs(r) => relative(r).map(r -> _)
          case _              => None
        }
        .map { (p, path) =>
          val vf = converter.toVirtualFile(p.toPath())
          (vf: HashedVirtualFileRef) -> path
        }
    }

  def collectFiles(
      dirs: Taskable[Seq[File]],
      filter: Taskable[FileFilter],
      excludes: Taskable[FileFilter]
  ): Initialize[Task[Seq[File]]] =
    Def.task {
      dirs.toTask.value.descendantsExcept(filter.toTask.value, excludes.toTask.value).get()
    }

  def relativeMappings( // forward to widened variant
      files: ScopedTaskable[Seq[File]],
      dirs: ScopedTaskable[Seq[File]]
  ): Initialize[Task[Seq[(HashedVirtualFileRef, String)]]] =
    relativeMappings(files: Taskable[Seq[File]], dirs)

  def collectFiles( // forward to widened variant
      dirs: ScopedTaskable[Seq[File]],
      filter: ScopedTaskable[FileFilter],
      excludes: ScopedTaskable[FileFilter]
  ): Initialize[Task[Seq[File]]] = collectFiles(dirs: Taskable[Seq[File]], filter, excludes)

  private[sbt] def configArtifactPathSetting(
      art: SettingKey[Artifact],
      extraPrefix: String
  ): Initialize[VirtualFile] =
    Def.setting {
      val f = artifactName.value
      val converter = fileConverter.value
      val p = target.value /
        (prefix(configuration.value.name) + extraPrefix) / f(
          ScalaVersion(
            (artifactName / scalaVersion).value,
            (artifactName / scalaBinaryVersion).value
          ),
          projectID.value,
          art.value
        )
      converter.toVirtualFile(p.toPath())
    }

  private[sbt] def prefixArtifactPathSetting(
      art: SettingKey[Artifact],
      extraPrefix: String
  ): Initialize[VirtualFileRef] =
    Def.setting {
      val f = artifactName.value
      val converter = fileConverter.value
      val p = target.value / extraPrefix / f(
        ScalaVersion(
          (artifactName / scalaVersion).value,
          (artifactName / scalaBinaryVersion).value
        ),
        projectID.value,
        art.value
      )
      converter.toVirtualFile(p.toPath())
    }

  def artifactPathSetting(art: SettingKey[Artifact]): Initialize[VirtualFileRef] =
    Def.setting {
      val f = artifactName.value
      val p = target.value / f(
        ScalaVersion(
          (artifactName / scalaVersion).value,
          (artifactName / scalaBinaryVersion).value
        ),
        projectID.value,
        art.value
      )
      val converter = fileConverter.value
      converter.toVirtualFile(p.toPath())
    }

  lazy val artifactSetting: Initialize[Artifact] =
    Def.setting {
      val a = artifact.value
      val classifier = artifactClassifier.value
      val cOpt = configuration.?.value
      val cPart = cOpt flatMap {
        case Compile => None
        case Test    => Some(Artifact.TestsClassifier)
        case c       => Some(c.name)
      }
      val combined = cPart.toList ++ classifier.toList
      val configurations = cOpt.map(c => ConfigRef(c.name)).toVector
      if combined.isEmpty then a.withClassifier(None).withConfigurations(configurations)
      else
        val a1 = a
          .withClassifier(Some(combined.mkString("-")))
          .withConfigurations(configurations)
        // use "source" as opposed to "foo-source" to retrieve the type
        classifier match
          case Some(c) => a1.withType(Artifact.classifierType(c))
          case None    => a1
    }

  def packageTaskSettings(
      key: TaskKey[HashedVirtualFileRef],
      mappingsTask: Initialize[Task[Seq[(HashedVirtualFileRef, String)]]]
  ) =
    inTask(key)(
      Seq(
        (TaskZero / key) := packageTask.value,
        packageConfiguration := packageConfigurationTask.value,
        mappings := mappingsTask.value,
        packagedArtifact := Def.uncached(artifact.value -> key.value),
        artifact := artifactSetting.value,
        artifactPath := artifactPathSetting(artifact).value
      )
    )

  lazy val packageTask: Initialize[Task[HashedVirtualFileRef]] =
    Def.cachedTask {
      val config = packageConfiguration.value
      val s = streams.value
      val converter = fileConverter.value
      val out = Pkg(
        config,
        converter,
        s.log,
        Pkg.timeFromConfiguration(config)
      )
      s.log.debug(s"wrote $out")
      Def.declareOutput(out)
      out
    }

  lazy val packageConfigurationTask: Initialize[Task[Pkg.Configuration]] =
    Def.task {
      Pkg.Configuration(
        mappings.value.sortBy(_._2),
        artifactPath.value,
        packageOptions.value,
      )
    }

  def askForMainClass(classes: Seq[String]): Option[String] =
    sbt.SelectMainClass(
      if classes.length >= 10 then Some(SimpleReader(ITerminal.get).readLine(_))
      else
        Some(s =>
          def print(st: String) =
            scala.Console.out.print(st); scala.Console.out.flush()
          print(s)
          ITerminal.get.withRawInput {
            try
              ITerminal.get.inputStream.read match
                case -1 | -2 => None
                case b       =>
                  val res = b.toChar.toString
                  println(res)
                  Some(res)
            catch case e: InterruptedException => None
          }
        )
      ,
      classes
    )

  def pickMainClass(classes: Seq[String]): Option[String] =
    sbt.SelectMainClass(None, classes)

  private def pickMainClassOrWarn(
      classes: Seq[String],
      logger: Logger,
      logWarning: Boolean
  ): Option[String] =
    classes match
      case multiple if multiple.size > 1 && logWarning =>
        val msg =
          "multiple main classes detected: run 'show discoveredMainClasses' to see the list"
        logger.warn(msg)
      case _ =>
    pickMainClass(classes)

  /** Implements `cleanFiles` task. */
  private[sbt] def cleanFilesTask: Initialize[Task[Vector[File]]] = Def.task { Vector.empty[File] }

  def runMainTask(
      classpath: Initialize[Task[Classpath]],
      scalaRun: Initialize[Task[ScalaRun]]
  ): Initialize[InputTask[Unit]] =
    val parser =
      loadForParser(discoveredMainClasses)((s, names) => runMainParser(s, names getOrElse Nil))
    Def.inputTask {
      val (mainClass, allArgs) = parser.parsed
      val (jvmArgs, appArgs) = RunUtil.splitArgs(allArgs)
      val cp = classpath.value
      val fo = (run / forkOptions).value
      val log = streams.value.log
      given FileConverter = fileConverter.value
      val (modifiedRun, _) = RunUtil.applyJvmArgs(scalaRun.value, jvmArgs, fo, log)
      modifiedRun
        .run(mainClass, cp.files, appArgs, log)
        .get
    }

  def runTask(
      classpath: Initialize[Task[Classpath]],
      mainClassTask: Initialize[Task[Option[String]]],
      scalaRun: Initialize[Task[ScalaRun]]
  ): Initialize[InputTask[Unit]] = RunUtil.serverSideRunTask(classpath, mainClassTask, scalaRun)

  def runnerTask: Setting[Task[ScalaRun]] =
    runner := Def.uncached(runnerInit.value)

  def runnerInit: Initialize[Task[ScalaRun]] = Def.task {
    val tmp = taskTemporaryDirectory.value
    val resolvedScope = resolvedScoped.value.scope
    val si = scalaInstance.value
    val s = streams.value
    val opts = forkOptions.value
    val options = javaOptions.value
    val trap = trapExit.value
    if fork.value then
      s.log.debug(s"javaOptions: $options")
      new ForkRun(opts)
    else new Run(si, trap, tmp)
  }

  private def foreachJobTask(
      f: (BackgroundJobService, JobHandle) => Unit
  ): Initialize[InputTask[Unit]] =
    val parser: Initialize[State => Parser[Seq[JobHandle]]] = Def.setting { (s: State) =>
      val extracted = Project.extract(s)
      val service = extracted.get(bgJobService)
      // you might be tempted to use the jobList task here, but the problem
      // is that its result gets cached during execution and therefore stale
      BackgroundJobService.jobIdParser(s, service.jobs)
    }
    Def.inputTask {
      val handles = parser.parsed
      for handle <- handles do f(bgJobService.value, handle)
    }

  def psTask: Initialize[Task[Seq[JobHandle]]] =
    Def.task {
      val xs = bgList.value
      val s = streams.value
      xs foreach { x =>
        s.log.info(x.toString)
      }
      xs
    }

  def bgStopTask: Initialize[InputTask[Unit]] = foreachJobTask { (manager, handle) =>
    manager.stop(handle)
  }

  def bgWaitForTask: Initialize[InputTask[Unit]] = foreachJobTask { (manager, handle) =>
    manager.waitForTry(handle)
    ()
  }

  // scruff: ignore(no_default_param)
  def docTaskSettings(key: TaskKey[File] = doc): Seq[Setting[?]] =
    inTask(key)(
      Seq(
        scalaInstanceConfig := Compiler
          .scalaInstanceConfigTask(Some(Configurations.ScalaDocTool))
          .value,
        scalaInstance := Compiler.scalaInstanceTask(key / scalaInstanceConfig).value,
        apiMappings ++= {
          val dependencyCp = dependencyClasspath.value
          val log = streams.value.log
          if autoAPIMappings.value then APIMappings.extract(dependencyCp, log).toMap
          else Map.empty[HashedVirtualFileRef, URI]
        },
        fileInputOptions := Seq("-doc-root-content", "-diagrams-dot-path"),
        scalacOptions ++= {
          val sv = scalaVersion.value
          val config = configuration.value
          val projectName = name.value
          if ScalaArtifacts.isScala3(sv) then
            val project = if config == Compile then projectName else s"$projectName-$config"
            Seq("-project", project)
          else Seq.empty
        },
        (TaskZero / key) := Def.uncached(Compiler.docTask(key).value),
        (TaskZero / docVF) := Def.uncached {
          val conv = fileConverter.value
          val orig = (TaskZero / key).value
          (conv.toVirtualFile(orig.toPath()): HashedVirtualFileRef)
        },
      ) ++ compilersSetting
    )

  def discoverMainClasses(analysis: CompileAnalysis): Seq[String] = analysis match
    case analysis: Analysis =>
      analysis.infos.allInfos.values.map(_.getMainClasses).flatten.toSeq.sorted

  def consoleProjectTask = ConsoleProject.consoleProjectTask
  def consoleTask: Initialize[Task[Unit]] =
    Compiler.consoleTask(console, exportedProductJars, fullClasspathAsJars)
  def consoleQuickTask = consoleTask(externalDependencyClasspath, consoleQuick)
  def consoleTask(classpath: TaskKey[Classpath], task: TaskKey[?]): Initialize[Task[Unit]] =
    Compiler.consoleTask(task, Def.task(Nil), classpath)

  /**
   * Handles traditional Scalac compilation. For non-pipelined compilation,
   *  this also handles Java compilation.
   */
  private[sbt] def compileScalaBackendTask: Initialize[Task[CompileResult]] = Def.task {
    val setup: Setup = compileIncSetup.value
    val _ = compileIncremental.value
    val exportP = exportPipelining.value
    val c = fileConverter.value
    // Save analysis midway if pipelining is enabled
    val store = analysisStore(compileAnalysisFile.value.toPath(), c)
    val contents = store.unsafeGet()
    if exportP then
      // this stores the early analysis (again) in case the subproject contains a macro
      setup.earlyAnalysisStore.toScala map { earlyStore =>
        earlyStore.set(contents)
      }
    CompileResult.of(
      contents.getAnalysis(),
      contents.getMiniSetup(),
      contents.getAnalysis().readCompilations().getAllCompilations().nonEmpty
    )
  }

  /**
   * Block on earlyOutputPing promise, which will be completed by `compile` midway
   * via `compileProgress` implementation.
   */
  private[sbt] def compileEarlyTask: Initialize[Task[CompileAnalysis]] = Def.task {
    if
      streams.value.log
        .debug(s"${name.value}: compileEarly: blocking on earlyOutputPing")
      earlyOutputPing.await.value
    then
      val c = fileConverter.value
      val store = analysisStore(earlyCompileAnalysisFile.value.toPath(), c)
      store.get.toScala match
        case Some(contents) => contents.getAnalysis
        case _              => Analysis.empty
    else compile.value
  }

  def compileTask: Initialize[Task[CompileAnalysis]] = Def.task {
    val setup: Setup = compileIncSetup.value
    val c = fileConverter.value
    val store = analysisStore(compileAnalysisFile.value.toPath(), c)
    // TODO - expose bytecode manipulation phase.
    val analysisResult: CompileResult = manipulateBytecode.value
    if analysisResult.hasModified then
      val contents = AnalysisContents.create(analysisResult.analysis(), analysisResult.setup())
      store.set(contents)
    val map = managedFileStampCache.value
    val analysis = analysisResult.analysis
    import scala.jdk.CollectionConverters.*
    analysis.readStamps.getAllProductStamps.asScala.foreachEntry { case (f: VirtualFileRef, s) =>
      map.put(c.toPath(f), sbt.nio.FileStamp.fromZincStamp(s))
    }
    analysis
  }

  def compileIncrementalTaskSettings = inTask(compileIncremental)(
    Seq(
      cacheStores := (compile / cacheStores).value,
      TaskZero / compileIncremental := Def.uncached {
        val bspTaskResult = (compile / bspCompileTask).result.value
        val result = cachedCompileIncrementalTask.result.value
        val reporterResult = (compile / bspReporter).result.value
        val ciResult = (compile / compileInputs).result.value
        val afResult = compileAnalysisFile.result.value
        val c = fileConverter.value
        val dir = c.toPath(backendOutput.value).toFile
        val ping = (TaskZero / earlyOutputPing).value
        (bspTaskResult, reporterResult, ciResult, afResult) match
          case (
                Result.Value(bspTask),
                Result.Value(reporter),
                Result.Value(ci),
                Result.Value(af)
              ) =>
            result match
              case Result.Value(res) =>
                try
                  val store = analysisStore(af.toPath(), c)
                  if !af.exists then sys.error(s"${af} is missing")
                  val analysis = store.unsafeGet().getAnalysis()
                  // Zinc completes the ping during a real compile; on an action-cache hit zinc
                  // never runs, so re-derive its decision. The early jar is written even for
                  // subprojects that define macros, so its presence alone is not enough.
                  // tryComplete is atomic: zinc's own completion always wins when it ran.
                  ping.tryComplete(
                    Result.Value(
                      c.toPath(earlyOutput.value).toFile.exists && !definesMacro(analysis)
                    )
                  )
                  reporter.sendSuccessReport(analysis)
                  bspTask.notifySuccess(analysis)
                  res
                catch
                  case e: Throwable =>
                    ping.tryComplete(Result.Value(false))
                    throw e
              case Result.Inc(cause) =>
                ping.tryComplete(Result.Value(false))
                val compileFailed = cause.directCause.collect { case c: CompileFailed => c }
                reporter.sendFailureReport(ci.options.sources, compileFailed)
                bspTask.notifyFailure(compileFailed)
                throw cause
            end match
          case _ =>
            // compile never runs when its inputs fail, so complete the ping here;
            // otherwise anything blocked on earlyOutputPing.await waits forever.
            ping.tryComplete(Result.Value(false))
            throw incompleteDeps(failures(List(bspTaskResult, reporterResult, ciResult, afResult)))
        end match
      },
    )
  )

  private def definesMacro(analysis: CompileAnalysis): Boolean =
    analysis match
      case a: Analysis => a.apis.internal.values.exists(_.hasMacro)
      case _           => false

  private def projectIdFromScope(s: TaskStreams): String =
    s.key.scope.project match
      case Select(ref: ProjectRef) => ref.project
      case _                       => "root"

  private val cachedCompileIncrementalTask = Def
    .cachedTask {
      val s = streams.value
      val projectId = projectIdFromScope(s)
      val ci = (compile / compileInputs).value
      val bspTask = (compile / bspCompileTask).value
      // This is a cacheable version
      val ci2 = (compile / compileInputs2).value
      val ping = (TaskZero / earlyOutputPing).value
      val setup: Setup = (TaskZero / compileIncSetup).value
      val c = fileConverter.value
      val analysisFile = compileAnalysisFile.value.toPath()
      val store = analysisStore(analysisFile, c)
      val earlyAnalysisFile = (earlyCompileAnalysisFile.value: @nowarn("msg=transient")).toPath()
      // Present iff exportPipelining: the jar scalac's -Ypickle-write pickles end up in.
      val earlyJar = ci.options.earlyOutput.toScala.flatMap(_.getSingleOutputAsPath.toScala)
      // Restored outputs are links into the CAS; once the CAS is gone they must not be reused.
      Compiler.dropDanglingOutputs(
        analysisFile +: (earlyJar.toList ++ earlyJar.map(_ => earlyAnalysisFile)),
        s.log,
      )
      val ci1 = earlyJar.fold(ci)(Compiler.prepareEarlyOutput(ci, _, s.log))
      Compiler.dropProductsWithoutAnalysis(ci1, s.log)
      // TODO - Should readAnalysis + saveAnalysis be scoped by the compile task too?
      val analysisResult = Retry.io(compileIncrementalTaskImpl(bspTask, s, ci1, ping, projectId))
      val dir = ci.options.classesDirectory
      val vfDir = c.toVirtualFile(dir)
      val dirZip = ActionCache.dirZipPath(dir)
      // Zinc leaves the class directory alone when it invalidates nothing, so the zip the previous
      // run left behind still describes it and re-packing only reproduces a blob the store has.
      val packedDir =
        if analysisResult.hasModified() || !Files.exists(dirZip) then
          Def.declareOutputDirectory(vfDir)
        else Def.declareOutput(c.toVirtualFile(dirZip))
      val analysisOut = c.toVirtualFile(setup.cachePath())
      val contents = AnalysisContents.create(analysisResult.analysis(), analysisResult.setup())
      // Packaging precedes this write so that a run interrupted in between leaves a stale analysis,
      // which forces a recompile, rather than a current analysis paired with an outdated zip.
      store.set(contents)
      Def.declareOutput(analysisOut)
      // Downstream pipelined compiles read the early jar and the early analysis, so a cache hit
      // has to bring them back too. Otherwise the hit leaves no early jar and the next incremental
      // round builds one from its own pickles alone, and downstream then fails to resolve every
      // type this subproject did not just recompile.
      earlyJar.filter(Files.exists(_)).foreach(jar => Def.declareOutput(c.toVirtualFile(jar)))
      if earlyJar.isDefined && Files.exists(earlyAnalysisFile) then
        Def.declareOutput(c.toVirtualFile(earlyAnalysisFile))
      s.log.debug(s"wrote $vfDir")
      (analysisResult.hasModified(), vfDir: VirtualFileRef, packedDir: HashedVirtualFileRef)
    }
    .tag(Tags.Compile, Tags.CPU)

  private val incCompiler = ZincUtil.defaultIncrementalCompiler
  private[sbt] def compileJavaTask: Initialize[Task[CompileResult]] = Def.task {
    val backendResult = compileScalaBackend.value
    val result = cachedCompileJavaTask.result.value
    val reporter = (compile / bspReporter).value
    val inputs = (compileJava / compileInputs).value
    val c = fileConverter.value
    result match
      case Result.Value(hasModified) =>
        val store = analysisStore(compileAnalysisFile.value.toPath(), c)
        val contents = store.unsafeGet()
        reporter.sendSuccessReport(contents.getAnalysis())
        CompileResult.of(
          contents.getAnalysis(),
          contents.getMiniSetup(),
          hasModified || backendResult.hasModified
        )
      case Result.Inc(cause) =>
        reporter.sendFailureReport(inputs.options.sources)
        throw cause
  }

  private val cachedCompileJavaTask = Def
    .cachedTask {
      val s = streams.value
      val projectId = projectIdFromScope(s)
      val in0 = (compileJava / compileInputs).value
      val ci2 = (compileJava / compileInputs2).value
      val c = fileConverter.value
      val store = analysisStore(compileAnalysisFile.value.toPath(), c)
      val previous = store.unsafeGet()
      val in = in0.withPreviousResult(
        PreviousResult.of(previous.getAnalysis(), previous.getMiniSetup())
      )
      val log = CompileDebugLogger(projectId, s.log)
      val result = incCompiler
        .asInstanceOf[sbt.internal.inc.IncrementalCompilerImpl]
        .compileAllJava(in, log)
      store.set(AnalysisContents.create(result.analysis(), result.setup()))
      Def.declareOutput(c.toVirtualFile(in.setup.cacheFile.toPath))
      Def.declareOutputDirectory(c.toVirtualFile(in.options.classesDirectory))
      result.hasModified
    }
    .tag(Tags.Compile, Tags.CPU)

  private def compileIncrementalTaskImpl(
      task: BspCompileTask,
      s: TaskStreams,
      ci: Inputs,
      promise: PromiseWrap[Boolean],
      projectId: String
  ): CompileResult =
    lazy val x = s.text(ExportStream)
    def onArgs(cs: Compilers) =
      cs.withScalac(
        cs.scalac match
          case ac: AnalyzingCompiler => ac.onArgs(Compiler.exported(x, "scalac"))
          case x                     => x
      )
    def onProgress(s: Setup) =
      val cp = new BspCompileProgress(task, s.progress.asScala)
      s.withProgress(cp)
    val compilers: Compilers = ci.compilers
    val setup: Setup = ci.setup
    val i = ci.withCompilers(onArgs(compilers)).withSetup(onProgress(setup))
    val log = CompileDebugLogger(projectId, s.log)
    try incCompiler.compile(i, log)
    catch
      case e: Throwable =>
        if !promise.isCompleted then promise.failure(e)
        throw e
    finally x.close() // workaround for #937
  end compileIncrementalTaskImpl

  def compileIncSetupTask = Def.task {
    val cp = dependencyPicklePath.value
    val converter = fileConverter.value
    val cachedAnalysisMap: Map[VirtualFile, CompileAnalysis] = (
      for
        attributed <- cp
        analysis <- BuildDef.extractAnalysis(attributed.metadata, converter)
      yield (converter.toVirtualFile(attributed.data), analysis)
    ).toMap
    val cachedPerEntryDefinesClassLookup: VirtualFile => DefinesClass =
      Keys.classpathEntryDefinesClassVF.value
    val lookup = new PerClasspathEntryLookup:
      override def analysis(classpathEntry: VirtualFile): Optional[CompileAnalysis] =
        cachedAnalysisMap.get(classpathEntry).toJava
      override def definesClass(classpathEntry: VirtualFile): DefinesClass =
        cachedPerEntryDefinesClassLookup(classpathEntry)
    val extra = extraIncOptions.value.map(t2)
    val store = analysisStore(earlyCompileAnalysisFile.value.toPath(), converter)
    val eaOpt = if exportPipelining.value then Some(store) else None
    Setup.of(
      lookup,
      (compile / skip).value,
      compileAnalysisFile.value.toPath,
      compilerCache.value,
      incOptions.value,
      (compile / bspReporter).value,
      Some((compile / compileProgress).value).toJava,
      eaOpt.toJava,
      extra.toArray,
    )
  }

  def compileInputsSettings: Seq[Setting[?]] =
    compileInputsSettings(dependencyPicklePath)
  def compileInputsSettings(classpathTask: TaskKey[Classpath]): Seq[Setting[?]] =
    Seq(
      compileOptions := Def.uncached {
        val c = fileConverter.value
        val cp0 = classpathTask.value
        // backendOutput is a settingKey: its listing is captured at project load, so re-convert
        val cp = c.toVirtualFile(c.toPath(backendOutput.value)) +: data(cp0).map(c.toVirtualFile)
        val vs0 = sourcesVF.value
        val vs = vs0.toVector.map: x =>
          c.toVirtualFile(c.toPath(x))
        val earlyJar = earlyOutput.value
        val earlyJarOpt = Option.when(exportPipelining.value)(earlyJar)
        val scalac =
          Compiler.compileScalacOptions(scalacOptions.value, scalaVersion.value, earlyJarOpt)
        CompileOptions.of(
          cp.toArray,
          vs.toArray,
          c.toPath(backendOutput.value),
          scalac.toArray,
          javacOptions.value.toArray,
          maxErrors.value,
          f1(
            foldMappers(sourcePositionMappers.value, reportAbsolutePath.value, fileConverter.value)
          ),
          compileOrder.value,
          None.toJava: Optional[NioPath],
          Some(fileConverter.value).toJava,
          Some(reusableStamper.value).toJava,
          earlyJarOpt.map(jar => CompileOutput(c.toPath(jar))).toJava,
        )
      },
      compilerReporter := Def.uncached {
        new ManagedLoggedReporter(
          maxErrors.value,
          streams.value.log,
          foldMappers(sourcePositionMappers.value, reportAbsolutePath.value, fileConverter.value)
        )
      },
      compileInputs := Def.uncached {
        val options = compileOptions.value
        val setup = compileIncSetup.value
        val prev = previousCompile.value
        Inputs.of(
          compilers.value,
          options,
          setup,
          prev
        )
      },
      // todo: Zinc's hashing should automatically handle directories
      compileInputs2 := Def.uncached {
        val cp0 = classpathTask.value
        val inputs = compileInputs.value
        val c = fileConverter.value
        val incrementalOptions = extraIncOptions.value.toVector
        CompileInputs2(
          data(cp0).toVector,
          sourcesVF.value,
          inputs.options.scalacOptions.toVector,
          javacOptions.value.toVector,
          outputPath.value + prefix(configuration.value.name),
          c.toVirtualFile(inputs.setup.cacheFile.toPath),
          incrementalOptions,
          scalaVersion.value,
          compileOrder.value.name,
          incOptions.value.pipelining,
        )
      },
      bspCompileTask :=
        Def.uncached(
          BspCompileTask.start(
            bspTargetIdentifier.value,
            thisProjectRef.value,
            configuration.value,
            compileInputs.value
          )
        )
    )

  private[sbt] def foldMappers(
      mappers: Seq[Position => Option[Position]],
      reportAbsolutePath: Boolean,
      fc: FileConverter
  ) =
    def withAbsoluteSource(p: Position): Position =
      if reportAbsolutePath then toAbsoluteSource(fc)(p) else p

    mappers.foldRight({ (p: Position) =>
      withAbsoluteSource(p) // Fallback if sourcePositionMappers is empty
    }) { (mapper, previousPosition) => (p: Position) =>
      // To each mapper we pass the position with the absolute source (only if reportAbsolutePath = true of course)
      mapper(withAbsoluteSource(p)).getOrElse(previousPosition(p))
    }

  private[sbt] def none[A]: Option[A] = (None: Option[A])
  private[sbt] def jnone[A]: Optional[A] = none[A].toJava
  def compileAnalysisSettings: Seq[Setting[?]] = Seq(
    previousCompile := Def.uncached {
      val setup = compileIncSetup.value
      val c = fileConverter.value
      val store = analysisStore(compileAnalysisFile.value.toPath(), c)
      val prev = store.get().toScala match
        case Some(contents) =>
          val analysis = Option(contents.getAnalysis).toJava
          val setup = Option(contents.getMiniSetup).toJava
          PreviousResult.of(analysis, setup)
        case None => PreviousResult.of(jnone[CompileAnalysis], jnone[MiniSetup])
      prev
    }
  )

  private def analysisStore(path: NioPath, converter: FileConverter): AnalysisStore =
    BuildDef.cachedAnalysisStore(path, converter)

  def printWarningsTask: Initialize[Task[Unit]] =
    Def.task {
      val analysis = compile.value match
        case a: Analysis => a
      val max = maxErrors.value
      val spms = sourcePositionMappers.value
      val problems =
        analysis.infos.allInfos.values
          .flatMap(i => i.getReportedProblems ++ i.getUnreportedProblems)
      val reporter = new ManagedLoggedReporter(
        max,
        streams.value.log,
        foldMappers(spms, reportAbsolutePath.value, fileConverter.value)
      )
      problems.foreach(p => reporter.log(p))
    }

  def sbtPluginExtra(m: ModuleID, sbtV: String, scalaV: String): ModuleID =
    partialVersion(sbtV) match
      case Some((0, _)) | Some((1, _)) =>
        m.extra(
          PomExtraAttributeKeys.SbtVersionKey -> sbtV,
          PomExtraAttributeKeys.ScalaVersionKey -> scalaV
        ).withCrossVersion(Disabled())
      case Some(_) =>
        // this produces a normal suffix like _sjs1_2.13
        val prefix = s"sbt${binarySbtVersion(sbtV)}_"
        m.cross(CrossVersion.binaryWith(prefix, ""))
      case None => sys.error(s"unknown sbt version $sbtV")

  def discoverSbtPluginNames: Initialize[Task[PluginDiscovery.DiscoveredNames]] =
    (Def.task { sbtPlugin.value }).flatMapTask { case p =>
      if p then Def.task(PluginDiscovery.discoverSourceAll(compile.value))
      else Def.task(PluginDiscovery.emptyDiscoveredNames)
    }

  def copyResourcesTask =
    Def.task {
      val t = classDirectory.value
      val dirs = resourceDirectories.value.toSet
      val s = streams.value
      val syncDir = target.value / (prefix(configuration.value.name) + "sync")
      val factory = CacheStoreFactory(syncDir)
      val cacheStore = factory.make("copy-resource")
      val converter = fileConverter.value
      val flt: File => Option[File] = flat(t)
      val transform: File => Option[File] =
        (f: File) => rebase(resourceDirectories.value.sorted, t)(f).orElse(flt(f))
      val mappings: Seq[(File, File)] = resources.value.flatMap {
        case r if !dirs(r) => transform(r).map(r -> _)
        case _             => None
      }
      s.log.debug("Copy resource mappings: " + mappings.mkString("\n\t", "\n\t", ""))
      Sync.sync(cacheStore, fileConverter = converter)(mappings)
      mappings
    }

  def runMainParser: (State, Seq[String]) => Parser[(String, Seq[String])] =
    import DefaultParsers.*
    (state, mainClasses) =>
      Space ~> token(NotSpace.examples(mainClasses.toSet)) ~ spaceDelimited("<arg>")

  private def testOnlyParserWithOption
      : (State, Seq[String]) => Parser[(Seq[String], Seq[String], Seq[Tests.AdhocOption])] =
    (state, tests) =>
      import DefaultParsers.*
      val selectTests = distinctParser(tests.toSet, true)
      val frameworkOpts = (token(Space) ~> token("--") ~> spaceDelimited("<option>")) ?? Nil
      val options = (token(Space) ~> Tests.AdhocOption.parser).?
      (options ~ selectTests ~ options ~ frameworkOpts).map { case o1 ~ t ~ o2 ~ f =>
        (t, f, o1.toList ::: o2.toList)
      }

  def testOnlyParser: (State, Seq[String]) => Parser[(Seq[String], Seq[String])] =
    (state, tests) =>
      import DefaultParsers.*
      val selectTests = distinctParser(tests.toSet, true)
      val options = (token(Space) ~> token("--") ~> spaceDelimited("<option>")) ?? Nil
      selectTests ~ options

  private def distinctParser(exs: Set[String], raw: Boolean): Parser[Seq[String]] =
    import DefaultParsers.*
    import Parser.and
    val base = token(Space) ~> token(and(NotSpace, not("--", "Unexpected: ---")).examples(exs))
    val recurse = base flatMap { ex =>
      val expandedEx = IncrementalTest.expandGlob(ex)
      val (matching, notMatching) = exs.partition(GlobFilter(expandedEx).accept)
      distinctParser(notMatching, raw) map { result =>
        if raw then ex +: result else matching.toSeq ++ result
      }
    }
    recurse ?? Nil

  val CompletionsID = "completions"

  def noAggregation: Seq[Scoped] =
    Seq(run, runMain, bgRun, bgRunMain, console, consoleQuick, consoleProject)
  lazy val disableAggregation =
    Defaults.globalDefaults(noAggregation.map(k => (k / aggregate) :== false))

  // 1. runnerSettings is added unscoped via JvmPlugin.
  // 2. In addition it's added scoped to run task.
  lazy val runnerSettings: Seq[Setting[?]] =
    Seq(runnerTask, forkOptions := Def.uncached(forkOptionsTask.value))
  private lazy val newRunnerSettings: Seq[Setting[?]] =
    Seq(
      runner := Def.uncached(ClassLoaders.runner.value),
      forkOptions := Def.uncached(runForkOptionsTask.value),
      baseDirectory := (ThisBuild / baseDirectory).value,
    )

  lazy val baseTasks: Seq[Setting[?]] = projectTasks ++ packageBase

  lazy val configSettings: Seq[Setting[?]] =
    Classpaths.configSettings ++ configTasks ++ configPaths ++ packageConfig ++
      Classpaths.compilerPluginConfig ++ deprecationSettings ++
      BuildServerProtocol.configSettings

  lazy val compileSettings: Seq[Setting[?]] =
    configSettings ++
      RunUtil.configTasks(Select(Runtime), exportedProductJarsVersioned) ++
      Classpaths.addUnmanagedLibrary

  lazy val testSettings: Seq[Setting[?]] = configSettings ++ testTasks

  lazy val defaultConfigs: Seq[Setting[?]] = inConfig(Compile)(compileSettings) ++
    inConfig(Test)(testSettings) ++
    inConfig(Runtime)(Classpaths.configSettings ++ Classpaths.runtimeClasspaths)

  // These are project level settings that MUST be on every project.
  lazy val coreDefaultSettings: Seq[Setting[?]] =
    projectCore ++ disableAggregation ++ Seq(
      // Missing but core settings
      baseDirectory := thisProject.value.base,
      target := baseDirectory.value / "target",
      bgHashClasspath := !turbo.value,
      classLoaderLayeringStrategy := {
        if turbo.value then ClassLoaderLayeringStrategy.AllLibraryJars
        else ClassLoaderLayeringStrategy.ScalaLibrary
      },
      publishLocal / skip := (publish / skip).value,
      publishM2 / skip := (publish / skip).value,
      fetchSource := Def.uncached {
        val uri = thisProjectRef.value.build
        val log = streams.value.log
        RetrieveUnit(uri) match
          case None      => ()
          case Some(vcs) =>
            val strategy = repositoryUpdateStrategy.value
            val lb = Project.extract(state.value).get(Keys.loadedBuild)
            val vcsRoot = lb.units.get(uri).map(_.localBase).getOrElse(baseDirectory.value)
            if Resolvers.shouldUpdate(vcsRoot, strategy) then
              log.info(s"Updating remote project: $vcsRoot ...")
              if Resolvers.updateRepository(vcsRoot, vcs, log) then
                log.warn("Remote dependencies updated. Run `reload` to pick up changes.")
      },
    )
  // build.sbt is treated a Scala source of metabuild, so to enable deprecation flag on build.sbt we set the option here.
  lazy val deprecationSettings: Seq[Setting[?]] =
    inConfig(Compile)(
      Seq(
        scalacOptions := {
          val old = scalacOptions.value
          val existing = old.toSet
          val d = "-deprecation"
          if sbtPlugin.value && !existing(d) then d :: old.toList
          else old
        }
      )
    )

  lazy val dependencyResolutionTask: Def.Initialize[Task[DependencyResolution]] =
    Def.task {
      CoursierDependencyResolution(csrConfiguration.value)
    }

  def templateRunLocalInputTask(
      runLocal: (Seq[String], Logger) => Unit
  ): Initialize[InputTask[Unit]] =
    Def.inputTask {
      import Def.*
      val s = streams.value
      val args = spaceDelimited().parsed
      runLocal(args, s.log)
    }

  def runLocalTemplate(arguments: Seq[String], log: Logger): Unit =
    TemplateCommandUtil.defaultRunLocalTemplate(arguments.toList, log)
end Defaults

object Classpaths:
  import Defaults.*
  import Keys.*

  def analyzed[A](data: A, analysisFile: VirtualFile): Attributed[A] =
    Attributed.blank(data).put(Keys.analysis, analysisFile.id)

  def concatDistinct[A](
      a: Taskable[Seq[A]],
      b: Taskable[Seq[A]]
  ): Initialize[Task[Seq[A]]] =
    Def.task((a.toTask.value ++ b.toTask.value).distinct)

  def concat[A](a: Taskable[Seq[A]], b: Taskable[Seq[A]]): Initialize[Task[Seq[A]]] =
    Def.task(a.toTask.value ++ b.toTask.value)

  def concatSettings[T](a: Initialize[Seq[T]], b: Initialize[Seq[T]]): Initialize[Seq[T]] =
    Def.setting { a.value ++ b.value }

  def concatDistinct[A]( // forward to widened variant
      a: ScopedTaskable[Seq[A]],
      b: ScopedTaskable[Seq[A]]
  ): Initialize[Task[Seq[A]]] = concatDistinct(a: Taskable[Seq[A]], b)

  def concat[A](
      a: ScopedTaskable[Seq[A]],
      b: ScopedTaskable[Seq[A]]
  ): Initialize[Task[Seq[A]]] =
    concat(a: Taskable[Seq[A]], b) // forward to widened variant

  def concatSettings[T](a: SettingKey[Seq[T]], b: SettingKey[Seq[T]]): Initialize[Seq[T]] =
    concatSettings(a: Initialize[Seq[T]], b) // forward to widened variant

  // Included as part of JvmPlugin#projectSettings.
  lazy val configSettings: Seq[Setting[?]] = classpaths ++ Seq(
    products := makeProducts.value,
    pickleProducts := Def.uncached(makePickleProducts.value),
    productDirectories := classDirectory.value :: Nil,
    classpathConfiguration := Def.uncached(
      findClasspathConfig(
        internalConfigurationMap.value,
        configuration.value,
        classpathConfiguration.?.value,
        update.value
      )
    )
  )
  private[sbt] lazy val runtimeClasspaths: Seq[Setting[?]] = Seq(
    fullClasspath := Def.uncached(
      concatDistinct(exportedProductsVersioned, dependencyClasspath).value
    ),
    fullClasspathAsJars := Def.uncached(
      concatDistinct(exportedProductJarsVersioned, dependencyClasspathAsJars).value
    ),
  )

  private def classpaths: Seq[Setting[?]] =
    Seq(
      externalDependencyClasspath := Def.uncached(
        concat(unmanagedClasspath, managedClasspath).value
      ),
      dependencyClasspath := Def.uncached(
        concat(internalDependencyClasspath, externalDependencyClasspath).value
      ),
      fullClasspath := Def.uncached(concatDistinct(exportedProducts, dependencyClasspath).value),
      internalDependencyClasspath := Def.uncached(
        ClasspathImpl.internalDependencyClasspathTask.value
      ),
      unmanagedClasspath := Def.uncached(ClasspathImpl.unmanagedDependenciesTask.value),
      managedClasspath := Def.uncached(managedClasspathTask).value,
      filteredDependencyClasspath := Def
        .uncached(Def.taskDyn {
          dependencyMode.value match
            case DependencyMode.Transitive =>
              Def.task { dependencyClasspath.value }
            case DependencyMode.Direct =>
              Def.task {
                val internalFiltered = ClasspathImpl.filterInternalByMode(
                  DependencyMode.Direct,
                  thisProjectRef.value,
                  settingsData.value,
                  buildDependencies.value,
                  internalDependencyClasspath.value,
                )
                val externalFiltered = ClasspathImpl.filterByDirectDeps(
                  allDependencies.value,
                  externalDependencyClasspath.value,
                )
                internalFiltered ++ externalFiltered
              }
            case DependencyMode.PlusOne =>
              Def.task {
                val internalFiltered = ClasspathImpl.filterInternalByMode(
                  DependencyMode.PlusOne,
                  thisProjectRef.value,
                  settingsData.value,
                  buildDependencies.value,
                  internalDependencyClasspath.value,
                )
                val externalFiltered = ClasspathImpl.filterByPlusOne(
                  allDependencies.value,
                  projectID.value,
                  classpathConfiguration.value,
                  updateFull.value,
                  externalDependencyClasspath.value,
                )
                internalFiltered ++ externalFiltered
              }
        })
        .value,
      exportedProducts := Def.uncached(
        ClasspathImpl.trackedExportedProducts(TrackLevel.TrackAlways).value
      ),
      exportedProductsIfMissing := ClasspathImpl
        .trackedExportedProducts(TrackLevel.TrackIfMissing)
        .value,
      exportedProductsNoTracking := ClasspathImpl
        .trackedExportedProducts(TrackLevel.NoTracking)
        .value,
      exportedProductsVersioned := Def.uncached(
        ClasspathImpl.trackedExportedProductsVersioned(TrackLevel.TrackAlways).value
      ),
      exportedProductsVersionedIfMissing := ClasspathImpl
        .trackedExportedProductsVersioned(TrackLevel.TrackIfMissing)
        .value,
      exportedProductsVersionedNoTracking := ClasspathImpl
        .trackedExportedProductsVersioned(TrackLevel.NoTracking)
        .value,
      exportedProductJars := ClasspathImpl.trackedExportedJarProducts(TrackLevel.TrackAlways).value,
      exportedProductJarsIfMissing := ClasspathImpl
        .trackedExportedJarProducts(TrackLevel.TrackIfMissing)
        .value,
      exportedProductJarsNoTracking := ClasspathImpl
        .trackedExportedJarProducts(TrackLevel.NoTracking)
        .value,
      exportedProductJarsVersioned := ClasspathImpl
        .trackedExportedJarProductsVersioned(TrackLevel.TrackAlways)
        .value,
      exportedProductJarsVersionedIfMissing := ClasspathImpl
        .trackedExportedJarProductsVersioned(TrackLevel.TrackIfMissing)
        .value,
      exportedProductJarsVersionedNoTracking := ClasspathImpl
        .trackedExportedJarProductsVersioned(TrackLevel.NoTracking)
        .value,
      internalDependencyAsJars := Def.uncached(internalDependencyJarsTask.value),
      dependencyClasspathAsJars := Def.uncached(
        concat(
          internalDependencyAsJars,
          externalDependencyClasspath
        ).value
      ),
      fullClasspathAsJars := Def.uncached(
        concatDistinct(exportedProductJars, dependencyClasspathAsJars).value
      ),
      unmanagedJars := Def.uncached(
        findUnmanagedJars(
          configuration.value,
          unmanagedBase.value,
          (unmanagedJars / includeFilter).value,
          (unmanagedJars / excludeFilter).value,
          fileConverter.value,
        )
      )
    ).map(exportVirtualClasspath) ++ Seq(
      externalDependencyClasspath / outputFileStamps := Def.uncached {
        val stamper = timeWrappedStamper.value
        val converter = fileConverter.value
        externalDependencyClasspath.value.flatMap: vf =>
          val p = converter.toPath(vf.data)
          FileStamp(stamper.library(vf.data)).map(p -> _)
      },
      dependencyClasspathFiles := {
        val converter = fileConverter.value
        data(dependencyClasspath.value).map(converter.toPath)
      },
      dependencyClasspathFiles / outputFileStamps := Def.uncached {
        val stamper = timeWrappedStamper.value
        val converter = fileConverter.value
        dependencyClasspathFiles.value.flatMap: p =>
          val vf = converter.toVirtualFile(p)
          FileStamp(stamper.library(vf)).map(p -> _)
      },
      // Note: invoking this task from shell would block indefinitely because it will
      // wait for the upstream compilation to start.
      dependencyPicklePath := Def.uncached {
        Def.taskDyn {
          (incOptions.value.pipelining, dependencyMode.value) match
            case (false, _) =>
              Def.task { filteredDependencyClasspath.value }
            case (true, DependencyMode.Transitive) =>
              Def.task { internalDependencyPicklePath.value ++ externalDependencyClasspath.value }
            case (true, DependencyMode.Direct) =>
              Def.task {
                val internalFiltered = ClasspathImpl.filterInternalByMode(
                  DependencyMode.Direct,
                  thisProjectRef.value,
                  settingsData.value,
                  buildDependencies.value,
                  internalDependencyPicklePath.value,
                )
                val externalFiltered = ClasspathImpl.filterByDirectDeps(
                  allDependencies.value,
                  externalDependencyClasspath.value,
                )
                internalFiltered ++ externalFiltered
              }
            case (true, DependencyMode.PlusOne) =>
              Def.task {
                val internalFiltered = ClasspathImpl.filterInternalByMode(
                  DependencyMode.PlusOne,
                  thisProjectRef.value,
                  settingsData.value,
                  buildDependencies.value,
                  internalDependencyPicklePath.value,
                )
                val externalFiltered = ClasspathImpl.filterByPlusOne(
                  allDependencies.value,
                  projectID.value,
                  classpathConfiguration.value,
                  updateFull.value,
                  externalDependencyClasspath.value,
                )
                internalFiltered ++ externalFiltered
              }
        }.value
      },
      internalDependencyPicklePath := ClasspathImpl.internalDependencyPicklePathTask.value,
      exportedPickles := ClasspathImpl.exportedPicklesTask.value,
    )
  private def exportVirtualClasspath(
      s: Setting[Task[Classpath]]
  ): Setting[Task[Classpath]] =
    s.mapInitialize(init => Def.task { exportVirtualClasspath(streams.value, init.value) })
  private def exportVirtualClasspath(s: TaskStreams, cp: Classpath): Classpath =
    val w = s.text(ExportStream)
    try w.println(data(cp).toString)
    finally w.close() // workaround for #937
    cp

  def defaultPackageKeys = Seq(packageBin, packageSrc, packageDoc)
  lazy val defaultPackages: Seq[TaskKey[HashedVirtualFileRef]] =
    for
      task <- defaultPackageKeys
      conf <- Seq(Compile, Test)
    yield (conf / task)
  lazy val defaultArtifactTasks: Seq[TaskKey[HashedVirtualFileRef]] = makePom +: defaultPackages

  def findClasspathConfig(
      map: Configuration => Configuration,
      thisConfig: Configuration,
      delegated: Option[Configuration],
      report: UpdateReport
  ): Configuration =
    val defined = report.allConfigurations.toSet
    val search = map(thisConfig) +: (delegated.toList ++ Seq(Compile, Configurations.Default))
    def notFound =
      sys.error(
        "Configuration to use for managed classpath must be explicitly defined when default configurations are not present."
      )
    search find { c =>
      defined contains ConfigRef(c.name)
    } getOrElse notFound

  def packaged(
      pkgTasks: Seq[TaskKey[HashedVirtualFileRef]]
  ): Initialize[Task[Map[Artifact, HashedVirtualFileRef]]] =
    enabledOnly(packagedArtifact.toSettingKey, pkgTasks).apply(_.join.map(_.toMap))

  def artifactDefs(pkgTasks: Seq[TaskKey[HashedVirtualFileRef]]): Initialize[Seq[Artifact]] =
    enabledOnly(artifact, pkgTasks)

  def enabledOnly[T](
      key: SettingKey[T],
      pkgTasks: Seq[TaskKey[HashedVirtualFileRef]]
  ): Initialize[Seq[T]] =
    (forallIn(key, pkgTasks).zipWith(forallIn(publishArtifact, pkgTasks)))(_ zip _ collect {
      case (a, true) => a
    })

  def forallIn[T](
      key: Scoped.ScopingSetting[SettingKey[T]], // should be just SettingKey[T] (mea culpa)
      pkgTasks: Seq[TaskKey[?]],
  ): Initialize[Seq[T]] =
    pkgTasks.map(pkg => (pkg.scope / pkg / key)).join

  private def publishGlobalDefaults =
    Defaults.globalDefaults(
      Seq(
        publishMavenStyle :== true,
        sbtPluginPublishLegacyMavenStyle :== false,
        useIvy :== false,
        publishArtifact :== true,
        (Test / publishArtifact) :== false
      )
    )

  private lazy val publishSbtPluginMavenStyle = Def.task(sbtPlugin.value && publishMavenStyle.value)
  private lazy val packagedDefaultArtifacts = packaged(defaultArtifactTasks)
  private lazy val sbt2Plus: Def.Initialize[Boolean] = Def.setting {
    val sbtV = (pluginCrossBuild / sbtBinaryVersion).value
    !sbtV.startsWith("1.") && !sbtV.startsWith("0.")
  }
  val jvmPublishSettings: Seq[Setting[?]] = Seq(
    artifacts := artifactDefs(defaultArtifactTasks).value,
    packagedArtifacts := {
      if publishSbtPluginMavenStyle.value then Def.uncached(mavenArtifactsOfSbtPlugin.value)
      else Def.uncached(packagedDefaultArtifacts.value)
    },
    // publishLocal needs legacy artifacts (see https://github.com/sbt/sbt/issues/7285)
    publishLocal / packagedArtifacts ++= {
      if sbtPlugin.value && !sbtPluginPublishLegacyMavenStyle.value then
        packagedDefaultArtifacts.value
      else Map.empty[Artifact, HashedVirtualFileRef]
    }
  )

  /**
   * Produces the Maven-compatible artifacts of an sbt plugin.
   * It adds the sbt-cross version suffix into the artifact names, and it generates a
   * valid POM file, that is a POM file that Maven can resolve.
   */
  private def mavenArtifactsOfSbtPlugin: Def.Initialize[Task[Map[Artifact, HashedVirtualFileRef]]] =
    Def.task {
      // This is a conditional task. The top-level must be an if expression.
      if sbt2Plus.value then
        // Both POMs and JARs are Maven-compatible in sbt 2.x, so ignore the workarounds
        packagedDefaultArtifacts.value
      else
        val sbtV = (pluginCrossBuild / sbtBinaryVersion).value
        val scalaV = scalaBinaryVersion.value
        val crossVersion = (name: String) => name + s"_${scalaV}_$sbtV"
        val legacyPomArtifact = (makePom / artifact).value
        val converter = fileConverter.value
        def addSuffix(a: Artifact): Artifact = a.withName(crossVersion(a.name))
        Map(addSuffix(legacyPomArtifact) -> makeMavenPomOfSbtPlugin(converter, crossVersion)) ++
          pomConsistentArtifactsForLegacySbt(converter, crossVersion) ++
          legacyPackagedArtifacts.value
    }

  private def legacyPackagedArtifacts: Def.Initialize[Task[Map[Artifact, HashedVirtualFileRef]]] =
    Def.task {
      // This is a conditional task. The top-level must be an if expression.
      if sbtPluginPublishLegacyMavenStyle.value then packagedDefaultArtifacts.value
      else Map.empty[Artifact, HashedVirtualFileRef]
    }

  private inline def pomConsistentArtifactsForLegacySbt(
      converter: FileConverter,
      crossVersion: String => String
  ): Map[Artifact, HashedVirtualFileRef] =
    val legacyPackages = packaged(defaultPackages).value
    def copyArtifact(
        artifact: Artifact,
        fileRef: HashedVirtualFileRef
    ): (Artifact, HashedVirtualFileRef) =
      val nameWithSuffix = crossVersion(artifact.name)
      val file = converter.toPath(fileRef).toFile
      val targetFile =
        new File(file.getParentFile, file.name.replace(artifact.name, nameWithSuffix))
      IO.copyFile(file, targetFile)
      artifact.withName(nameWithSuffix) -> converter.toVirtualFile(targetFile.toPath)
    legacyPackages.map { (artifact, file) =>
      copyArtifact(artifact, file);
    }

  /**
   * Generates a POM file that Maven can resolve.
   * It appends the sbt cross version into all artifactIds of sbt plugins
   * (the main one and the dependencies).
   */
  private inline def makeMavenPomOfSbtPlugin(
      converter: FileConverter,
      crossVersion: String => String
  ): HashedVirtualFileRef =
    val config = makePomConfiguration.value
    val nameWithCross = crossVersion(artifact.value.name)
    val version = Keys.version.value
    val pomFile = config.file.get.getParentFile / s"$nameWithCross-$version.pom"
    val pub = Keys.publisher.value
    val settings = appendSbtCrossVersion(
      moduleSettings.value.asInstanceOf[ModuleDescriptorConfiguration]
    )
    val module = pub.moduleDescriptor(settings)
    pub.makePomFile(module, config.withFile(pomFile), streams.value.log)
    converter.toVirtualFile(pomFile.toPath)

  private def appendSbtCrossVersion(
      settings: ModuleDescriptorConfiguration
  ): ModuleDescriptorConfiguration =
    settings
      .withModule(appendSbtCrossVersion(settings.module))
      .withDependencies(settings.dependencies.map(appendSbtCrossVersion))

  private def appendSbtCrossVersion(module: ModuleID): ModuleID =
    val attributes = module.extraAttributes
    val suffix = for
      scalaVersion <- attributes.get(s"e:${PomExtraAttributeKeys.ScalaVersionKey}")
      sbtVersion <- attributes.get(s"e:${PomExtraAttributeKeys.SbtVersionKey}")
    yield s"_${scalaVersion}_$sbtVersion"
    suffix
      .filterNot(module.name.endsWith)
      .map(value => module.withName(module.name + value))
      .getOrElse(module)

  def ivyPublishSettings: Seq[Setting[?]] = publishGlobalDefaults ++ Seq(
    artifacts :== Nil,
    packagedArtifacts :== Map.empty,
    makePom := Def.uncached {
      val converter = fileConverter.value
      val config = makePomConfiguration.value
      val pub = Keys.publisher.value
      val module =
        pub.moduleDescriptor(moduleSettings.value.asInstanceOf[ModuleDescriptorConfiguration])
      pub.makePomFile(module, config, streams.value.log)
      converter.toVirtualFile(config.file.get.toPath())
    },
    (makePom / packagedArtifact) := Def.uncached((makePom / artifact).value -> makePom.value),
    deliver := deliverTask(makeIvyXmlConfiguration).value,
    deliverLocal := deliverTask(makeIvyXmlLocalConfiguration).value,
    makeIvyXml := deliverTask(makeIvyXmlConfiguration).value,
    resolvedDependencies := Def.task {
      val report = update.value
      val deps = allDependencies.value
      val starDeps = deps.filter(d => d.revision == "*" || d.revision.isEmpty)
      val compileModules = report.configurations
        .find(_.configuration.name == "compile")
        .toVector
        .flatMap(_.modules)
      starDeps.flatMap { d =>
        compileModules
          .find(m =>
            m.module.organization == d.organization &&
              m.module.name == d.name &&
              !m.evicted
          )
          .map(m => d.withRevision(m.module.revision))
      }.distinct
    }.value,
    publish := publishOrSkip(publishConfiguration, publish / skip).value,
    publishLocal := publishOrSkip(publishLocalConfiguration, publishLocal / skip).value,
    scriptedPublishLocal / publishLocalConfiguration :=
      Def.uncached(publishLocalConfiguration.value.withResolverName("scripted-local")),
    scriptedPublishLocal :=
      publishOrSkip(scriptedPublishLocal / publishLocalConfiguration, publishLocal / skip).value,
    publishM2 := publishOrSkip(publishM2Configuration, publishM2 / skip).value,
    credentials ++= Def.uncached {
      val alreadyContainsCentralCredentials: Boolean = credentials.value.exists {
        case d: Credentials.DirectCredentials => d.host == Sona.host
        case _                                => false
      }
      if !alreadyContainsCentralCredentials then SysProp.sonatypeCredentalsEnv.toSeq
      else Nil
    },
    sonaDeploymentName := {
      val o = organization.value
      val n = name.value
      val v = version.value
      val uuid = UUID.randomUUID().toString().take(8)
      s"$o:$n:$v:$uuid"
    },
  )

  def baseGlobalDefaults =
    Defaults.globalDefaults(
      Seq(
        conflictWarning :== ConflictWarning.default("global"),
        evictionWarningOptions := EvictionWarningOptions.default,
        compatibilityWarningOptions :== CompatibilityWarningOptions.default,
        homepage :== None,
        startYear :== None,
        licenses :== Nil,
        developers :== Nil,
        scmInfo :== None,
        offline :== SysProp.offline,
        defaultConfiguration :== Some(Configurations.Compile),
        dependencyOverrides :== Vector.empty,
        libraryDependencies :== Nil,
        libraryDependencySchemes :== Nil,
        evictionErrorLevel :== Level.Error,
        assumedEvictionErrorLevel :== Level.Info,
        assumedVersionScheme :== VersionScheme.Always,
        assumedVersionSchemeJava :== VersionScheme.Always,
        excludeDependencies :== Nil,
        ivyLoggingLevel := ( // This will suppress "Resolving..." logs on Jenkins and Travis.
          if insideCI.value then UpdateLogging.Quiet
          else UpdateLogging.Default
        ),
        ivyXML :== NodeSeq.Empty,
        ivyValidate :== false,
        moduleConfigurations :== Nil,
        publishTo :== None,
        resolvers :== Vector.empty,
        includePluginResolvers :== false,
        retrievePattern :== Resolver.defaultRetrievePattern,
        transitiveClassifiers :== Seq(SourceClassifier, DocClassifier),
        sourceArtifactTypes :== Artifact.DefaultSourceTypes.toVector,
        docArtifactTypes :== Artifact.DefaultDocTypes.toVector,
        cleanKeepFiles :== Nil,
        cleanKeepGlobs := {
          val base = appConfiguration.value.baseDirectory.getCanonicalFile
          val dirs = BuildPaths
            .globalLoggingStandard(base) :: BuildPaths.globalTaskDirectoryStandard(base) :: Nil
          dirs.flatMap(d => Glob(d) :: Glob(d, RecursiveGlob) :: Nil)
        },
        fileOutputs :== Nil,
        sbtDependency := {
          val app = appConfiguration.value
          val id = app.provider.id
          val scalaVersion = app.provider.scalaProvider.version
          val binVersion = binaryScalaVersion(scalaVersion)
          val cross = id.crossVersionedValue match
            case CrossValue.Disabled => Disabled()
            case CrossValue.Full     => CrossVersion.binary
            case CrossValue.Binary   => CrossVersion.full
          val base = ModuleID(id.groupID, id.name, sbtVersion.value)
            .withCrossVersion(cross)
            .platform(Platform.jvm)
          CrossVersion(scalaVersion, binVersion)(base).withCrossVersion(Disabled())
        },
        shellPrompt := sbt.internal.ui.UITask.NoShellPrompt,
        colorShellPrompt := { (c, s) =>
          shellPrompt.value match
            case sbt.internal.ui.UITask.NoShellPrompt => shellPromptFromState(c)(s)
            case p                                    => p(s)
        },
        dynamicDependency := { (): Unit },
        transitiveClasspathDependency := { (): Unit },
        transitiveDynamicInputs :== Nil,
      )
    )

  def ivyBaseSettings: Seq[Setting[?]] = baseGlobalDefaults ++ sbtClassifiersTasks ++ Seq(
    conflictWarning := conflictWarning.value.copy(label = Reference.display(thisProjectRef.value)),
    unmanagedBase := baseDirectory.value / "lib",
    normalizedName := Project.normalizeModuleID(name.value),
    isSnapshot := (isSnapshot or version(_.endsWith("-SNAPSHOT"))).value,
    description := (description or name).value,
    organization := (organization or normalizedName).value,
    organizationName := (organizationName or organization).value,
    organizationHomepage := (organizationHomepage or homepage).value,
    projectInfo := ModuleInfo(
      name.value,
      description.value,
      homepage.value,
      startYear.value,
      licenses.value.toVector,
      organizationName.value,
      organizationHomepage.value,
      scmInfo.value,
      developers.value.toVector
    ),
    overrideBuildResolvers := appConfiguration(Classpaths.shouldOverrideBuildResolvers).value,
    externalResolvers := Def.uncached(
      (
        externalResolvers.?.value,
        resolvers.value,
        appResolvers.value,
      ) match
        case (Some(delegated), Seq(), _) => delegated
        case (_, rs, Some(ars))          => ars ++ rs
        case (_, rs, _)                  =>
          Resolver.combineDefaultResolvers(rs.toVector, mavenCentral = true)
    ),
    appResolvers := {
      val ac = appConfiguration.value
      appRepositories(ac) map { ars =>
        val useMavenCentral = ars contains Resolver.DefaultMavenRepository
        Resolver.reorganizeAppResolvers(ars, useMavenCentral)
      }
    },
    bootResolvers := Def.uncached {
      appConfiguration.map(bootRepositories).value
    },
    fullResolvers :=
      Def.uncached((Def.task {
        val proj = projectResolver.value
        val rs = externalResolvers.value
        def pluginResolvers: Vector[Resolver] =
          buildStructure.value
            .units(thisProjectRef.value.build)
            .unit
            .plugins
            .pluginData
            .resolvers
            .getOrElse(Vector.empty)
        val pr =
          if includePluginResolvers.value then pluginResolvers
          else Vector.empty
        val scriptedLocal = SysProp.scriptedRepository.toVector
          .map(Resolver.file("scripted-local", _)(using Resolver.ivyStylePatterns))
        val localPublish = localIvyRepository.value.toVector
          .map(Resolver.file("local-publish", _)(using Resolver.ivyStylePatterns))
        bootResolvers.value match
          case Some(repos) if overrideBuildResolvers.value => proj +: (scriptedLocal ++ repos)
          case _                                           =>
            val base =
              if sbtPlugin.value then Compiler.missingResolvers(sbtResolvers.value, rs) ++ rs ++ pr
              else rs ++ pr
            (proj +: (scriptedLocal ++ localPublish ++ base)).distinct
      }).value),
    csrSameVersions ++= {
      partialVersion(scalaVersion.value) match
        // See https://github.com/sbt/sbt/issues/8689
        // Scala 2.x should align all Scala 2 artifacts (scala-library, scala-compiler, scala-reflect, etc.)
        case Some((major, _)) if major == 2 =>
          ScalaArtifacts.Artifacts
            .map(a => InclExclRule(scalaOrganization.value, a))
            .toSet :: Nil
        // Scala 3.0-3.7 uses the Scala 2.13 standard library, so align all Scala 2 artifacts
        case Some((3, minor)) if minor < 8 =>
          ScalaArtifacts.Artifacts
            .map(a => InclExclRule(scalaOrganization.value, a))
            .toSet :: Nil
        // Scala 3.8+ has its own scala-library, only align library artifacts
        // See https://github.com/sbt/sbt/issues/8224
        case Some((3, _)) =>
          ScalaArtifacts.Scala3_8Artifacts
            .map(a => InclExclRule(scalaOrganization.value, a))
            .toSet :: Nil
        case _ => Nil
    },
    moduleName := normalizedName.value,
    outputPath := {
      val p = platform.value
      val m = moduleName.value
      val c = crossPaths.value
      val sv = scalaVersion.value
      val sv1 =
        if c then s"scala-$sv"
        else "u"
      s"$p/$sv1/$m"
    },
    ivyPaths := IvyPaths(
      baseDirectory.value.toString,
      bootIvyHome(appConfiguration.value).map(_.toString)
    ),
    localIvyRepository := {
      if ivyPaths.value.ivyHome == bootIvyHome(appConfiguration.value).map(_.toString) then
        SysProp.localIvyRepository
      else None
    },
    csrCacheDirectory := {
      val old = csrCacheDirectory.value
      val ac = appConfiguration.value
      val ip = ivyPaths.value
      // if ivyPaths is customized, create coursier-cache directory in it
      val defaultIvyCache = bootIvyHome(ac).map(_.toString)
      if old != LMCoursier.defaultCacheLocation then old
      else if ip.ivyHome == defaultIvyCache then old
      else
        ip.ivyHome match
          case Some(home) => new File(home) / "coursier-cache"
          case _          => old
    },
    dependencyCacheDirectory := {
      val st = state.value
      BuildPaths.getDependencyDirectory(st, BuildPaths.getGlobalBase(st))
    },
    otherResolvers := Def.uncached(Resolver.publishMavenLocal +: publishTo.value.toVector),
    projectResolver := Def.uncached(projectResolverTask.value),
    projectDependencies := Def.uncached(projectDependenciesTask.value),
    // TODO - Is this the appropriate split?  Ivy defines this simply as
    //        just project + library, while the JVM plugin will define it as
    //        having the additional sbtPlugin + autoScala magikz.
    allDependencies := Def.uncached {
      projectDependencies.value ++ libraryDependencies.value
    },
    allExcludeDependencies := excludeDependencies.value,
    scalaModuleInfo := (scalaModuleInfo or (
      Def.setting {
        // Resolve dynamic Scala version for scalaModuleInfo
        val resolvedScalaVersion = LibraryManagement
          .resolveDynamicScalaVersion((update / scalaVersion).value, sbtVersion.value)
        Option(
          ScalaModuleInfo(
            resolvedScalaVersion,
            (update / scalaBinaryVersion).value,
            Vector.empty,
            filterImplicit = false,
            checkExplicit = true,
            overrideScalaVersion = true
          ).withScalaOrganization(scalaOrganization.value)
            .withScalaArtifacts(scalaArtifacts.value.toVector)
            .withPlatform(platform.?.value)
        )
      }
    )).value,
    makePom / artifactPath := artifactPathSetting((makePom / artifact)).value,
    makePom / publishArtifact := publishMavenStyle.value && publishArtifact.value,
    makePom / artifact := Artifact.pom(moduleName.value),
    projectID := defaultProjectID.value,
    projectID := pluginProjectID.value,
    updateConfiguration := {
      // Tell the UpdateConfiguration which artifact types are special (for sources and javadocs)
      val specialArtifactTypes = sourceArtifactTypes.value.toSet union docArtifactTypes.value.toSet
      // By default, to retrieve all types *but* these (it's assumed that everything else is binary/resource)
      UpdateConfiguration()
        .withRetrieveManaged(retrieveConfiguration.value)
        .withLogging(ivyLoggingLevel.value)
        .withArtifactFilter(ArtifactTypeFilter.forbid(specialArtifactTypes))
        .withOffline(offline.value)
    },
    retrieveConfiguration := {
      if retrieveManaged.value then
        Some(
          RetrieveConfiguration()
            .withRetrieveDirectory(managedDirectory.value)
            .withOutputPattern(retrievePattern.value)
            .withSync(retrieveManagedSync.value)
            .withConfigurationsToRetrieve(configurationsToRetrieve.value map { _.toVector })
        )
      else None
    },
    dependencyResolution := Def.uncached(dependencyResolutionTask.value),
    ivyConfiguration := Def.uncached((): Any),
    ivyConfigurations := {
      val confs = thisProject.value.configurations
      (confs ++ confs.map(internalConfigurationMap.value) ++ (if autoCompilerPlugins.value then
                                                                CompilerPlugin :: Nil
                                                              else Nil)).distinct
    },
    ivyConfigurations ++= Configurations.auxiliary,
    ivyConfigurations ++= {
      if managedScalaInstance.value && scalaHome.value.isEmpty then
        Configurations.ScalaTool :: Configurations.ScalaDocTool :: Configurations.ScalaReplTool :: Configurations.ZincTool :: Nil
      else Nil
    },
    // Coursier needs these
    ivyConfigurations := {
      val confs = ivyConfigurations.value
      val names = confs.map(_.name).toSet
      val extraSources =
        if names("sources") then None
        else
          Some(
            Configuration.of(
              id = "Sources",
              name = "sources",
              description = "",
              isPublic = true,
              extendsConfigs = Vector.empty,
              transitive = false
            )
          )

      val extraDocs =
        if names("docs") then None
        else
          Some(
            Configuration.of(
              id = "Docs",
              name = "docs",
              description = "",
              isPublic = true,
              extendsConfigs = Vector.empty,
              transitive = false
            )
          )

      confs ++ extraSources.toSeq ++ extraDocs.toSeq
    },
    moduleSettings := Def.uncached(moduleSettings0.value),
    makePomConfiguration := {
      val converter = fileConverter.value
      val out = converter.toPath((makePom / artifactPath).value)
      MakePomConfiguration()
        .withFile(out.toFile())
        .withModuleInfo(projectInfo.value)
        .withExtra(pomExtra.value)
        .withProcess(pomPostProcess.value)
        .withFilterRepositories(pomIncludeRepository.value)
        .withAllRepositories(pomAllRepositories.value)
        .withConfigurations(Configurations.defaultMavenConfigurations)
    },
    makeIvyXmlConfiguration := Def.uncached {
      makeIvyXmlConfig(
        publishMavenStyle.value,
        sbt.Classpaths.deliverPattern(target.value),
        if isSnapshot.value then "integration" else "release",
        ivyConfigurations.value.map(c => ConfigRef(c.name)).toVector,
        (publish / checksums).value.toVector,
        ivyLoggingLevel.value,
        isSnapshot.value
      )
    },
    publishConfiguration := Def.uncached {
      val s = streams.value
      val vs = versionScheme.value
      if vs.isEmpty then
        s.log.warn(
          s"""versionScheme setting is empty; set `ThisBuild / versionScheme := Some("early-semver")`, `Some("semver-spec")` or `Some("pvp")`
             |so tooling can use it for eviction errors etc - https://www.scala-sbt.org/1.x/docs/Publishing.html""".stripMargin
        )
      else ()
      val converter = fileConverter.value
      val artifacts = (publish / packagedArtifacts).value.toVector.map { (a, vf) =>
        a -> converter.toPath(vf).toFile
      }
      publishConfig(
        publishMavenStyle.value,
        deliverPattern(target.value),
        if isSnapshot.value then "integration" else "release",
        ivyConfigurations.value.map(c => ConfigRef(c.name)).toVector,
        artifacts,
        (publish / checksums).value.toVector,
        getPublishTo(publishTo.value).name,
        ivyLoggingLevel.value,
        isSnapshot.value
      )
    },
    makeIvyXmlLocalConfiguration := Def.uncached {
      makeIvyXmlConfig(
        false, // publishMavenStyle.value,
        sbt.Classpaths.deliverPattern(target.value),
        if isSnapshot.value then "integration" else "release",
        ivyConfigurations.value.map(c => ConfigRef(c.name)).toVector,
        (publish / checksums).value.toVector,
        ivyLoggingLevel.value,
        isSnapshot.value,
        optResolverName = Some("local")
      )
    },
    publishLocalConfiguration := Def.uncached {
      val converter = fileConverter.value
      val artifacts = (publishLocal / packagedArtifacts).value.toVector.map { (a, vf) =>
        a -> converter.toPath(vf).toFile
      }
      publishConfig(
        false, // publishMavenStyle.value,
        deliverPattern(target.value),
        if isSnapshot.value then "integration" else "release",
        ivyConfigurations.value.map(c => ConfigRef(c.name)).toVector,
        artifacts,
        (publishLocal / checksums).value.toVector,
        logging = ivyLoggingLevel.value,
        overwrite = isSnapshot.value
      )
    },
    publishM2Configuration := Def.uncached {
      val converter = fileConverter.value
      val artifacts = (publishM2 / packagedArtifacts).value.toVector.map { (a, vf) =>
        a -> converter.toPath(vf).toFile
      }
      publishConfig(
        true,
        deliverPattern(target.value),
        if isSnapshot.value then "integration" else "release",
        ivyConfigurations.value.map(c => ConfigRef(c.name)).toVector,
        artifacts,
        checksums = (publishM2 / checksums).value.toVector,
        resolverName = Resolver.publishMavenLocal.name,
        logging = ivyLoggingLevel.value,
        overwrite = isSnapshot.value
      )
    },
    ivySbt := Def.uncached((): Any),
    ivyModule := Def.uncached((): Any),
    publisher := Def.uncached {
      val ivyHome = ivyPaths.value.ivyHome.map(new File(_)).getOrElse(LMSysProp.defaultIvyHome)
      val localRepo = localIvyRepository.value.getOrElse(ivyHome / "local")
      val localResolver = Resolver.file("local", localRepo)(using Resolver.ivyStylePatterns)
      val scriptedResolver =
        Resolver.file("scripted-local", scriptedRepository.value)(using Resolver.ivyStylePatterns)
      // publishLocal/publishM2/publish target these by name (see publishConfig's resolverName
      // default and publishM2Configuration below).
      val knownResolvers = localResolver +: scriptedResolver +: otherResolvers.value
      Publisher(
        GenericPublisher(
          dependencyResolution.value,
          fullResolvers.value.toVector,
          csrProject.value.withPublications(csrPublications.value),
          allCredentials.value,
          knownResolvers,
          CrossVersion(projectID.value, scalaModuleInfo.value),
          Some(UserAgent.default(appConfiguration.value.provider.id.version))
        )
      )
    },
    allCredentials := Def.uncached(LMCoursier.allCredentialsTask.value),
    transitiveUpdate := Def.uncached(transitiveUpdateTask.value),
    updateCacheName := {
      val binVersion = scalaBinaryVersion.value
      val suffix = if crossPaths.value then s"_$binVersion" else ""
      s"update_cache$suffix"
    },
    dependencyPositions := Def.uncached(dependencyPositionsTask.value),
    update / unresolvedWarningConfiguration := Def.uncached(
      UnresolvedWarningConfiguration(
        dependencyPositions.value
      )
    ),
    maybeUpdateRemoteProjects := Def.uncached(Def.taskDyn {
      val buildDeps = buildDependencies.value
      val thisRef = thisProjectRef.value
      val lb = loadedBuild.value
      val vcsRootRefs = Resolvers.transitiveVcsRootRefs(thisRef, buildDeps, lb)
      if vcsRootRefs.isEmpty then Def.task(())
      else Def.sequential(vcsRootRefs.map(_ / fetchSource).toSeq)
    }.value),
    updateFull := Def.uncached(updateTask.value),
    update := Def.uncached {
      val _ = maybeUpdateRemoteProjects.value
      val report = updateWithoutDetails("update").value
      ConflictWarning(conflictWarning.value, report, streams.value.log)
      report
    },
    update / evictionWarningOptions := evictionWarningOptions.value,
    evicted / evictionWarningOptions := EvictionWarningOptions.full,
    evicted := Def.uncached {
      import ShowLines.*
      val report = updateTask.value
      val log = streams.value.log
      val module = dependencyResolution.value.moduleDescriptor(
        moduleSettings.value.asInstanceOf[ModuleDescriptorConfiguration]
      )
      val ew =
        EvictionWarning(module, (evicted / evictionWarningOptions).value, report)
      ew.lines foreach { log.warn(_) }
      ew.infoAllTheThings foreach { log.info(_) }
      ew
    },
    dependencyLockFile := baseDirectory.value / DependencyLockFile.lockFileName,
    dependencyLock := Def.uncached(dependencyLockTask.value),
    dependencyLockCheck := Def.uncached(dependencyLockCheckTask.value),
  ) ++
    inTask(updateClassifiers)(
      Seq(
        classifiersModule := Def.uncached {
          val key = (m: ModuleID) => (m.organization, m.name, m.revision)
          val projectDeps = projectDependencies.value.iterator.map(key).toSet
          val externalModules = update.value.allModules.filterNot(m => projectDeps contains key(m))
          GetClassifiersModule(
            projectID.value,
            None,
            externalModules,
            ivyConfigurations.value.toVector,
            transitiveClassifiers.value.toVector
          )
        },
        dependencyResolution := Def.uncached(dependencyResolutionTask.value),
        csrConfiguration := Def.uncached(LMCoursier.updateClassifierConfigurationTask.value),
        TaskZero / updateClassifiers := Def.uncached(LibraryManagement.updateClassifiersTask.value),
      )
    ) ++ Seq(
      csrProject := Def.uncached(CoursierInputsTasks.coursierProjectTask.value),
      csrConfiguration := Def.uncached(LMCoursier.coursierConfigurationTask.value),
      csrResolvers := Def.uncached(
        CoursierRepositoriesTasks.coursierResolversTask(fullResolvers).value
      ),
      csrRecursiveResolvers := Def.uncached(
        CoursierRepositoriesTasks.coursierRecursiveResolversTask.value
      ),
      csrSbtResolvers := Def.uncached(CoursierRepositoriesTasks.coursierSbtResolversTask.value),
      csrInterProjectDependencies := Def.uncached(
        CoursierInputsTasks.coursierInterProjectDependenciesTask.value
      ),
      csrExtraProjects := Def.uncached(CoursierInputsTasks.coursierExtraProjectsTask.value),
      csrFallbackDependencies := Def.uncached(
        CoursierInputsTasks.coursierFallbackDependenciesTask.value
      ),
    ) ++
    LMCoursier.publicationsSetting(Seq(Compile, Test).map(c => c -> CConfiguration(c.name)))

  def jvmBaseSettings: Seq[Setting[?]] = Seq(
    libraryDependencies ++= autoLibraryDependency(
      autoScalaLibrary.value && scalaHome.value.isEmpty && managedScalaInstance.value,
      sbtPlugin.value,
      scalaOrganization.value,
      // Resolve dynamic Scala version (e.g., "3-latest.candidate" -> "3.8.1-RC1")
      LibraryManagement.resolveDynamicScalaVersion(scalaVersion.value, sbtVersion.value)
    ),
    // Override the default to handle mixing in the sbtPlugin + scala dependencies.
    allDependencies := Def.uncached {
      val base = projectDependencies.value ++ libraryDependencies.value
      val isPlugin = sbtPlugin.value
      val sbtdeps =
        (pluginCrossBuild / sbtDependency).value.withConfigurations(Some(Provided.name))
      val pluginAdjust =
        if isPlugin then sbtdeps +: base
        else base
      val scalaOrg = scalaOrganization.value
      // Resolve dynamic Scala version (e.g., "3-latest.candidate" -> "3.8.1-RC1")
      val version =
        LibraryManagement.resolveDynamicScalaVersion(scalaVersion.value, sbtVersion.value)
      val extResolvers = externalResolvers.value
      val allToolDeps =
        if scalaHome.value.isDefined || scalaModuleInfo.value.isEmpty || !managedScalaInstance.value
        then Nil
        else
          ScalaArtifacts.toolDependencies(scalaOrg, version) ++
            ScalaArtifacts.compilerBridgeDependencies(scalaOrg, version) ++
            ScalaArtifacts.docToolDependencies(scalaOrg, version) ++
            ScalaArtifacts.replToolDependencies(scalaOrg, version)
      allToolDeps.map(_.platform(Platform.jvm)) ++ pluginAdjust
    },
    // in case of meta build, exclude all sbt modules from the dependency graph, so we can use the sbt resolved by the launcher
    allExcludeDependencies := {
      val sbtdeps = sbtDependency.value
      val isMeta = isMetaBuild.value
      val force = reresolveSbtArtifacts.value
      val excludes = excludeDependencies.value
      val o = sbtdeps.organization
      val sbtModulesExcludes = Vector[ExclusionRule](
        o % "sbt",
        o %% "scripted-plugin",
        o %% "librarymanagement-core",
        o %% "librarymanagement-ivy",
        o %% "util-logging",
        o %% "util-position",
        o %% "io",
        "com.eed3si9n" %% "sjson-new-core",
        "com.eed3si9n" %% "gigahorse-core",
        "com.typesafe" %% "ssl-config-core",
        "org.reactivestreams" % "reactive-streams",
        "org.slf4j" % "slf4j-api",
        "com.typesafe" % "config",
      )
      if isMeta && !force then excludes.toVector ++ sbtModulesExcludes
      else excludes
    },
    dependencyOverrides ++= {
      val isPlugin = sbtPlugin.value
      val app = appConfiguration.value
      val id = app.provider.id
      val sv = (pluginCrossBuild / sbtVersion).value
      val base = ModuleID(id.groupID, "scripted-plugin", sv).withCrossVersion(CrossVersion.binary)
      if isPlugin then Seq(base)
      else Seq()
    }
  )

  def warnResolversConflict(resolverList: Seq[Resolver], log: Logger): Unit =
    val resolverSet = resolverList.toSet
    for (name, r) <- resolverSet groupBy (_.name) if r.size > 1 do
      log.warn(
        "Multiple resolvers having different access mechanism configured with same name '" + name + "'. To avoid conflict, Remove duplicate project resolvers (`resolvers`) or rename publishing resolver (`publishTo`)."
      )

  private[sbt] def errorInsecureProtocol(resolverList: Seq[Resolver], log: Logger): Unit =
    val bad = !resolverList.forall(!_.validateProtocol(log))
    if bad then sys.error("insecure protocol is unsupported")
  // this warns about .from("http:/...") in ModuleID
  private[sbt] def errorInsecureProtocolInModules(mods: Seq[ModuleID], log: Logger): Unit =
    val artifacts = mods.flatMap(_.explicitArtifacts.toSeq)
    val bad = !artifacts.forall(!_.validateProtocol(log))
    if bad then sys.error("insecure protocol is unsupported")

  private[sbt] def defaultProjectID: Initialize[ModuleID] = Def.setting {
    val p0 = ModuleID(organization.value, moduleName.value, version.value)
      .cross((projectID / crossVersion).value)
      .artifacts(artifacts.value*)
      .withPlatformOpt(platform.?.value)
    val p1 = apiURL.value match
      case Some(u) => p0.extra(SbtPomExtraProperties.POM_API_KEY -> u.toURL().toExternalForm)
      case _       => p0
    val p2 = versionScheme.value match
      case Some(x) =>
        VersionSchemes.validateScheme(x)
        p1.extra(SbtPomExtraProperties.VERSION_SCHEME_KEY -> x)
      case _ => p1
    val p3 = releaseNotesURL.value match
      case Some(u) =>
        p2.extra(SbtPomExtraProperties.POM_RELEASE_NOTES_KEY -> u.toURL().toExternalForm)
      case _ => p2
    p3
  }
  def pluginProjectID: Initialize[ModuleID] =
    Def.setting {
      if sbtPlugin.value then
        sbtPluginExtra(
          projectID.value,
          (pluginCrossBuild / sbtBinaryVersion).value,
          (pluginCrossBuild / scalaBinaryVersion).value
        )
      else projectID.value
    }
  def moduleSettings0: Initialize[Task[ModuleSettings]] = Def.task {
    val deps = allDependencies.value.toVector
    errorInsecureProtocolInModules(deps, streams.value.log)
    ModuleDescriptorConfiguration(projectID.value, projectInfo.value)
      .withValidate(ivyValidate.value)
      .withScalaModuleInfo(scalaModuleInfo.value)
      .withDependencies(deps)
      .withOverrides(dependencyOverrides.value.toVector)
      .withExcludes(allExcludeDependencies.value.toVector)
      .withIvyXML(ivyXML.value)
      .withConfigurations(ivyConfigurations.value.toVector)
      .withDefaultConfiguration(defaultConfiguration.value)
      .withConflictManager(conflictManager.value)
  }

  private def sbtClassifiersGlobalDefaults =
    Defaults.globalDefaults(
      Seq(
        (updateSbtClassifiers / transitiveClassifiers) ~= (_.filter(_ != DocClassifier))
      )
    )
  def sbtClassifiersTasks =
    sbtClassifiersGlobalDefaults ++
      inTask(updateSbtClassifiers)(
        Seq(
          externalResolvers := Def.uncached {
            val boot = bootResolvers.value
            val explicit = buildStructure.value
              .units(thisProjectRef.value.build)
              .unit
              .plugins
              .pluginData
              .resolvers
            explicit orElse boot getOrElse externalResolvers.value
          },
          classifiersModule := Def.uncached(classifiersModuleTask.value),
          // Redefine scalaVersion and scalaBinaryVersion specifically for the dependency graph used for updateSbtClassifiers task.
          // to fix https://github.com/sbt/sbt/issues/2686
          // For sbt plugins, use the Scala version corresponding to the sbt binary version being targeted.
          // to fix https://github.com/sbt/sbt/issues/8026
          scalaVersion := {
            val isPlugin = sbtPlugin.value
            if isPlugin then (pluginCrossBuild / scalaVersion).value
            else appConfiguration.value.provider.scalaProvider.version
          },
          scalaBinaryVersion := binaryScalaVersion(scalaVersion.value),
          scalaEarlyVersion := CrossVersion.earlyScalaVersion(scalaVersion.value),
          scalaOrganization := ScalaArtifacts.Organization,
          scalaModuleInfo := {
            Some(
              ScalaModuleInfo(
                scalaVersion.value,
                scalaBinaryVersion.value,
                Vector(),
                checkExplicit = false,
                filterImplicit = false,
                overrideScalaVersion = true
              ).withScalaOrganization(scalaOrganization.value)
            )
          },
          dependencyResolution := Def.uncached(dependencyResolutionTask.value),
          csrConfiguration := Def.uncached(LMCoursier.updateSbtClassifierConfigurationTask.value),
          (TaskZero / updateSbtClassifiers) := Def.uncached(
            (Def
              .task {
                val lm = dependencyResolution.value
                val s = streams.value
                val mod = classifiersModule.value
                val updateConfig0 = updateConfiguration.value
                val updateConfig = updateConfig0
                  .withMetadataDirectory(dependencyCacheDirectory.value)
                  .withArtifactFilter(
                    updateConfig0.artifactFilter.map(af => af.withInverted(!af.inverted))
                  )
                  .withMissingOk(true)
                val app = appConfiguration.value
                val srcTypes = sourceArtifactTypes.value
                val docTypes = docArtifactTypes.value
                val log = s.log
                val out = ivyPaths.value.ivyHome
                  .map(new File(_))
                  .getOrElse(LMSysProp.defaultIvyHome)
                val uwConfig = (update / unresolvedWarningConfiguration).value
                withExcludes(out, mod.classifiers, lock(app)) { excludes =>
                  // val noExplicitCheck = ivy.map(_.withCheckExplicit(false))
                  LibraryManagement.transitiveScratch(
                    lm,
                    "sbt",
                    GetClassifiersConfiguration(
                      mod,
                      excludes.toVector,
                      updateConfig,
                      srcTypes.toVector,
                      docTypes.toVector
                    ),
                    uwConfig,
                    log
                  ) match
                    case Left(_)   => ???
                    case Right(ur) => ur
                }
              }
              .tag(Tags.Update, Tags.Network))
              .value
          )
        )
      ) ++
      inTask(scalaCompilerBridgeScope)(
        Seq(
          dependencyResolution := Def.uncached(dependencyResolutionTask.value),
          csrConfiguration := Def.uncached(LMCoursier.scalaCompilerBridgeConfigurationTask.value),
          csrResolvers :=
            Def.uncached(
              CoursierRepositoriesTasks.coursierResolversTask(scalaCompilerBridgeResolvers).value
            ),
          externalResolvers := Def.uncached(scalaCompilerBridgeResolvers.value),
        )
      ) ++ Seq(
        bootIvyConfiguration := Def.uncached((updateSbtClassifiers / ivyConfiguration).value),
        bootDependencyResolution := Def.uncached(
          (updateSbtClassifiers / dependencyResolution).value
        ),
        scalaCompilerBridgeResolvers := Def.uncached {
          val boot = bootResolvers.value
          val explicit = buildStructure.value
            .units(thisProjectRef.value.build)
            .unit
            .plugins
            .pluginData
            .resolvers
          val ext = externalResolvers.value.toVector
          // https://github.com/sbt/sbt/issues/4408
          val xs = (explicit, boot) match
            case (Some(ex), Some(b)) => (ex.toVector ++ b.toVector).distinct
            case (Some(ex), None)    => ex
            case (None, Some(b))     => b.toVector
            case _                   => Vector()
          (xs ++ ext).distinct
        },
        scalaCompilerBridgeDependencyResolution := Def.uncached(
          (scalaCompilerBridgeScope / dependencyResolution).value
        ),
      )

  val moduleIdJsonKeyFormat: sjsonnew.JsonKeyFormat[ModuleID] =
    new sjsonnew.JsonKeyFormat[ModuleID]:
      import sjsonnew.support.scalajson.unsafe.*
      val moduleIdFormat: JsonFormat[ModuleID] = implicitly[JsonFormat[ModuleID]]
      def write(key: ModuleID): String =
        CompactPrinter(Converter.toJsonUnsafe(key)(using moduleIdFormat))
      def read(key: String): ModuleID =
        Converter.fromJsonUnsafe[ModuleID](Parser.parseUnsafe(key))(using moduleIdFormat)

  def classifiersModuleTask: Initialize[Task[GetClassifiersModule]] =
    Def.task {
      val classifiers = transitiveClassifiers.value
      val ref = thisProjectRef.value
      val unit = loadedBuild.value.units(ref.build).unit
      val converter = unit.converter
      val pluginData = unit.plugins.pluginData
      val pluginInternalCp = pluginData.internalDependencyClasspath.toVector
      val pluginClasspath = pluginData.dependencyClasspath.toVector
      val cp = pluginClasspath.diff(pluginInternalCp)
      // Exclude directories: an approximation to whether they've been published
      // Note: it might be a redundant legacy from sbt 0.13/1.x times where the classpath contained directories
      // but it's left just in case
      val pluginJars = cp.filter: x =>
        !Files.isDirectory(converter.toPath(x.data))
      val pluginIDs: Vector[ModuleID] = pluginJars.flatMap(_.get(moduleIDStr).map: str =>
        moduleIdJsonKeyFormat.read(str))

      val dependencies = sbtDependency.value +: pluginIDs
      GetClassifiersModule(
        projectID.value,
        // TODO: Should it be sbt's scalaModuleInfo?
        scalaModuleInfo.value,
        dependencies,
        // sbt is now on Maven Central, so this has changed from sbt 0.13.
        Vector(Configurations.Default) ++ Configurations.default,
        classifiers.toVector
      )
    }

  def deliverTask(config: TaskKey[PublishConfiguration]): Initialize[Task[File]] =
    Def.task {
      sys.error(
        "deliver/makeIvyXml requires an Ivy-based publishing plugin, which is not part of this sbt distribution."
      )
    }

  @deprecated("Use variant without delivery key", "1.1.1")
  def publishTask(
      config: TaskKey[PublishConfiguration],
      deliverKey: TaskKey[?],
  ): Initialize[Task[Unit]] =
    publishTask(config)

  private def logSkipPublish(log: Logger, ref: ProjectRef): Unit =
    log.debug(s"Skipping publish* for ${ref.project}")

  @deprecated("use publishOrSkip instead", "1.9.1")
  def publishTask(config: TaskKey[PublishConfiguration]): Initialize[Task[Unit]] =
    val skipKey =
      if config.key == publishLocalConfiguration.key then publishLocal / skip
      else publish / skip
    publishOrSkip(config, skipKey)

  def publishOrSkip(
      config: TaskKey[PublishConfiguration],
      skip: TaskKey[Boolean]
  ): Initialize[Task[Unit]] =
    Def
      .taskIf {
        if skip.value then
          val log = streams.value.log
          val ref = thisProjectRef.value
          logSkipPublish(log, ref)
        else
          val conf = config.value
          val log = streams.value.log
          val intf = publisher.value
          val module =
            intf.moduleDescriptor(moduleSettings.value.asInstanceOf[ModuleDescriptorConfiguration])
          intf.publish(module, conf, log)
      }
      .tag(Tags.Publish, Tags.Network)

  def withExcludes(out: File, classifiers: Seq[String], lock: xsbti.GlobalLock)(
      f: Map[ModuleID, Vector[ConfigRef]] => UpdateReport
  ): UpdateReport = LibraryManagement.withExcludes(out, classifiers, lock)(f)

  /**
   * Substitute unmanaged jars for managed jars when the major.minor parts of
   * the version are the same for:
   *   1. The Scala version and the `scalaHome` (unmanaged) version are equal.
   *   2. The Scala version and the `declared` (managed) version are equal.
   *
   * Equality is weak, that is, no version qualifier is checked.
   */
  private def unmanagedJarsTask(scalaVersion: String, unmanagedVersion: String, jars: Seq[File]) =
    (subVersion0: String) =>
      val scalaV = partialVersion(scalaVersion)
      val managedV = partialVersion(subVersion0)
      val unmanagedV = partialVersion(unmanagedVersion)
      (managedV, unmanagedV, scalaV) match
        case (Some(mv), Some(uv), _) if mv == uv => jars
        case (Some(mv), _, Some(sv)) if mv == sv => jars
        case _                                   => Nil

  lazy val updateTask: Initialize[Task[UpdateReport]] =
    updateTask0("updateFull", true, true).tag(Tags.Update, Tags.Network)
  def updateWithoutDetails(label: String): Initialize[Task[UpdateReport]] =
    updateTask0(label, false, false).tag(Tags.Update, Tags.Network)

  lazy val dependencyLockTask: Initialize[Task[File]] = Def.task {
    val log = streams.value.log
    val lockFile = dependencyLockFile.value
    val report = update.value
    val projectId = thisProject.value.id
    val sv = sbtVersion.value
    val scalaV = scalaVersion.?.value
    val deps = libraryDependencies.value
    val resolverNames = fullResolvers.value.map(_.name)
    val buildClock = DependencyLockFile.computeBuildClock(deps, resolverNames)

    val cacheDir = csrCacheDirectory.value
    val lock = DependencyLockManager.createFromUpdateReport(
      projectId,
      report,
      sv,
      scalaV,
      buildClock,
      log,
      Some(cacheDir)
    )

    DependencyLockManager.write(lockFile, lock, log)
    lockFile
  }

  lazy val dependencyLockCheckTask: Initialize[Task[Unit]] = Def.task {
    val log = streams.value.log
    val lockFile = dependencyLockFile.value
    if lockFile.exists() then
      val deps = libraryDependencies.value
      val resolverNames = fullResolvers.value.map(_.name)
      val currentBuildClock = DependencyLockFile.computeBuildClock(deps, resolverNames)
      DependencyLockManager.validate(lockFile, currentBuildClock, log) match
        case Some(_) => ()
        case None    =>
          throw new MessageOnlyException(
            s"Dependency lock file is stale: ${lockFile.getAbsolutePath}. Run 'dependencyLock' to update it."
          )
  }

  /**
   * cacheLabel - label to identify an update cache
   * includeCallers - include the caller information
   * includeDetails - include module reports for the evicted modules
   */
  private def updateTask0(
      cacheLabel: String,
      includeCallers: Boolean,
      includeDetails: Boolean
  ): Initialize[Task[UpdateReport]] =
    TupleWrap[
      (
          DependencyResolution,
          TaskStreams,
          UpdateConfiguration,
          Option[Level.Value],
          String,
          State,
          String,
          xsbti.AppConfiguration,
          Option[ScalaInstance],
          File,
          File,
          Seq[ScopedKey[?]],
          ScopedKey[?],
          Option[FiniteDuration],
          Boolean,
          ProjectRef,
          ModuleSettings,
          String,
          Boolean,
          Seq[UpdateReport],
          UnresolvedWarningConfiguration,
          Level.Value,
          EvictionWarningOptions,
          Seq[ModuleID],
          Level.Value,
          String,
          String,
          Boolean,
          CompatibilityWarningOptions,
      )
    ](
      dependencyResolution,
      streams,
      updateConfiguration.toTaskable,
      (update / logLevel).?.toTaskable,
      updateCacheName.toTaskable,
      state,
      scalaVersion.toTaskable,
      appConfiguration.toTaskable,
      Defaults.unmanagedScalaInstanceOnly.toTaskable,
      dependencyCacheDirectory.toTaskable,
      target.toTaskable,
      executionRoots.toTaskable,
      resolvedScoped.toTaskable,
      forceUpdatePeriod.toTaskable,
      sbtPlugin.toTaskable,
      thisProjectRef.toTaskable,
      moduleSettings.toTaskable,
      scalaOrganization.toTaskable,
      (update / skip).toTaskable,
      transitiveUpdate.toTaskable,
      (update / unresolvedWarningConfiguration).toTaskable,
      evictionErrorLevel.toTaskable,
      (update / evictionWarningOptions).toTaskable,
      libraryDependencySchemes.toTaskable,
      assumedEvictionErrorLevel.toTaskable,
      assumedVersionScheme.toTaskable,
      assumedVersionSchemeJava.toTaskable,
      publishMavenStyle.toTaskable,
      compatibilityWarningOptions.toTaskable,
    ).mapN {
      (
          lm,
          s,
          conf,
          maybeUpdateLevel,
          ucn,
          state0,
          sv,
          ac,
          usiOnly,
          dcd,
          ct,
          er,
          rs,
          fup,
          isPlugin,
          thisRef,
          ms,
          so,
          sk,
          tu,
          uwConfig,
          eel,
          ewo,
          lds,
          aeel,
          avs,
          avsj,
          mavenStyle,
          cwo,
      ) =>
        val cacheDirectory = ct / cacheLabel / ucn
        val cacheStoreFactory: CacheStoreFactory =
          val factory =
            state0.get(Keys.cacheStoreFactoryFactory).getOrElse(InMemoryCacheStore.factory(0))
          factory(cacheDirectory.toPath)

        val isRoot = er.contains(rs)
        val shouldForce = isRoot || {
          fup match
            case None         => false
            case Some(period) =>
              val fullUpdateOutput = cacheDirectory / "output"
              val now = System.currentTimeMillis
              val diff = now - IO.getModifiedTimeOrZero(fullUpdateOutput)
              val elapsedDuration = new FiniteDuration(diff, TimeUnit.MILLISECONDS)
              fullUpdateOutput.exists() && elapsedDuration > period
        }

        val providedScalaJars: String => Seq[File] =
          val scalaProvider = ac.provider.scalaProvider
          usiOnly match
            case Some(instance) =>
              unmanagedJarsTask(sv, instance.version, instance.allJars.toIndexedSeq)
            case None =>
              (subVersion: String) =>
                if scalaProvider.version == subVersion then scalaProvider.jars.toIndexedSeq else Nil
        val updateConf =
          // Log captures log messages at all levels, except ivy logs.
          // Use full level when debug is enabled so that ivy logs are shown.
          import UpdateLogging.{ Default, DownloadOnly, Full }
          val conf1 = maybeUpdateLevel.orElse(state0.get(logLevel.key)) match
            case Some(Level.Debug) if conf.logging == Default => conf.withLogging(logging = Full)
            case Some(_) if conf.logging == Default => conf.withLogging(logging = DownloadOnly)
            case _                                  => conf

          // logical clock is folded into UpdateConfiguration
          conf1
            .withLogicalClock(LogicalClock(state0.hashCode))
            .withMetadataDirectory(dcd)

        val extracted = Project.extract(state0)
        val label =
          if isPlugin then Reference.display(thisRef)
          else Def.displayRelativeReference(extracted.currentRef, thisRef)

        LibraryManagement.cachedUpdate(
          lm = lm,
          module = lm.moduleDescriptor(ms.asInstanceOf[ModuleDescriptorConfiguration]),
          cacheStoreFactory = cacheStoreFactory,
          label = label,
          updateConf,
          substituteScalaFiles(so, _)(providedScalaJars),
          skip = sk,
          force = shouldForce,
          transitiveUpdates = tu,
          uwConfig = uwConfig,
          evictionLevel = eel,
          evictionWarningOptions = ewo,
          versionSchemeOverrides = lds,
          assumedEvictionErrorLevel = aeel,
          assumedVersionScheme = avs,
          assumedVersionSchemeJava = avsj,
          mavenStyle = mavenStyle,
          compatWarning = cwo,
          includeCallers = includeCallers,
          includeDetails = includeDetails,
          log = s.log
        )
    }

  private[sbt] def dependencyPositionsTask: Initialize[Task[Map[ModuleID, SourcePosition]]] =
    Def.task {
      val projRef = thisProjectRef.value
      val st = state.value
      val s = streams.value
      val cacheStoreFactory = s.cacheStoreFactory.sub(updateCacheName.value)
      import sbt.librarymanagement.LibraryManagementCodec.*
      def modulePositions: Map[ModuleID, SourcePosition] =
        try
          val extracted = Project.extract(st)
          val sk = (projRef / Zero / Zero / libraryDependencies).scopedKey
          val empty = extracted.structure.data.set(sk, Nil)
          val settings = extracted.structure.settings filter { (s: Setting[?]) =>
            (s.key.key == libraryDependencies.key) &&
            (s.key.scope.project == Select(projRef))
          }
          settings
            .asInstanceOf[Seq[Setting[Seq[ModuleID]]]]
            .flatMap(s => s.init.evaluate(empty).map(_ -> s.pos))
            .toMap
        catch case NonFatal(_) => Map()

      val outCacheStore = cacheStoreFactory.make("output_dsp")
      val f = Tracked.inputChanged(cacheStoreFactory.make("input_dsp")) {
        (inChanged: Boolean, in: Seq[ModuleID]) =>
          given NoPositionFormat: JsonFormat[NoPosition.type] = asSingleton(NoPosition)
          given LinePositionFormat: IsoLList.Aux[LinePosition, String :*: Int :*: LNil] =
            LList.iso(
              { (l: LinePosition) =>
                ("path", l.path) :*: ("startLine", l.startLine) :*: LNil
              },
              { (in: String :*: Int :*: LNil) =>
                LinePosition(in.head, in.tail.head)
              }
            )
          given LineRangeFormat: IsoLList.Aux[LineRange, Int :*: Int :*: LNil] = LList.iso(
            { (l: LineRange) =>
              ("start", l.start) :*: ("end", l.end) :*: LNil
            },
            { (in: Int :*: Int :*: LNil) =>
              LineRange(in.head, in.tail.head)
            }
          )
          given RangePositionFormat: IsoLList.Aux[RangePosition, String :*: LineRange :*: LNil] =
            LList.iso(
              { (r: RangePosition) =>
                ("path", r.path) :*: ("range", r.range) :*: LNil
              },
              { (in: String :*: LineRange :*: LNil) =>
                RangePosition(in.head, in.tail.head)
              }
            )
          given SourcePositionFormat: JsonFormat[SourcePosition] =
            unionFormat3[SourcePosition, NoPosition.type, LinePosition, RangePosition]

          given midJsonKeyFmt: sjsonnew.JsonKeyFormat[ModuleID] = moduleIdJsonKeyFormat
          val outCache =
            Tracked.lastOutput[Seq[ModuleID], Map[ModuleID, SourcePosition]](outCacheStore) {
              case (_, Some(out)) if !inChanged => out
              case _                            => modulePositions
            }
          outCache(in)
      }
      f(libraryDependencies.value)
    }

  def defaultRepositoryFilter: MavenRepository => Boolean = repo => !repo.root.startsWith("file:")

  def getPublishTo(repo: Option[Resolver]): Resolver =
    repo getOrElse sys.error("Repository for publishing is not specified.")

  def publishConfig(
      publishMavenStyle: Boolean,
      deliverIvyPattern: String,
      status: String,
      configurations: Vector[ConfigRef],
      artifacts: Vector[(Artifact, File)],
      checksums: Vector[String],
      resolverName: String = "local", // scruff: ignore(no_default_param)
      logging: UpdateLogging = UpdateLogging.DownloadOnly, // scruff: ignore(no_default_param)
      overwrite: Boolean = false // scruff: ignore(no_default_param)
  ) =
    PublishConfiguration(
      publishMavenStyle,
      deliverIvyPattern,
      status,
      configurations,
      resolverName,
      artifacts,
      checksums,
      logging,
      overwrite
    )

  def makeIvyXmlConfig(
      publishMavenStyle: Boolean,
      deliverIvyPattern: String,
      status: String,
      configurations: Vector[ConfigRef],
      checksums: Vector[String],
      // scruff: ignore(no_default_param)
      logging: sbt.librarymanagement.UpdateLogging = UpdateLogging.DownloadOnly,
      overwrite: Boolean = false, // scruff: ignore(no_default_param)
      optResolverName: Option[String] = None // scruff: ignore(no_default_param)
  ) =
    PublishConfiguration(
      publishMavenStyle,
      Some(deliverIvyPattern),
      Some(status),
      Some(configurations),
      optResolverName,
      Vector.empty,
      checksums,
      Some(logging),
      overwrite
    )

  def deliverPattern(outputPath: File): String =
    (outputPath / "[artifact]-[revision](-[classifier]).[ext]").absolutePath

  private[sbt] def isScala213(sv: String) = sv.startsWith("2.13.")

  def projectDependenciesTask: Initialize[Task[Seq[ModuleID]]] =
    Def.task {
      val sv = scalaVersion.value
      val sbv = scalaBinaryVersion.value
      val ref = thisProjectRef.value
      val data = settingsData.value
      val deps = buildDependencies.value
      val allow = allowMismatchScala.value
      deps
        .classpath(ref)
        .flatMap: dep =>
          for
            depProjId <- (dep.project / projectID).get(data)
            depSBV <- (dep.project / scalaBinaryVersion).get(data)
            depCross <- (dep.project / crossVersion).get(data)
            depAuto <- (dep.project / autoScalaLibrary).get(data)
          yield
            if !allow && sbv != depSBV then
              val depCp = (dep.project / crossPaths).get(data).getOrElse(true)
              if depCp then
                val depSv = (dep.project / scalaVersion).get(data).getOrElse("")
                if !ClasspathImpl.isAllowedScalaMismatch(sv, depSv) then
                  sys.error(
                    s"Scala version mismatch: ${ref.project} (Scala $sv) depends on ${dep.project.project} (Scala $depSv). " +
                      s"To allow this, set `ThisProject / allowMismatchScala := true`"
                  )
            depCross match
              case b: CrossVersion.Binary
                  if depAuto && VirtualAxis.isScala2Scala3Sandwich(sbv, depSBV) =>
                depProjId
                  .withCrossVersion(CrossVersion.constant(b.prefix + depSBV))
                  .withConfigurations(dep.configuration)
                  .withExplicitArtifacts(Vector.empty)
              case b: CrossVersion.Binary if sbv != depSBV =>
                depProjId
                  .withCrossVersion(CrossVersion.constant(b.prefix + depSBV + b.suffix))
                  .withConfigurations(dep.configuration)
                  .withExplicitArtifacts(Vector.empty)
              case f: CrossVersion.Full if sbv != depSBV =>
                val cross = (dep.project / scalaVersion)
                  .get(data)
                  .map(sv => CrossVersion.constant(f.prefix + sv + f.suffix))
                  .getOrElse(depProjId.crossVersion)
                depProjId
                  .withCrossVersion(cross)
                  .withConfigurations(dep.configuration)
                  .withExplicitArtifacts(Vector.empty)
              // For3Use2_13/For2_13Use3 publish under compat suffix (e.g. bar_2.13 on Scala 3),
              // not raw depSBV; sandwich case uses constant(depSBV) so would request wrong artifact.
              case c: sbt.librarymanagement.For3Use2_13 if sbv != depSBV =>
                val compat =
                  if depSBV == "3" || depSBV.startsWith("3.0.0") then "2.13"
                  else depSBV
                depProjId
                  .withCrossVersion(CrossVersion.constant(c.prefix + compat + c.suffix))
                  .withConfigurations(dep.configuration)
                  .withExplicitArtifacts(Vector.empty)
              case c: sbt.librarymanagement.For2_13Use3 if sbv != depSBV =>
                val compat = if depSBV == "2.13" then "3" else depSBV
                depProjId
                  .withCrossVersion(CrossVersion.constant(c.prefix + compat + c.suffix))
                  .withConfigurations(dep.configuration)
                  .withExplicitArtifacts(Vector.empty)
              case _ =>
                depProjId.withConfigurations(dep.configuration).withExplicitArtifacts(Vector.empty)
            end match
    }

  def projectResolverTask: Initialize[Task[Resolver]] =
    Def.task {
      // Stub resolver — Coursier handles inter-project deps via csrInterProjectDependencies.
      // Overridden by IvyDependencyPlugin with a real ProjectResolver.
      new RawRepository(NoOpResolver, NoOpResolver.name)
    }

  private object NoOpResolver:
    val name = "inter-project"
    override def toString: String = name

  def makeProducts: Initialize[Task[Seq[File]]] = Def.task {
    val c = fileConverter.value
    val resourceDirs = resourceDirectories.value
    compile.value
    val backendDir = c.toPath(backendOutput.value)
    resources.value
    backendDir.toFile() :: resourceDirs.toList.filter(_.exists())
  }

  private[sbt] def makePickleProducts: Initialize[Task[Seq[VirtualFile]]] = Def.task {
    // This is a conditional task.
    if earlyOutputPing.await.value then
      // TODO: copyResources.value
      earlyOutput.value :: Nil
    else
      val c = fileConverter.value
      products.value map { (x: File) =>
        c.toVirtualFile(x.toPath)
      }
  }

  def constructBuildDependencies: Initialize[BuildDependencies] =
    loadedBuild(lb => BuildUtil.dependencies(lb.units))

  def internalDependencyJarsTask: Initialize[Task[Classpath]] =
    ClasspathImpl.internalDependencyJarsTask

  def interSort(
      projectRef: ProjectRef,
      conf: Configuration,
      data: Def.Settings,
      deps: BuildDependencies
  ): Seq[(ProjectRef, String)] = ClasspathImpl.interSort(projectRef, conf, data, deps)

  def interSortConfigurations(
      projectRef: ProjectRef,
      conf: Configuration,
      data: Def.Settings,
      deps: BuildDependencies
  ): Seq[(ProjectRef, ConfigRef)] =
    interSort(projectRef, conf, data, deps).map { (projectRef, configName) =>
      (projectRef, ConfigRef(configName))
    }

  def mapped(
      confString: Option[String],
      masterConfs: Seq[String],
      depConfs: Seq[String],
      default: String,
      defaultMapping: String
  ): String => Seq[String] =
    ClasspathImpl.mapped(confString, masterConfs, depConfs, default, defaultMapping)

  def parseMapping(
      confString: String,
      masterConfs: Seq[String],
      depConfs: Seq[String],
      default: String => Seq[String]
  ): String => Seq[String] =
    ClasspathImpl.parseMapping(confString, masterConfs, depConfs, default)

  def parseSingleMapping(
      masterConfs: Seq[String],
      depConfs: Seq[String],
      default: String => Seq[String]
  )(confString: String): String => Seq[String] =
    ClasspathImpl.parseSingleMapping(masterConfs, depConfs, default)(confString)

  def union[A, B](maps: Seq[A => Seq[B]]): A => Seq[B] =
    ClasspathImpl.union[A, B](maps)

  def parseList(s: String, allConfs: Seq[String]): Seq[String] =
    ClasspathImpl.parseList(s, allConfs)

  def replaceWildcard(allConfs: Seq[String])(conf: String): Seq[String] =
    ClasspathImpl.replaceWildcard(allConfs)(conf)

  def missingConfiguration(in: String, conf: String) =
    sys.error("Configuration '" + conf + "' not defined in '" + in + "'")
  def allConfigs(conf: Configuration): Seq[Configuration] = ClasspathImpl.allConfigs(conf)

  def getConfigurations(p: ResolvedReference, data: Def.Settings): Seq[Configuration] =
    ClasspathImpl.getConfigurations(p, data)
  def confOpt(configurations: Seq[Configuration], conf: String): Option[Configuration] =
    ClasspathImpl.confOpt(configurations, conf)

  def unmanagedLibs(dep: ResolvedReference, conf: String, data: Def.Settings): Task[Classpath] =
    ClasspathImpl.unmanagedLibs(dep, conf, data)

  def getClasspath(
      key: TaskKey[Classpath],
      dep: ResolvedReference,
      conf: String,
      data: Def.Settings
  ): Task[Classpath] =
    ClasspathImpl.getClasspath(key, dep, conf, data)

  def defaultConfigurationTask(p: ResolvedReference, data: Def.Settings): Configuration =
    (p / defaultConfiguration).get(data).flatten.getOrElse(Configurations.Default)

  val sbtIvySnapshots: URLRepository = Resolver.sbtIvyRepo("snapshots")
  val typesafeReleases: URLRepository =
    Resolver.typesafeIvyRepo("releases").withName("typesafe-alt-ivy-releases")
  val sbtPluginReleases: URLRepository = Resolver.sbtPluginRepo("releases")
  val sbtMavenSnapshots: MavenRepository =
    MavenRepository("sbt-maven-snapshot", Resolver.SbtRepositoryRoot + "/" + "maven-snapshots/")

  @deprecated("no longer true for sbt 2.x", "2.0.0")
  def modifyForPlugin(plugin: Boolean, dep: ModuleID): ModuleID =
    if plugin then dep.withConfigurations(Some(Provided.name)) else dep

  def autoLibraryDependency(
      auto: Boolean,
      plugin: Boolean,
      org: String,
      version: String
  ): Seq[ModuleID] =
    if auto then
      if ScalaArtifacts.isScala3(version) then ScalaArtifacts.libraryDependency(org, version) :: Nil
      else (modifyForPlugin(plugin, ScalaArtifacts.libraryDependency(org, version)): @nowarn) :: Nil
    else Nil

  def addUnmanagedLibrary: Seq[Setting[?]] =
    Seq((Compile / unmanagedJars) ++= unmanagedScalaLibrary.value)

  def unmanagedScalaLibrary: Initialize[Task[Seq[HashedVirtualFileRef]]] =
    (Def.task { autoScalaLibrary.value && scalaHome.value.isDefined }).flatMapTask { case cond =>
      if cond then
        Def.task {
          val converter = fileConverter.value
          scalaInstance.value.libraryJars.toSeq
            .map(_.toPath)
            .map(converter.toVirtualFile)
        }
      else Def.task { Seq.empty[HashedVirtualFileRef] }
    }

  import DependencyFilter.*
  def managedJars(
      config: Configuration,
      jarTypes: Set[String],
      up: UpdateReport,
      converter: FileConverter
  ): Classpath =
    up.filter(configurationFilter(config.name) && artifactFilter(`type` = jarTypes))
      .toSeq
      .map { case (_, module, art, file) =>
        val vf = converter.toVirtualFile(file.toPath())
        Attributed(vf)(
          Map(
            Keys.artifactStr -> RemoteCache.artifactToStr(art),
            Keys.moduleIDStr -> moduleIdJsonKeyFormat.write(module),
            Keys.configurationStr -> config.name,
          )
        )
      }
      .distinct

  private lazy val managedClasspathTask: Initialize[Task[Classpath]] = Def.task {
    val converter = fileConverter.value
    val isMeta = isMetaBuild.value
    val force = reresolveSbtArtifacts.value
    val app = appConfiguration.value
    def isJansiOrJLine(f: File) = f.getName.contains("jline") || f.getName.contains("jansi")
    val scalaInstanceJars = app.provider.scalaProvider.jars.filterNot(isJansiOrJLine)
    // Sorted for the same reason as the metabuild classpath in `Load`.
    val sbtCp = (scalaInstanceJars ++ app.provider.mainClasspath)
      .map(_.toPath)
      .map(p => converter.toVirtualFile(p): HashedVirtualFileRef)
      .sortBy(_.id)
      .map(Attributed.blank)
    val cpConfig = classpathConfiguration.value
    val up = update.value
    val mjars = managedJars(cpConfig, classpathTypes.value, up, converter)
    if isMeta && !force then (mjars ++ sbtCp).distinct
    else mjars
  }

  def findUnmanagedJars(
      config: Configuration,
      base: File,
      filter: FileFilter,
      excl: FileFilter,
      converter: FileConverter,
  ): Classpath =
    given FileConverter = converter
    (base * (filter -- excl) +++ (base / config.name).descendantsExcept(filter, excl)).classpath

  private def autoPlugins(
      report: UpdateReport,
      internalPluginClasspath: Seq[NioPath],
      isDotty: Boolean
  )(using conv: FileConverter): Seq[String] =
    import sbt.internal.inc.classpath.ClasspathUtil.compilerPlugins
    val pluginClasspath =
      report
        .matching(configurationFilter(CompilerPlugin.name))
        .map(_.toPath) ++ internalPluginClasspath
    val plugins = compilerPlugins(pluginClasspath, isDotty)
    plugins.toVector.map: p =>
      "-Xplugin:" + conv.toVirtualFile(p).toString()

  private lazy val internalCompilerPluginClasspath: Initialize[Task[Classpath]] =
    (Def
      .task { (thisProjectRef.value, settingsData.value, buildDependencies.value, streams.value) })
      .flatMapTask { (ref, data, deps, s) =>
        ClasspathImpl.internalDependenciesImplTask(
          ref,
          CompilerPlugin,
          CompilerPlugin,
          data,
          deps,
          TrackLevel.TrackAlways,
          s.log
        )
      }

  lazy val compilerPluginConfig = Seq(
    scalacOptions := {
      given FileConverter = fileConverter.value
      val options = scalacOptions.value
      val newPlugins = autoPlugins(
        update.value,
        internalCompilerPluginClasspath.value.files,
        ScalaInstance.isDotty(scalaVersion.value)
      )
      val existing = options.toSet
      if autoCompilerPlugins.value then options ++ newPlugins.filterNot(existing) else options
    }
  )

  def substituteScalaFiles(scalaOrg: String, report: UpdateReport)(
      scalaJars: String => Seq[File]
  ): UpdateReport =
    report.substitute { (configuration, module, arts) =>
      if module.organization == scalaOrg then
        val jarName = module.name + ".jar"
        val replaceWith = scalaJars(module.revision).toVector
          .withFilter(_.getName == jarName)
          .map(f => (Artifact(f.getName.stripSuffix(".jar")), f))
        if replaceWith.isEmpty then arts else replaceWith
      else arts
    }

  // try/catch for supporting earlier launchers
  def bootIvyHome(app: xsbti.AppConfiguration): Option[File] =
    try Option(app.provider.scalaProvider.launcher.ivyHome)
    catch case _: NoSuchMethodError => None

  def bootChecksums(app: xsbti.AppConfiguration): Vector[String] =
    try app.provider.scalaProvider.launcher.checksums.toVector
    catch case _: NoSuchMethodError => Vector("sha1", "md5")

  def isOverrideRepositories(app: xsbti.AppConfiguration): Boolean =
    try app.provider.scalaProvider.launcher.isOverrideRepositories
    catch case _: NoSuchMethodError => false

  def shouldOverrideBuildResolvers(app: xsbti.AppConfiguration): Boolean =
    isOverrideRepositories(app) || SysProp.getOrFalse("sbt.override.build.repos")

  /** Loads the `appRepositories` configured for this launcher, if supported. */
  def appRepositories(app: xsbti.AppConfiguration): Option[Vector[Resolver]] =
    try Some(app.provider.scalaProvider.launcher.appRepositories.toVector map bootRepository)
    catch case _: NoSuchMethodError => None

  def bootRepositories(app: xsbti.AppConfiguration): Option[Vector[Resolver]] =
    try Some(app.provider.scalaProvider.launcher.ivyRepositories.toVector map bootRepository)
    catch case _: NoSuchMethodError => None

  // This is a place holder in case someone doesn't want to use Coursier
  private[sbt] def dummyCoursierDirectory(app: xsbti.AppConfiguration): File =
    val base = app.baseDirectory.getCanonicalFile
    base / "target" / "coursier-temp"

  private def mavenCompatible(ivyRepo: xsbti.IvyRepository): Boolean =
    try ivyRepo.mavenCompatible
    catch case _: NoSuchMethodError => false

  private def skipConsistencyCheck(ivyRepo: xsbti.IvyRepository): Boolean =
    try ivyRepo.skipConsistencyCheck
    catch case _: NoSuchMethodError => false

  private def descriptorOptional(ivyRepo: xsbti.IvyRepository): Boolean =
    try ivyRepo.descriptorOptional
    catch case _: NoSuchMethodError => false

  // for forward-compatibility with launcher.jar prior to 1.3.11
  private def mavenRepoAllowInsecureProtocol(mavenRepo: xsbti.MavenRepository): Boolean =
    try mavenRepo.allowInsecureProtocol
    catch case _: NoSuchMethodError => false

  // for forward-compatibility with launcher.jar prior to 1.3.11
  private def allowInsecureProtocol(ivyRepo: xsbti.IvyRepository): Boolean =
    try ivyRepo.allowInsecureProtocol
    catch case _: NoSuchMethodError => false

  @nowarn
  private def bootRepository(repo: xsbti.Repository): Resolver =
    import xsbti.Predefined
    repo match
      case m: xsbti.MavenRepository =>
        MavenRepository(m.id, m.url.toString)
          .withAllowInsecureProtocol(mavenRepoAllowInsecureProtocol(m))
      case i: xsbti.IvyRepository =>
        val patterns = Patterns(
          Vector(i.ivyPattern),
          Vector(i.artifactPattern),
          mavenCompatible(i),
          descriptorOptional(i),
          skipConsistencyCheck(i)
        )
        i.url.getProtocol match
          case "file" =>
            // This hackery is to deal suitably with UNC paths on Windows. Once we can assume Java7, Paths should save us from this.
            val file = IO.toFile(i.url)
            Resolver.file(i.id, file)(using patterns)
          case _ =>
            Resolver
              .url(i.id, i.url)(using patterns)
              .withAllowInsecureProtocol(allowInsecureProtocol(i))
      case p: xsbti.PredefinedRepository =>
        p.id match
          case Predefined.Local                => Resolver.defaultLocal
          case Predefined.MavenLocal           => Resolver.mavenLocal
          case Predefined.MavenCentral         => Resolver.DefaultMavenRepository
          case Predefined.ScalaToolsReleases   => Resolver.ScalaToolsReleases
          case Predefined.ScalaToolsSnapshots  => Resolver.ScalaToolsSnapshots
          case Predefined.SonatypeOSSReleases  => Resolver.sonatypeRepo("releases")
          case Predefined.SonatypeOSSSnapshots => Resolver.sonatypeRepo("snapshots")
          case unknown                         =>
            sys.error(
              "Unknown predefined resolver '" + unknown + "'.  This resolver may only be supported in newer sbt versions."
            )
    end match
  end bootRepository

  def shellPromptFromState: State => String = shellPromptFromState(ITerminal.console.isColorEnabled)
  def shellPromptFromState(isColorEnabled: Boolean): State => String = (s: State) =>
    val extracted = Project.extract(s)
    (extracted.currentRef / name).get(extracted.structure.data) match
      case Some(name) =>
        Def.withColor(
          "sbt",
          Option(scala.Console.CYAN + scala.Console.BOLD),
          isColorEnabled
        ) + s":$name" + Def.withColor(
          s"> ",
          Option(scala.Console.CYAN + scala.Console.BOLD),
          isColorEnabled
        )
      case _ => "> "
end Classpaths

private[sbt] object BuildExtra extends BuildExtra

trait BuildExtra extends BuildCommon with DefExtra:
  import Defaults.*

  /**
   * Creates a new Project.  This is a macro that expects to be assigned directly to a val.
   * The name of the val is used as the project ID and the name of the base directory of the project.
   */
  inline def project: Project = ${ std.KeyMacro.projectImpl }

  /**
   * Creates the root project with base directory ".".
   * This is a macro that expects to be assigned directly to a val (e.g. `val root = rootProject`).
   * The name of the val is used as the project ID; the base is always the build root.
   */
  inline def rootProject: Project = ${ std.KeyMacro.rootProjectImpl }
  inline def projectMatrix: ProjectMatrix = ${ ProjectMatrix.projectMatrixImpl }

  /**
   * Defines an alias given by `name` that expands to `value`.
   * This alias is defined globally after projects are loaded.
   * The alias is undefined when projects are unloaded.
   * Names are restricted to be either alphanumeric or completely symbolic.
   * As an exception, '-' and '_' are allowed within an alphanumeric name.
   */
  def addCommandAlias(name: String, value: String): Seq[Setting[State => State]] =
    val add = (s: State) => BasicCommands.addAlias(s, name, value)
    val remove = (s: State) => BasicCommands.removeAlias(s, name)
    def compose(setting: SettingKey[State => State], f: State => State) =
      (GlobalScope / setting) ~= (_ compose f)
    Seq(compose(onLoad, add), compose(onUnload, remove))

  /**
   * Adds dependency tree plugin.
   */
  @deprecated("dependencyTree is built into sbt 2.x; this is now a no-op", "2.0.0")
  def addDependencyTreePlugin: Setting[Seq[ModuleID]] =
    libraryDependencies ++= Nil

  /**
   * Adds Maven resolver plugin.
   */
  def addMavenResolverPlugin: Setting[Seq[ModuleID]] =
    libraryDependencies += sbtPluginExtra(
      ModuleID("org.scala-sbt", "sbt-maven-resolver", sbtVersion.value),
      sbtBinaryVersion.value,
      scalaBinaryVersion.value
    )

  /**
   * Adds remote cache plugin.
   */
  def addRemoteCachePlugin: Setting[Seq[ModuleID]] =
    libraryDependencies += sbtPluginExtra(
      ModuleID("org.scala-sbt", "sbt-remote-cache", sbtVersion.value),
      sbtBinaryVersion.value,
      scalaBinaryVersion.value
    )

  /**
   * Adds `dependency` as an sbt plugin for the specific sbt version `sbtVersion` and Scala version `scalaVersion`.
   * Typically, use the default values for these versions instead of specifying them explicitly.
   */
  def addSbtPlugin(
      dependency: ModuleID,
      sbtVersion: String,
      scalaVersion: String
  ): Setting[Seq[ModuleID]] =
    libraryDependencies += sbtPluginExtra(dependency, sbtVersion, scalaVersion)

  /**
   * Adds `dependency` as an sbt plugin for the specific sbt version `sbtVersion`.
   * Typically, use the default value for this version instead of specifying it explicitly.
   */
  def addSbtPlugin(dependency: ModuleID, sbtVersion: String): Setting[Seq[ModuleID]] =
    libraryDependencies += {
      val scalaV = (update / scalaBinaryVersion).value
      sbtPluginExtra(dependency, sbtVersion, scalaV)
    }

  /**
   * Adds `dependency` as an sbt plugin for the sbt and Scala versions configured by
   * `sbtBinaryVersion` and `scalaBinaryVersion` scoped to `update`.
   */
  def addSbtPlugin(dependency: ModuleID): Setting[Seq[ModuleID]] =
    libraryDependencies += {
      val sbtV = (pluginCrossBuild / sbtBinaryVersion).value
      val scalaV = (update / scalaBinaryVersion).value
      sbtPluginExtra(dependency, sbtV, scalaV)
    }

  /** Transforms `dependency` to be in the auto-compiler plugin configuration. */
  def compilerPlugin(dependency: ModuleID): ModuleID =
    dependency.configurations match
      case Some(confs) if confs.toLowerCase != "compile" && confs.nonEmpty =>
        sys.error(
          s"""Configuration-scoped compiler plugins are not supported.
             |Found: addCompilerPlugin(... % $confs)
             |Use: addCompilerPlugin(...) without configuration scope.
             |The plugin will be applied to all configurations.""".stripMargin
        )
      case _ =>
        // Compiler plugins should ignore the subproject platform and use JVM
        dependency
          .withConfigurations(Some("plugin->default(compile)"))
          .platform(Platform.jvm)

  /** Adds `dependency` to `libraryDependencies` in the auto-compiler plugin configuration. */
  def addCompilerPlugin(dependency: ModuleID): Setting[Seq[ModuleID]] =
    libraryDependencies += compilerPlugin(dependency)

  /** Constructs a setting that declares a new artifact `a` that is generated by `taskDef`. */
  def addArtifact(a: Artifact, taskDef: TaskKey[HashedVirtualFileRef]): SettingsDefinition =
    val pkgd = packagedArtifacts := Def.uncached(packagedArtifacts.value.updated(a, taskDef.value))
    Seq(artifacts += a, pkgd)

  /** Constructs a setting that declares a new artifact `artifact` that is generated by `taskDef`. */
  def addArtifact(
      artifact: Initialize[Artifact],
      taskDef: Initialize[Task[HashedVirtualFileRef]]
  ): SettingsDefinition =
    val artLocal = SettingKey.local[Artifact]
    val taskLocal = TaskKey.local[HashedVirtualFileRef]
    val art = artifacts := artLocal.value +: artifacts.value
    val pkgd = packagedArtifacts := Def.uncached(
      packagedArtifacts.value.updated(artLocal.value, taskLocal.value)
    )
    Seq(
      artLocal := artifact.value,
      taskLocal := taskDef.value,
      art,
      pkgd,
    )

  def runInputTask(
      config: Configuration,
      mainClass: String,
      baseArguments: String*
  ): Initialize[InputTask[Unit]] =
    Def.inputTask {
      given FileConverter = fileConverter.value
      import Def.*
      val r = (config / run / runner).value
      val cp = (config / fullClasspath).value
      val args = spaceDelimited().parsed
      r.run(mainClass, cp.files, baseArguments ++ args, streams.value.log).get
    }

  // public API
  /** Returns a vector of settings that create custom run input task. */
  def fullRunInputTask(
      scoped: InputKey[Unit],
      config: Configuration,
      mainClass: String,
      baseArguments: String*
  ): Vector[Setting[?]] =
    Vector(
      scoped := Def.inputTaskDyn {
        val result = Def.spaceDelimited().parsed
        initScoped(
          scoped.scopedKey,
          ClassLoaders.runner.mapReferenced(Project.mapScope(_.rescope(config))),
        ).zipWith(Def.task {
          ((config / fullClasspath).value, streams.value, fileConverter.value, result)
        }) { (rTask, t) =>
          (t, rTask) mapN { case ((cp, s, converter, args), r) =>
            given FileConverter = converter
            r.run(mainClass, cp.files, baseArguments ++ args, s.log).get
          }
        }
      }.evaluated
    ) ++ inTask(scoped)((config / forkOptions) := Def.uncached(runForkOptionsTask.value))

  // public API
  /** Returns a vector of settings that create custom run task. */
  def fullRunTask(
      scoped: TaskKey[Unit],
      config: Configuration,
      mainClass: String,
      arguments: String*
  ): Vector[Setting[?]] =
    Vector(
      scoped := initScoped(
        scoped.scopedKey,
        ClassLoaders.runner.mapReferenced(Project.mapScope(_.rescope(config))),
      ).zipWith(Def.task { ((config / fullClasspath).value, streams.value, fileConverter.value) }) {
        (rTask, t) =>
          (t, rTask).mapN { case ((cp, s, converter), r) =>
            given FileConverter = converter
            r.run(mainClass, cp.files, arguments, s.log).get
          }
      }.value
    ) ++ inTask(scoped)((config / forkOptions) := Def.uncached(runForkOptionsTask.value))

  def initScoped[T](sk: ScopedKey[?], i: Initialize[T]): Initialize[T] =
    initScope(fillTaskAxis(sk.scope, sk.key), i)
  def initScope[T](s: Scope, i: Initialize[T]): Initialize[T] =
    Project.inScope(s, i)

  /**
   * Disables post-compilation hook for determining tests for tab-completion (such as for 'test-only').
   * This is useful for reducing Test/compile time when not running test.
   */
  // scruff: ignore(no_default_param)
  def noTestCompletion(config: Configuration = Test): Setting[?] =
    inConfig(config)(Seq(definedTests := Def.uncached(detectTests.value))).head

  // scruff: ignore(no_default_param)
  def filterKeys(ss: Seq[Setting[?]], transitive: Boolean = false)(
      f: ScopedKey[?] => Boolean
  ): Seq[Setting[?]] =
    ss filter (s => f(s.key) && (!transitive || s.dependencies.forall(f)))

  implicit def sbtStateToUpperStateOps(s: State): UpperStateOps =
    new UpperStateOps.UpperStateOpsImpl(s)
end BuildExtra

trait DefExtra:
  private val ts: TaskSequential = new TaskSequential {}
  implicit def toTaskSequential(@deprecated("unused", "") d: Def.type): TaskSequential = ts

trait BuildCommon:

  /**
   * Allows a String to be used where a `NameFilter` is expected.
   * Asterisks (`*`) in the string are interpreted as wildcards.
   * All other characters must match exactly.  See GlobFilter.
   */
  implicit def globFilter(expression: String): NameFilter = GlobFilter(expression)

  extension (s: PathFinder)
    def classpath(using FileConverter): Classpath =
      val converter = summon[FileConverter]
      Attributed.blankSeq(s.get().map(p => converter.toVirtualFile(p.toPath): HashedVirtualFileRef))

  extension (s: Classpath)
    def files(using FileConverter): Seq[NioPath] =
      val converter = summon[FileConverter]
      Attributed.data(s).map(converter.toPath)

  extension (s: Seq[HashedVirtualFileRef])
    /** Converts the `Seq[HashedVirtualFileRef]` to a Classpath, which is an alias for `Seq[Attributed[HashedVirtualFileRef]]`. */
    def classpath: Classpath = Attributed.blankSeq(s)

  def overrideConfigs(cs: Configuration*)(
      configurations: Seq[Configuration]
  ): Seq[Configuration] =
    val existingName = configurations.map(_.name).toSet
    val newByName = cs.map(c => (c.name, c)).toMap
    val overridden = configurations map { conf =>
      newByName.getOrElse(conf.name, conf)
    }
    val newConfigs = cs filter { c =>
      !existingName(c.name)
    }
    overridden ++ newConfigs

  // these are intended for use in in put tasks for creating parsers
  def getFromContext[T](task: TaskKey[T], context: ScopedKey[?], s: State): Option[T] =
    SessionVar.get(SessionVar.resolveContext(task.scopedKey, context.scope, s), s)

  def loadFromContext[T](task: TaskKey[T], context: ScopedKey[?], s: State)(using
      f: JsonFormat[T]
  ): Option[T] =
    SessionVar.load(SessionVar.resolveContext(task.scopedKey, context.scope, s), s)

  // intended for use in constructing InputTasks
  def loadForParser[P, T](task: TaskKey[T])(
      f: (State, Option[T]) => Parser[P]
  )(using format: JsonFormat[T]): Initialize[State => Parser[P]] =
    loadForParserI(task)(Def.value(f))(using format)
  def loadForParserI[P, T](task: TaskKey[T])(
      init: Initialize[(State, Option[T]) => Parser[P]]
  )(using format: JsonFormat[T]): Initialize[State => Parser[P]] =
    Def.setting { (s: State) =>
      init.value(s, loadFromContext(task, resolvedScoped.value, s)(using format))
    }

  def getForParser[P, T](
      task: TaskKey[T]
  )(init: (State, Option[T]) => Parser[P]): Initialize[State => Parser[P]] =
    getForParserI(task)(Def.value(init))
  def getForParserI[P, T](
      task: TaskKey[T]
  )(init: Initialize[(State, Option[T]) => Parser[P]]): Initialize[State => Parser[P]] =
    Def.setting { (s: State) =>
      init.value(s, getFromContext(task, resolvedScoped.value, s))
    }

  // these are for use for constructing Tasks
  def loadPrevious[T](task: TaskKey[T])(using f: JsonFormat[T]): Initialize[Task[Option[T]]] =
    Def.task { loadFromContext(task, resolvedScoped.value, state.value)(using f) }
  def getPrevious[A](task: TaskKey[A]): Initialize[Task[Option[A]]] =
    Def.task { getFromContext(task, resolvedScoped.value, state.value) }

  private[sbt] def derive[T](s: Setting[T]): Setting[T] =
    Def.derive(s, allowDynamic = true, trigger = _ != streams.key, default = true)
end BuildCommon
