package lmcoursier.internal

import coursier.Artifacts
import coursier.cache.CacheLogger
import coursier.cache.loggers.{ FallbackRefreshDisplay, ProgressBarRefreshDisplay, RefreshLogger }
import coursier.core.{ Dependency, Publication, Type }
import coursier.error.FetchError
import coursier.util.Artifact
import sbt.util.Logger

// private[lmcoursier]
object ArtifactsRun:

  def apply(
      params: ArtifactsParams,
      verbosityLevel: Int,
      log: Logger
  ): Either[coursier.error.FetchError, Artifacts.Result] =

    val printOptionalMessage = verbosityLevel >= 0 && verbosityLevel <= 1

    val artifactInitialMessage =
      if verbosityLevel >= 0 then
        s"Fetching artifacts of ${params.projectName}" +
          (if params.sbtClassifiers then " (sbt classifiers)" else "")
      else ""

    val coursierLogger = params.loggerOpt.getOrElse {
      RefreshLogger.create(
        if RefreshLogger.defaultFallbackMode then new FallbackRefreshDisplay()
        else
          ProgressBarRefreshDisplay.create(
            if printOptionalMessage then log.info(artifactInitialMessage),
            if printOptionalMessage || verbosityLevel >= 2 then
              log.info(
                s"Fetched artifacts of ${params.projectName}" +
                  (if params.sbtClassifiers then " (sbt classifiers)" else "")
              )
          )
      )
    }

    Lock.maybeSynchronized(needsLock =
      Lock.progressBarActive(
        hasCustomLogger = params.loggerOpt.nonEmpty,
        fallbackMode = RefreshLogger.defaultFallbackMode
      )
    ) {
      result(params, coursierLogger, log)
    }
  end apply

  private def result(
      params: ArtifactsParams,
      coursierLogger: CacheLogger,
      log: Logger
  ): Either[coursier.error.FetchError, Artifacts.Result] =
    def fetch(rewriteUrls: Boolean): Either[coursier.error.FetchError, Artifacts.Result] =
      val base = coursier
        .Artifacts()
        .withArtifactTypes(Set(Type.all))
        .addExtraArtifacts { l =>
          if params.includeSignatures then l.flatMap(_._3.extra.get("sig").toSeq)
          else Nil
        }
        .addTransformArtifacts { artifacts =>
          if params.missingOk then
            artifacts.map { (dependency, publication, artifact) =>
              (dependency, publication, artifact.copy(optional = true))
            }
          else artifacts
        }
        .copy(
          resolutions = params.resolutions,
          classifiers = params.classifiers.getOrElse(Nil).toSet,
          classpathOrder = params.classpathOrder,
          cache = params.cache.copy(logger = coursierLogger)
        )
      val withFallback =
        if rewriteUrls then base.addTransformArtifacts(rewriteArtifactUrls)
        else base
      withFallback.eitherResult()
    end fetch

    fetch(rewriteUrls = false) match
      case Left(e) if isRateLimitedFetch(e) && ResolutionRun.fallbackUrlMappings.nonEmpty =>
        log.warn("Artifact download was rate-limited (HTTP 429); retrying via fallback mirror")
        fetch(rewriteUrls = true)
      case other => other
  end result

  private def rewriteArtifactUrls(
      artifacts: Seq[(Dependency, Publication, Artifact)]
  ): Seq[(Dependency, Publication, Artifact)] =
    val mappings = ResolutionRun.fallbackUrlMappings
    artifacts.map { (dependency, publication, artifact) =>
      (dependency, publication, artifact.copy(url = rewriteUrl(artifact.url, mappings)))
    }

  private[internal] def rewriteUrl(url: String, mappings: Seq[(String, String)]): String =
    mappings
      .collectFirst {
        case (source, dest) if url.startsWith(source.stripSuffix("/") + "/") =>
          dest.stripSuffix("/") + url.stripPrefix(source.stripSuffix("/"))
      }
      .getOrElse(url)

  private[internal] def isRateLimitedFetch(e: FetchError): Boolean =
    e match
      case d: FetchError.DownloadingArtifacts =>
        d.errors.exists { (_, err) =>
          err.message.contains("(HTTP 429)") || err.message.contains("response code: 429")
        }
end ArtifactsRun
