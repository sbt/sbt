package lmcoursier

import java.io.File
import java.net.{ URI, URLClassLoader }

import coursier.{ Organization, Resolution }
import coursier.core.{ Classifier, Configuration, Dependency, VariantPublication, Publication }
import coursier.cache.CacheDefaults
import coursier.util.Artifact
import coursier.version.VersionConstraint
import lmcoursier.definitions.ToCoursier
import lmcoursier.internal.{
  ArtifactsParams,
  ArtifactsRun,
  CoursierModuleDescriptor,
  InterProjectRepository,
  JniUtilsSetup,
  LockFile,
  LockedArtifactsRun,
  ResolutionParams,
  ResolutionRun,
  ResolutionSerializer,
  Resolvers,
  SbtBootJars,
  UpdateParams,
  UpdateRun
}
import lmcoursier.syntax.*
import sbt.librarymanagement.*
import sbt.util.Logger
import coursier.core.BomDependency
import scala.util.control.NonFatal
import scala.util.{ Try, Failure }

class CoursierDependencyResolution(
    conf: CoursierConfiguration,
    protocolHandlerConfiguration: Option[CoursierConfiguration],
    bootstrappingProtocolHandler: Boolean
) extends DependencyResolutionInterface:

  def this(conf: CoursierConfiguration) =
    this(
      conf,
      protocolHandlerConfiguration = None,
      bootstrappingProtocolHandler = true
    )

  JniUtilsSetup.ensureSetup()

  private var protocolHandlerClassLoader: Option[ClassLoader] = None
  private val protocolHandlerClassLoaderLock = new Object

  private def fetchProtocolHandlerClassLoader(
      configuration: UpdateConfiguration,
      uwconfig: UnresolvedWarningConfiguration,
      log: Logger
  ): ClassLoader =

    val conf0 = protocolHandlerConfiguration.getOrElse(conf)

    def isUnknownProtocol(rawURL: String): Boolean =
      Try(new URI(rawURL).toURL) match
        case Failure(ex) if ex.getMessage.startsWith("unknown protocol: ") => true
        case _                                                             => false

    val confWithoutUnknownProtocol =
      conf0.withResolvers(
        conf0.resolvers.filter {
          case maven: MavenRepository =>
            !isUnknownProtocol(maven.root)
          case _ =>
            true
        }
      )

    val resolution = new CoursierDependencyResolution(
      conf = confWithoutUnknownProtocol,
      protocolHandlerConfiguration = None,
      bootstrappingProtocolHandler = false
    )

    val fakeModule =
      ModuleDescriptorConfiguration(
        ModuleID("lmcoursier", "lmcoursier", "0.1.0"),
        ModuleInfo("protocol-handler")
      )
        .withDependencies(conf0.protocolHandlerDependencies.toVector)

    val reportOrUnresolved =
      resolution.update(moduleDescriptor(fakeModule), configuration, uwconfig, log)

    val report = reportOrUnresolved match
      case Right(report0) =>
        report0

      case Left(unresolvedWarning) =>
        import sbt.util.ShowLines.*
        unresolvedWarning.lines.foreach(log.warn(_))
        throw unresolvedWarning.resolveException

    val jars =
      for
        reportConfiguration <- report.configurations.filter(_.configuration.name == "runtime")
        module <- reportConfiguration.modules
        (_, jar) <- module.artifacts
      yield jar

    new URLClassLoader(jars.map(_.toURI().toURL()).toArray)
  end fetchProtocolHandlerClassLoader

  /*
   * Based on earlier implementations by @leonardehrenfried (https://github.com/sbt/librarymanagement/pull/190)
   * and @andreaTP (https://github.com/sbt/librarymanagement/pull/270), then adapted to the code from the former
   * sbt-coursier, that was moved to this module.
   */

  def moduleDescriptor(moduleSetting: ModuleDescriptorConfiguration): ModuleDescriptor =
    CoursierModuleDescriptor(moduleSetting, conf)

  def update(
      module: ModuleDescriptor,
      configuration: UpdateConfiguration,
      uwconfig: UnresolvedWarningConfiguration,
      log: Logger
  ): Either[UnresolvedWarning, UpdateReport] =

    if bootstrappingProtocolHandler && protocolHandlerClassLoader.isEmpty then
      protocolHandlerClassLoaderLock.synchronized {
        if bootstrappingProtocolHandler && protocolHandlerClassLoader.isEmpty then
          val classLoader = fetchProtocolHandlerClassLoader(configuration, uwconfig, log)
          protocolHandlerClassLoader = Some(classLoader)
      }

    val conf = this.conf.withUpdateConfiguration(configuration)

    // TODO Take stuff in configuration into account? uwconfig too?

    val module0 = module match
      case c: CoursierModuleDescriptor =>
        c.descriptor
      case other =>
        other.moduleSettings match
          case d: ModuleDescriptorConfiguration => d
          case s                                => sys.error(s"unrecognized module settings: $s")

    val soOpt = module0.scalaModuleInfo
      .map(_.scalaOrganization)
      .orElse(conf.scalaOrganization)
      .map(Organization.apply)

    val so = soOpt.getOrElse(Organization("org.scala-lang"))
    val sv = module0.scalaModuleInfo
      .map(_.scalaFullVersion)
      .orElse(conf.scalaVersion)
      // FIXME Manage to do stuff below without a scala version?
      .getOrElse(scala.util.Properties.versionNumberString)

    val sbv = module0.scalaModuleInfo.map(_.scalaBinaryVersion).getOrElse {
      sv.split('.').take(2).mkString(".")
    }
    val projectPlatform = module0.scalaModuleInfo.flatMap(_.platform)
    val (mod, ver) = FromSbt.moduleVersion(
      module0.module,
      sv,
      sbv,
      optionalCrossVer = true,
      projectPlatform = projectPlatform
    )
    val interProjectDependencies =
      val needed = conf.interProjectDependencies.exists { p =>
        p.module == mod && p.version == ver
      }

      if needed then conf.interProjectDependencies.map(ToCoursier.project)
      else Vector.empty[coursier.core.Project]

    val extraProjects = conf.extraProjects.map(ToCoursier.project)

    val verbosityLevel = conf.verbosityLevel

    val ttl = conf.ttl
    val loggerOpt = conf.logger.map(ToCoursier.cacheLogger)
    val cache = conf.cache.getOrElse(CacheDefaults.location)
    val cachePolicies = conf.cachePolicies.map(ToCoursier.cachePolicy)
    val checksums = conf.checksums
    val projectName = module0.module.name

    val ivyProperties = ResolutionParams.defaultIvyProperties(conf.ivyHome)

    val classifiers =
      if conf.hasClassifiers then Some(conf.classifiers.map(Classifier(_)))
      else None

    val authenticationByRepositoryId = conf.authenticationByRepositoryId.toMap

    def preemptiveAuthentication(resolver: Resolver): Option[coursier.core.Authentication] =
      def originOf(url: String): Option[URI] =
        val schemeEnd = url.indexOf("://")
        if schemeEnd < 0 then None
        else
          val pathStart = url.indexOf('/', schemeEnd + 3)
          val authority = if pathStart < 0 then url else url.take(pathStart)
          Try(URI.create(authority)).toOption.flatMap { uri =>
            Option(uri.getHost).map(_ => uri)
          }

      val location = resolver match
        case m: MavenRepository => originOf(m.root)
        case u: URLRepository   =>
          for
            artifact <- u.patterns.artifactPatterns.headOption.flatMap(originOf)
            metadata <- u.patterns.ivyPatterns.headOption.flatMap(originOf)
            if artifact == metadata
          yield artifact
        case _ => None

      location.flatMap { origin =>
        conf.credentials.collect {
          case d: lmcoursier.credentials.DirectCredentials
              if d.preemptive && origin.getHost.equalsIgnoreCase(d.host) &&
                (origin.getScheme.equalsIgnoreCase("https") ||
                  (!d.httpsOnly && origin.getScheme.equalsIgnoreCase("http"))) =>
            d
        } match
          case Seq(credentials) => Some(ToCoursier.preemptiveAuthentication(credentials))
          case _                => None
      }
    end preemptiveAuthentication

    val mainRepositories = conf.resolvers
      .flatMap { resolver =>
        Resolvers.repository(
          resolver,
          ivyProperties,
          log,
          authenticationByRepositoryId
            .get(resolver.name)
            .map(ToCoursier.authentication)
            .orElse(preemptiveAuthentication(resolver)),
          protocolHandlerClassLoader.toSeq,
        )
      }

    val interProjectRepo = InterProjectRepository(interProjectDependencies)
    val extraProjectsRepo = InterProjectRepository(extraProjects)

    // BOM (Bill of Materials): deps with only pom artifact (e.g. .pomOnly()) go to Resolve.addBom (sbt#4531)
    def isBom(m: ModuleID): Boolean =
      m.explicitArtifacts.nonEmpty && m.explicitArtifacts.forall(_.`type` == "pom")
    val (bomModules, regularModules) = module0.dependencies.partition(isBom)
    val bomScopes = Seq(Configuration.empty, Configuration.provided, Configuration.test)
    val boms: Seq[BomDependency] = bomModules.flatMap { m =>
      val (mod, ver) =
        FromSbt.moduleVersion(
          m,
          sv,
          sbv,
          optionalCrossVer = true,
          projectPlatform = projectPlatform
        )
      bomScopes.map(BomDependency(ToCoursier.module(mod), VersionConstraint(ver), _))
    }
    // Coursier fills version from BOM only when versionConstraint is empty (Resolution.processedRootDependencies).
    // So for deps with "*" or "" and BOMs present, pass empty version so BOM can supply it (sbt#4531).
    val dependencies = regularModules
      .flatMap { d =>
        FromSbt.dependencies(d, sv, sbv, optionalCrossVer = true, projectPlatform = projectPlatform)
      }
      .map { (config, dep) =>
        val depForResolve =
          if boms.nonEmpty && (dep.version == "*" || dep.version.isEmpty) then
            lmcoursier.definitions.Dependency(
              dep.module,
              "",
              dep.configuration,
              dep.exclusions,
              dep.publication,
              dep.optional,
              dep.transitive
            )
          else dep
        (ToCoursier.configuration(config), ToCoursier.dependency(depForResolve))
      }

    val orderedConfigs = Inputs
      .orderedConfigurations(Inputs.configExtendsSeq(module0.configurations))
      .map { (config, extends0) =>
        (ToCoursier.configuration(config), extends0.map(ToCoursier.configuration))
      }

    val cache0 = coursier.cache
      .FileCache()
      .copy(
        location = cache,
        cachePolicies = cachePolicies,
        ttl = ttl,
        checksums = checksums,
        credentials = conf.credentials.map(ToCoursier.credentials),
        followHttpToHttpsRedirections = conf.followHttpToHttpsRedirections.getOrElse(true),
        localArtifactsShouldBeCached = conf.localArtifactsShouldBeCached,
        userAgent = conf.userAgent
      )

    val excludeDependencies = conf.excludeDependencies.map { (strOrg, strName) =>
      (coursier.Organization(strOrg), coursier.ModuleName(strName))
    }.toSet

    val autoScalaLib =
      conf.autoScalaLibrary && module0.scalaModuleInfo.forall(_.overrideScalaVersion)
    val resolutionParams = ResolutionParams(
      dependencies = dependencies,
      fallbackDependencies = conf.fallbackDependencies,
      orderedConfigs = orderedConfigs,
      autoScalaLibOpt = if autoScalaLib then Some((so, sv)) else None,
      mainRepositories = mainRepositories,
      parentProjectCache = Map.empty,
      interProjectDependencies = interProjectDependencies,
      internalRepositories = Seq(interProjectRepo, extraProjectsRepo),
      sbtClassifiers = conf.sbtClassifiers,
      projectName = projectName,
      loggerOpt = loggerOpt,
      cache = cache0,
      parallel = conf.parallelDownloads,
      params = coursier.params
        .ResolutionParams()
        .copy(
          maxIterations = conf.maxIterations,
          profiles = conf.mavenProfiles.toSet,
          forceVersion0 = conf.forceVersions
            .map: (k, v) =>
              (ToCoursier.module(k), ToCoursier.versionConstraint(v))
            .toMap,
          scalaOrganizationOverride = soOpt,
          reconciliation0 = conf.reconciliation.map: (k, v) =>
            ToCoursier.moduleMatchers(k) -> ToCoursier.constraintReconciliation(v),
          exclusions = excludeDependencies,
          enableDependencyOverrides = conf.enableDependencyOverrides,
          rules = ToCoursier.sameVersions(conf.sameVersions)
        ),
      strictOpt = conf.strict.map(ToCoursier.strict),
      missingOk = conf.missingOk,
      retry = conf.retry.getOrElse(ResolutionParams.defaultRetry),
      boms = boms,
    )

    def artifactsParams(resolutions: Map[Configuration, Resolution]): ArtifactsParams =
      ArtifactsParams(
        classifiers = classifiers,
        resolutions = resolutions.values.toSeq.distinct,
        includeSignatures = false,
        loggerOpt = loggerOpt,
        projectName = projectName,
        sbtClassifiers = conf.sbtClassifiers,
        cache = cache0,
        parallel = conf.parallelDownloads,
        classpathOrder = conf.classpathOrder,
        missingOk = conf.missingOk
      )

    val sbtBootJarOverrides = SbtBootJars(
      conf.sbtScalaOrganization.fold(Organization("org.scala-lang"))(Organization(_)),
      conf.sbtScalaVersion.getOrElse(sv),
      conf.sbtScalaJars
    )

    val configs = Inputs.coursierConfigurationsMap(module0.configurations).map { (k, l) =>
      ToCoursier.configuration(k) -> l.map(ToCoursier.configuration)
    }

    def updateParams(
        resolutions: Map[Configuration, Resolution],
        artifacts: Seq[
          (Dependency, Either[VariantPublication, Publication], Artifact, Option[File])
        ]
    ) =
      UpdateParams(
        thisModule = (ToCoursier.module(mod), ver),
        artifacts = artifacts.collect { case (d, p, a, Some(f)) => a -> f }.toMap,
        fullArtifacts = Some(artifacts.map { (d, p, a, f) => (d, p, a) -> f }.toMap),
        classifiers = classifiers,
        configs = configs,
        dependencies = dependencies,
        forceVersions = conf.forceVersions.map { (m, v) => (ToCoursier.module(m), v) }.toMap,
        interProjectDependencies = interProjectDependencies,
        res = resolutions,
        includeSignatures = false,
        sbtBootJarOverrides = sbtBootJarOverrides,
        classpathOrder = conf.classpathOrder,
        missingOk = conf.missingOk,
        classLoaders = protocolHandlerClassLoader.toSeq,
      )

    val e = for
      (resolutions, lockDataOpt) <- ResolutionRun.resolutionsWithLockFileData(
        resolutionParams,
        verbosityLevel,
        log,
        conf.lockFile,
        conf.scalaVersion
      )
      artifactResult0 <- lockDataOpt match
        case Some(lockData) =>
          LockedArtifactsRun.fetchFromLockFile(lockData, cache0, verbosityLevel, log) match
            case Right(arts) => Right(arts)
            case Left(err)   =>
              if verbosityLevel >= 1 then
                log.warn(s"Failed to fetch from lock file: $err, falling back to normal fetch")
              ArtifactsRun(artifactsParams(resolutions), verbosityLevel, log)
                .map(_.fullDetailedArtifacts0)
        case None =>
          ArtifactsRun(artifactsParams(resolutions), verbosityLevel, log)
            .map(_.fullDetailedArtifacts0)
    yield
      val artifactResult = artifactResult0.map {
        case (d, p: Publication, a, o) =>
          (d, (Right(p): Either[VariantPublication, Publication]), a, o)
        case (d, p: Either[VariantPublication, Publication], a, o) => (d, p, a, o)
      }
      val updateParams0 = updateParams(resolutions, artifactResult)
      val report = UpdateRun.update(updateParams0, verbosityLevel, log)
      if lockDataOpt.isEmpty then
        conf.lockFile.foreach: lockFile =>
          val isDependencyLockFile = LockFile.read(lockFile).exists(_.buildClock.length == 64)
          if !isDependencyLockFile then
            val artifactMap = artifactResult
              .groupBy(_._1)
              .view
              .mapValues(_.map {
                case (_, Right(pub), art, _) =>
                  val originalUrl =
                    lmcoursier.internal.CacheUrlConversion.cacheFileToOriginalUrl(art.url, cache)
                  (originalUrl, pub.classifier.value, pub.ext.value)
                case (_, Left(pub), art, _) =>
                  sys.error("unsupported")
              })
              .toMap
            ResolutionSerializer.extractLockFileData(
              resolutions,
              resolutionParams,
              conf.scalaVersion,
              "2.0.0",
              artifactMap
            ) match
              case Right(lockData) => LockFile.write(lockFile, lockData)
              case Left(err)       => throw err
          end if
      end if
      report
    e.left.map(unresolvedWarningOrThrow(module0.module, uwconfig, _))
  end update

  private def toModuleId(module: coursier.core.Module, version: String): ModuleID =
    ModuleID(module.organization.value, module.name.value, version)
      .withExtraAttributes(module.attributes)

  private type DependencyKey = (coursier.core.Module, String)

  private def dependencyKey(dependency: Dependency): DependencyKey =
    dependency.module -> dependency.versionConstraint.asString

  private def sortDependencies(dependencies: Seq[Dependency]): Vector[Dependency] =
    dependencies.toVector.sortBy { dep =>
      (dep.module.organization.value, dep.module.name.value, dep.versionConstraint.asString)
    }

  private def safeDependenciesOf(
      resolution: Resolution,
      dependency: Dependency
  ): Vector[Dependency] =
    try
      resolution.dependenciesOf0(dependency, false, false) match
        case Right(deps) => sortDependencies(deps)
        case Left(_)     => Vector.empty
    catch case NonFatal(_) => Vector.empty

  private def pathScore(path: Vector[Dependency]): (Int, String) =
    path.size -> path
      .map(dep =>
        s"${dep.module.organization.value}:${dep.module.name.value}:${dep.versionConstraint.asString}"
      )
      .mkString("->")

  private def betterPath(
      candidate: Vector[Dependency],
      currentBest: Option[Vector[Dependency]]
  ): Option[Vector[Dependency]] =
    currentBest match
      case Some(best) =>
        val (bestLength, bestPathStr) = pathScore(best)
        val (candidateLength, candidatePathStr) = pathScore(candidate)
        if bestLength > candidateLength || (bestLength == candidateLength && bestPathStr >= candidatePathStr)
        then currentBest
        else Some(candidate)
      case _ => Some(candidate)

  private def longestPathToTarget(
      resolution: Resolution,
      current: Dependency,
      target: DependencyKey,
      seen: Set[DependencyKey]
  ): Option[Vector[Dependency]] =
    val currentKey = dependencyKey(current)
    if currentKey == target then Some(Vector(current))
    else
      safeDependenciesOf(resolution, current).iterator
        .filterNot(dep => seen(dependencyKey(dep)))
        .foldLeft(Option.empty[Vector[Dependency]]) { (best, dep) =>
          val key = dependencyKey(dep)
          val candidate = longestPathToTarget(resolution, dep, target, seen + key).map { tail =>
            current +: tail
          }
          candidate match
            case Some(path) => betterPath(path, best)
            case None       => best
        }

  private def resolvePath(
      resolution: Resolution,
      failedDependency: Dependency,
      rootModule: ModuleID
  ): Seq[ModuleID] =
    val normalizedRootModule = rootModule.withConfigurations(None)
    val roots = sortDependencies(resolution.rootDependencies)
    val target = dependencyKey(failedDependency)
    val resolvedPath = roots
      .foldLeft(Option.empty[Vector[Dependency]]) { (best, root) =>
        val candidate = longestPathToTarget(resolution, root, target, Set(dependencyKey(root)))
        candidate match
          case Some(path) => betterPath(path, best)
          case None       => best
      }
      .getOrElse(Vector(failedDependency))

    normalizedRootModule +: resolvedPath.map(dep =>
      toModuleId(dep.module, dep.versionConstraint.asString)
    )

  private def failedPaths(
      rootModule: ModuleID,
      resolution: Resolution,
      downloadErrors: Seq[coursier.error.ResolutionError.CantDownloadModule]
  ): Map[ModuleID, Seq[ModuleID]] =
    downloadErrors.map { err =>
      val failedDependency = Dependency(err.module, err.versionConstraint)
      val failedModule = toModuleId(err.module, err.versionConstraint.asString)
      failedModule -> resolvePath(resolution, failedDependency, rootModule)
    }.toMap

  private def unresolvedWarningOrThrow(
      rootModule: ModuleID,
      uwconfig: UnresolvedWarningConfiguration,
      ex: coursier.error.CoursierError
  ): UnresolvedWarning =

    // TODO Take coursier.error.FetchError.DownloadingArtifacts into account

    val downloadErrors = ex match
      case ex0: coursier.error.ResolutionError =>
        ex0.errors.collect { case err: coursier.error.ResolutionError.CantDownloadModule =>
          err
        }
      case _ =>
        Nil
    val otherErrors = ex match
      case ex0: coursier.error.ResolutionError =>
        ex0.errors.flatMap {
          case _: coursier.error.ResolutionError.CantDownloadModule => None
          case err                                                  => Some(err)
        }
      case _ =>
        Seq(ex)

    if otherErrors.isEmpty then
      val resolution = ex match
        case ex0: coursier.error.ResolutionError => ex0.resolution
        case _                                   => Resolution()
      val resolvedPaths = failedPaths(rootModule, resolution, downloadErrors)
      val r = new ResolveException(
        downloadErrors.map(_.getMessage),
        downloadErrors.map { err =>
          ModuleID(
            err.module.organization.value,
            err.module.name.value,
            err.versionConstraint.asString,
          )
            .withExtraAttributes(err.module.attributes)
        },
        resolvedPaths
      )
      UnresolvedWarning(r, uwconfig)
    else throw ex
  end unresolvedWarningOrThrow
