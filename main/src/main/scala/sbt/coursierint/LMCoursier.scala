/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package coursierint

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import lmcoursier.definitions.{
  Classifier,
  Configuration as CConfiguration,
  CacheLogger,
  Project as CProject,
  ModuleMatchers,
  Reconciliation,
  Strict as CStrict,
}
import lmcoursier.*
import lmcoursier.syntax.*
import lmcoursier.credentials.Credentials
import Keys.*
import sbt.librarymanagement.Credentials as IvyCredentials
import sbt.internal.librarymanagement.UserAgent
import sbt.internal.util.Util
import sbt.librarymanagement.*
import sbt.util.Logger
import sbt.io.syntax.*
import xsbti.AppConfiguration

object LMCoursier:
  private val credentialRegistry: ConcurrentHashMap[(String, String), IvyCredentials] =
    new ConcurrentHashMap
  private val preemptiveCredentialRegistry: ConcurrentHashMap[(String, String), java.lang.Boolean] =
    new ConcurrentHashMap

  private[sbt] def isPreemptiveCredential(credentials: IvyCredentials.DirectCredentials): Boolean =
    Option(preemptiveCredentialRegistry.get((credentials.host, credentials.realm)))
      .exists(_.booleanValue())

  def defaultUserAgent(sbtVer: String): String =
    sys.props
      .get(UserAgent.property)
      .getOrElse(s"${CoursierDependencyResolution.coursierUserAgent} ${UserAgent.sbt(sbtVer)}".trim)

  def defaultCacheLocation: File =
    def absoluteFile(path: String): File = new File(path).getAbsoluteFile()
    def windowsCacheDirectory: File =
      // Per discussion in https://github.com/dirs-dev/directories-jvm/issues/43,
      // LOCALAPPDATA environment variable may NOT represent the one-true
      // Known Folders API (https://docs.microsoft.com/en-us/windows/win32/shell/knownfolderid)
      // in case the user happened to have set the LOCALAPPDATA environmental variable.
      // Given that there's no reliable way of accessing this API from JVM, I think it's actually
      // better to use the LOCALAPPDATA as the first place to look.
      // When it is not found, it will fall back to $HOME/AppData/Local.
      // For the purpose of picking the Coursier cache directory, it's better to be
      // fast, reliable, and predictable rather than strict adherence to Microsoft.
      val base =
        sys.env
          .get("LOCALAPPDATA")
          .map(absoluteFile)
          .getOrElse(sbt.io.Path.userHome.getAbsoluteFile / "AppData" / "Local")
      base / "Coursier" / "Cache" / "v1"
    sys.props
      .get("sbt.coursier.home")
      .map(home => absoluteFile(home) / "cache")
      .orElse(sys.env.get("COURSIER_CACHE").map(absoluteFile))
      .orElse(sys.props.get("coursier.cache").map(absoluteFile)) match
      case Some(dir) => dir
      case _         =>
        if Util.isWindows then windowsCacheDirectory
        else CoursierDependencyResolution.defaultCacheLocation
  end defaultCacheLocation

  def relaxedForAllModules: Seq[(ModuleMatchers, Reconciliation)] =
    Vector((ModuleMatchers.all, Reconciliation.Relaxed))

  def coursierConfiguration(
      rs: Seq[Resolver],
      interProjectDependencies: Seq[CProject],
      extraProjects: Seq[CProject],
      fallbackDeps: Seq[FallbackDependency],
      appConfig: AppConfiguration,
      profiles: Set[String],
      scalaOrg: String,
      scalaVer: String,
      scalaBinaryVer: String,
      autoScalaLib: Boolean,
      scalaModInfo: Option[ScalaModuleInfo],
      excludeDeps: Seq[InclExclRule],
      credentials: Seq[Credentials],
      createLogger: Option[CacheLogger],
      cacheDirectory: File,
      reconciliation: Seq[(ModuleMatchers, Reconciliation)],
      ivyHome: Option[File],
      strict: Option[CStrict],
      depsOverrides: Seq[ModuleID],
      updateConfig: Option[UpdateConfiguration],
      sameVersions: Seq[Set[InclExclRule]],
      enableDependencyOverrides: Option[Boolean],
      localArtifactsShouldBeCached: Boolean,
      lockFile: Option[File],
      log: Logger
  ): CoursierConfiguration =
    val coursierExcludeDeps = Inputs
      .exclusions(
        excludeDeps,
        scalaVer,
        scalaBinaryVer,
        log
      )
      .toVector
      .map { (o, n) =>
        (o.value, n.value)
      }
      .sorted
    val autoScala = autoScalaLib && scalaModInfo.forall(
      _.overrideScalaVersion
    )
    val internalSbtScalaProvider = appConfig.provider.scalaProvider
    val sbtBootJars = internalSbtScalaProvider.jars()
    val sbtScalaVersion = internalSbtScalaProvider.version()
    val sbtScalaOrganization = "org.scala-lang" // always assuming sbt uses mainline scala
    val userForceVersions = Inputs.forceVersions(depsOverrides, scalaVer, scalaBinaryVer)
    Classpaths.warnResolversConflict(rs, log)
    Classpaths.errorInsecureProtocol(rs, log)
    val missingOk = updateConfig match
      case Some(uc) => uc.missingOk
      case _        => false
    val sbtVer = appConfig.provider.id.version
    CoursierConfiguration()
      .withResolvers(rs.toVector)
      .withInterProjectDependencies(interProjectDependencies.toVector)
      .withExtraProjects(extraProjects.toVector)
      .withFallbackDependencies(fallbackDeps.toVector)
      .withExcludeDependencies(coursierExcludeDeps)
      .withAutoScalaLibrary(autoScala)
      .withSbtScalaJars(sbtBootJars.toVector)
      .withSbtScalaVersion(sbtScalaVersion)
      .withSbtScalaOrganization(sbtScalaOrganization)
      .withMavenProfiles(profiles.toVector.sorted)
      .withScalaOrganization(scalaOrg)
      .withScalaVersion(scalaVer)
      .withCredentials(credentials)
      .withLogger(createLogger)
      .withCache(cacheDirectory)
      .withReconciliation(reconciliation.toVector)
      .withLog(log)
      .withIvyHome(ivyHome)
      .withStrict(strict)
      .withForceVersions(userForceVersions.toVector)
      .withMissingOk(missingOk)
      .withSameVersions(sameVersions)
      .withLocalArtifactsShouldBeCached(localArtifactsShouldBeCached)
      .withLockFile(lockFile)
      .withUserAgent(defaultUserAgent(sbtVer))
      .withEnableDependencyOverrides(enableDependencyOverrides)
  end coursierConfiguration

  def coursierConfigurationTask: Def.Initialize[Task[CoursierConfiguration]] = Def.task {
    val sv = scalaVersion.value
    val lockFile = dependencyLockFile.value
    val lockFileOpt = if lockFile.exists() then Some(lockFile) else None
    val ivyHomeOpt = ivyPaths.value.ivyHome.map(new File(_))
    coursierConfiguration(
      csrRecursiveResolvers.value,
      csrInterProjectDependencies.value.toVector,
      csrExtraProjects.value.toVector,
      csrFallbackDependencies.value,
      appConfiguration.value,
      csrMavenProfiles.value,
      scalaOrganization.value,
      sv,
      scalaBinaryVersion.value,
      autoScalaLibrary.value && !ScalaArtifacts.isScala3(sv) && !Classpaths.isScala213(sv),
      scalaModuleInfo.value,
      allExcludeDependencies.value,
      CoursierInputsTasks.credentialsTask.value,
      csrLogger.value,
      csrCacheDirectory.value,
      csrReconciliations.value,
      ivyHomeOpt,
      CoursierInputsTasks.strictTask.value,
      dependencyOverrides.value,
      Some(updateConfiguration.value),
      csrSameVersions.value,
      Some(csrMavenDependencyOverride.value),
      csrLocalArtifactsShouldBeCached.value,
      lockFileOpt,
      streams.value.log
    )
  }

  def updateClassifierConfigurationTask: Def.Initialize[Task[CoursierConfiguration]] = Def.task {
    val classifiers = transitiveClassifiers.value.map(Classifier(_))
    coursierConfigurationTask.value
      .withClassifiers(classifiers.toVector.map(_.value))
      .withHasClassifiers(true)
  }

  def updateSbtClassifierConfigurationTask: Def.Initialize[Task[CoursierConfiguration]] = Def.task {
    val sv = scalaVersion.value
    coursierConfiguration(
      csrSbtResolvers.value,
      Vector(),
      Vector(),
      csrFallbackDependencies.value,
      appConfiguration.value,
      csrMavenProfiles.value,
      scalaOrganization.value,
      sv,
      scalaBinaryVersion.value,
      autoScalaLibrary.value && !ScalaArtifacts.isScala3(sv) && !Classpaths.isScala213(sv),
      scalaModuleInfo.value,
      allExcludeDependencies.value,
      CoursierInputsTasks.credentialsTask.value,
      csrLogger.value,
      csrCacheDirectory.value,
      csrReconciliations.value,
      ivyPaths.value.ivyHome.map(new File(_)),
      CoursierInputsTasks.strictTask.value,
      dependencyOverrides.value,
      Some(updateConfiguration.value),
      csrSameVersions.value,
      Some(csrMavenDependencyOverride.value),
      csrLocalArtifactsShouldBeCached.value,
      None,
      streams.value.log
    )
  }

  def scalaCompilerBridgeConfigurationTask: Def.Initialize[Task[CoursierConfiguration]] = Def.task {
    val sv = scalaVersion.value
    coursierConfiguration(
      csrResolvers.value,
      Vector(),
      Vector(),
      csrFallbackDependencies.value,
      appConfiguration.value,
      csrMavenProfiles.value,
      scalaOrganization.value,
      sv,
      scalaBinaryVersion.value,
      autoScalaLibrary.value && !ScalaArtifacts.isScala3(sv) && !Classpaths.isScala213(sv),
      scalaModuleInfo.value,
      allExcludeDependencies.value,
      CoursierInputsTasks.credentialsTask.value,
      csrLogger.value,
      csrCacheDirectory.value,
      csrReconciliations.value,
      ivyPaths.value.ivyHome.map(new File(_)),
      CoursierInputsTasks.strictTask.value,
      dependencyOverrides.value,
      Some(updateConfiguration.value),
      csrSameVersions.value,
      Some(csrMavenDependencyOverride.value),
      csrLocalArtifactsShouldBeCached.value,
      None,
      streams.value.log
    )
  }

  def coursierLoggerTask: Def.Initialize[Task[Option[CacheLogger]]] = Def.task {
    val st = Keys.streams.value
    val progress = (ThisBuild / useSuperShell).value
    // Always supply a logger: this suppresses coursier's own per-module progress bar and lets
    // resolution run in parallel across modules. Under the super shell we feed the per-command
    // resolution-progress sink (rendered as one task-level line by TaskProgress); otherwise the
    // quiet debug logger.
    if progress then
      Some(
        Keys.state.value
          .get(Keys.resolutionProgress)
          .map(new ResolutionProgressLogger(_))
          .getOrElse(CacheLogger.nop)
      )
    else Some(new CoursierLogger(st.log))
  }

  class CoursierLogger(logger: Logger) extends CacheLogger:
    override def downloadedArtifact(url: String, success: Boolean): Unit =
      logger.debug(s"downloaded $url")

  def publicationsSetting(packageConfigs: Seq[(Configuration, CConfiguration)]): Def.Setting[?] =
    csrPublications := Def.uncached(
      CoursierArtifactsTasks.coursierPublicationsTask(packageConfigs*).value
    )

  // This emulates Ivy's credential registration which basically keeps mutating global registry
  def allCredentialsTask: Def.Initialize[Task[Seq[IvyCredentials]]] = Def.task {
    val st = streams.value
    def registerCredentials(creds: IvyCredentials): Unit =
      (creds match
        case dc: IvyCredentials.DirectCredentials =>
          Right((dc, false))
        case fc: IvyCredentials.FileCredentials =>
          sbt.librarymanagement.CredentialUtils
            .loadCredentialsWithOptions(fc.path)
            .map(loaded => (loaded.credentials, loaded.preemptive))
      ) match
        case Left(err)              => st.log.warn(err)
        case Right((d, preemptive)) =>
          val key = (d.host, d.realm)
          credentialRegistry.put(key, d)
          preemptiveCredentialRegistry.put(key, java.lang.Boolean.valueOf(preemptive))
          ()
    import scala.jdk.CollectionConverters.*
    (ThisBuild / Keys.credentials).value foreach registerCredentials
    (LocalRootProject / Keys.credentials).value foreach registerCredentials
    Keys.credentials.value foreach registerCredentials
    credentialRegistry.values.asScala.toVector
  }
end LMCoursier