end CoursierDependencyResolution

object CoursierDependencyResolution:
  JniUtilsSetup.ensureSetup()

  // Built at runtime, not as a single literal: lmCoursierShaded's relocation rewrites any string
  // constant shaped like a "coursier."-prefixed path, which would otherwise silently turn this
  // into "lmcoursier.internal.shaded.coursier.http.agent" and break the override.
  private val userAgentPropertyKey: String = Seq("coursier", "http", "agent").mkString(".")

  lazy val coursierUserAgent: String =
    sys.props.get(userAgentPropertyKey).getOrElse(coursierUserAgent0)
  // Reads the version from a resource rather than the jar manifest, which lmCoursierShaded's assembly merge clobbers.
  private def coursierUserAgent0: String =
    val version =
      Option(getClass.getResourceAsStream("/lmcoursier/coursier.properties"))
        .flatMap { in =>
          scala.util
            .Using(in) { in0 =>
              val props = new java.util.Properties
              props.load(in0)
              Option(props.getProperty("version"))
            }
            .toOption
            .flatten
        }
        .flatMap(CrossVersion.partialVersion)
        .map((major, minor) => s"$major.$minor")
        .getOrElse("2.1")
    s"Coursier/$version (+https://github.com/coursier)"

  def apply(configuration: CoursierConfiguration): DependencyResolution =
    DependencyResolution(new CoursierDependencyResolution(configuration))

  def apply(
      configuration: CoursierConfiguration,
      protocolHandlerConfiguration: Option[CoursierConfiguration]
  ): DependencyResolution =
    DependencyResolution(
      new CoursierDependencyResolution(
        configuration,
        protocolHandlerConfiguration,
        bootstrappingProtocolHandler = true
      )
    )

  def defaultCacheLocation: File =
    CacheDefaults.location

  private[lmcoursier] def cacheFileToOriginalUrl(fileUrl: String, cacheDir: File): String =
    lmcoursier.internal.CacheUrlConversion.cacheFileToOriginalUrl(fileUrl, cacheDir)
end CoursierDependencyResolution
