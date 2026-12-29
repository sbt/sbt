package lmcoursier.internal

import coursier.CoursierEnv
import coursier.core.{ Module, ModuleName, Organization, Resolution }
import coursier.error.ResolutionError.CantDownloadModule
import coursier.maven.MavenRepository
import coursier.params.Mirror
import coursier.util.EnvValues
import coursier.version.VersionConstraint
import sbt.io.IO
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.io.File

class ResolutionRunSpec extends AnyFunSuite with Matchers:

  private def cantDownload(errors: String*): CantDownloadModule =
    new CantDownloadModule(
      Resolution(),
      Module(Organization("org"), ModuleName("mod"), Map.empty),
      VersionConstraint("1.0"),
      errors.toSeq
    )

  test("503 is a transient resolution error"):
    val err = cantDownload(
      "Server returned HTTP response code: 503 for URL: https://repo.example.com/org/mod/1.0/mod-1.0.pom"
    )
    ResolutionRun.isTransientResolutionError(err) shouldBe true

  test("500 is a transient resolution error"):
    val err = cantDownload(
      "Server returned HTTP response code: 500 for URL: https://repo.example.com/org/mod/1.0/mod-1.0.pom"
    )
    ResolutionRun.isTransientResolutionError(err) shouldBe true

  test("connection timeout is a transient resolution error"):
    val err = cantDownload("Connection timed out")
    ResolutionRun.isTransientResolutionError(err) shouldBe true

  test("404 is not a transient resolution error"):
    val err = cantDownload(
      "Server returned HTTP response code: 404 for URL: https://repo.example.com/org/mod/1.0/mod-1.0.pom"
    )
    ResolutionRun.isTransientResolutionError(err) shouldBe false

  private val unset = EnvValues(None, None)

  private def withMirrorOfAll(f: File => Unit): Unit =
    IO.withTemporaryDirectory: dir =>
      IO.write(
        new File(dir, "settings.xml"),
        """<settings>
          |  <mirrors>
          |    <mirror>
          |      <id>internal</id>
          |      <url>https://nexus.example.com/repository/maven-public</url>
          |      <mirrorOf>*</mirrorOf>
          |    </mirror>
          |  </mirrors>
          |</settings>
          |""".stripMargin
      )
      f(dir)

  test("settings.xml mirrors are ignored unless the Maven settings are set explicitly"):
    withMirrorOfAll: dir =>
      val mavenHome = EnvValues(Some(dir.getAbsolutePath), None)
      assert(CoursierEnv.defaultMavenSettingsMirrors(unset, mavenHome, unset).nonEmpty)
      assert(ResolutionRun.mavenSettingsMirrors(unset, mavenHome, unset).isEmpty)

  test("settings.xml mirrors are read when the Maven settings are set explicitly"):
    withMirrorOfAll: dir =>
      val settings = new File(dir, "settings.xml").getAbsolutePath
      assert(
        ResolutionRun.mavenSettingsMirrors(EnvValues(Some(settings), None), unset, unset).size == 1
      )
      assert(
        ResolutionRun.mavenSettingsMirrors(EnvValues(None, Some(settings)), unset, unset).size == 1
      )
      val mavenHome = EnvValues(Some(dir.getAbsolutePath), None)
      assert(
        ResolutionRun
          .mavenSettingsMirrors(EnvValues(Some("true"), None), mavenHome, unset)
          .size == 1
      )
      assert(
        ResolutionRun.mavenSettingsMirrors(EnvValues(Some("false"), None), mavenHome, unset).isEmpty
      )

  test("429 is a rate-limited resolution error"):
    val err = cantDownload(
      "Server returned HTTP response code: 429 for URL: https://repo1.maven.org/maven2/org/mod/1.0/mod-1.0.pom"
    )
    assert(ResolutionRun.isRateLimited(err))

  test("a retryable HTTP 429 is a rate-limited resolution error"):
    val err = cantDownload(
      "retryable HTTP error: https://repo1.maven.org/maven2/org/mod/1.0/mod-1.0.pom (HTTP 429)"
    )
    assert(ResolutionRun.isRateLimited(err))

  test("503 is not a rate-limited resolution error"):
    val err = cantDownload(
      "Server returned HTTP response code: 503 for URL: https://repo.example.com/org/mod/1.0/mod-1.0.pom"
    )
    assert(!ResolutionRun.isRateLimited(err))

  test("the built-in GCP central mirror is a default fallback"):
    val mirrors = ResolutionRun.fallbackMirrorsFor(Map.empty)
    assert(mirrors.size == 1, mirrors.toString)
    val central = MavenRepository("https://repo1.maven.org/maven2")
    val replaced = Mirror.replace(Seq(central), mirrors)
    val root = replaced.head match
      case m: MavenRepository => m.root
      case other              => other.toString
    assert(
      root == "https://maven-central.storage-download.googleapis.com/maven2",
      replaced.toString
    )

  test("coursier.fallback.gcp=false disables the built-in mirror"):
    assert(ResolutionRun.fallbackMirrorsFor(Map("coursier.fallback.gcp" -> "false")).isEmpty)

  test("coursier.fallback-mirrors adds extra fallback specs"):
    val mirrors = ResolutionRun.fallbackMirrorsFor(
      Map(
        "coursier.fallback.gcp" -> "false",
        "coursier.fallback-mirrors" -> "maven:https://mirror.example.com/maven2=https://repo1.maven.org/maven2"
      )
    )
    assert(mirrors.size == 1, mirrors.toString)

  test("an invalid fallback spec is rejected"):
    intercept[IllegalArgumentException] {
      ResolutionRun.fallbackMirrorsFor(Map("coursier.fallback-mirrors" -> "not-a-mirror"))
    }

  test("fallback URL mappings map central to GCP"):
    val mappings = ResolutionRun.fallbackUrlMappingsFor(Map.empty)
    assert(
      mappings.contains(
        (
          "https://repo1.maven.org/maven2",
          "https://maven-central.storage-download.googleapis.com/maven2"
        )
      )
    )

  test("artifact URLs are rewritten to the fallback mirror"):
    val mappings = Seq(
      (
        "https://repo1.maven.org/maven2",
        "https://maven-central.storage-download.googleapis.com/maven2"
      )
    )
    assert(
      ArtifactsRun.rewriteUrl(
        "https://repo1.maven.org/maven2/org/slf4j/slf4j-api/2.0.9/slf4j-api-2.0.9.jar",
        mappings
      ) == "https://maven-central.storage-download.googleapis.com/maven2/org/slf4j/slf4j-api/2.0.9/slf4j-api-2.0.9.jar"
    )
    assert(
      ArtifactsRun.rewriteUrl("https://other.example.com/maven2/x.jar", mappings) ==
        "https://other.example.com/maven2/x.jar"
    )

  test("a 429 artifact download is rate-limited"):
    import coursier.cache.ArtifactError
    import coursier.error.FetchError
    import coursier.util.Artifact
    val art =
      Artifact("https://repo1.maven.org/maven2/x.jar", Map.empty, Map.empty, false, false, None)
    val err = FetchError.DownloadingArtifacts(
      Seq(
        (
          art,
          new ArtifactError.RetryableHttpError("https://repo1.maven.org/maven2/x.jar", 429)
        )
      )
    )
    assert(ArtifactsRun.isRateLimitedFetch(err))

  test("a 429 from a repository falls back to the configured mirror"):
    import com.sun.net.httpserver.HttpServer
    import java.net.InetSocketAddress
    import lmcoursier.{ CoursierConfiguration, CoursierDependencyResolution, TestKit }
    import sbt.librarymanagement.{ UpdateConfiguration, UnresolvedWarningConfiguration }
    import sbt.librarymanagement.syntax.*
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    val hits = new java.util.concurrent.atomic.AtomicInteger(0)
    server.createContext(
      "/",
      exchange =>
        hits.incrementAndGet()
        exchange.sendResponseHeaders(429, -1)
        exchange.close()
    )
    server.start()
    val port = server.getAddress.getPort
    val local = s"http://127.0.0.1:$port/repo1"
    val gcp = "https://maven-central.storage-download.googleapis.com/maven2"
    System.setProperty("coursier.fallback.gcp", "false")
    System.setProperty("coursier.fallback-mirrors", s"maven:$gcp=$local")
    // let the raw 429 surface quickly instead of coursier's per-host throttle backoff
    val fastFail = Map(
      "coursier.retry-throttle-initial-delay" -> "1ms",
      "coursier.retry-throttle-max-delay" -> "1ms",
      "coursier.http-retry-backoff-initial-delay" -> "1ms",
      "coursier.http-retry-backoff-max-delay" -> "1ms",
      "coursier.exception-retry-backoff-initial-delay" -> "1ms",
      "coursier.exception-retry-backoff-max-delay" -> "1ms",
      "coursier.exception-retry" -> "1"
    )
    fastFail.foreach((k, v) => System.setProperty(k, v))
    IO.withTemporaryDirectory: cacheDir =>
      try
        val resolver =
          sbt.librarymanagement.MavenRepository("local429", local).withAllowInsecureProtocol(true)
        val engine = CoursierDependencyResolution(
          CoursierConfiguration().withResolvers(Vector(resolver)).withCache(Some(cacheDir))
        )
        val m = TestKit.module(
          engine,
          "org.example" % "fallback-test" % "0.1.0",
          Vector("org.slf4j" % "slf4j-api" % "2.0.9"),
          None,
          true
        )
        engine.update(m, UpdateConfiguration(), UnresolvedWarningConfiguration(), TestKit.log) match
          case Right(_) => assert(hits.get() > 0, "the rate-limited repository was never tried")
          case Left(w)  => fail(s"fallback did not recover from 429: ${w.resolveException}")
      finally
        server.stop(0)
        System.clearProperty("coursier.fallback.gcp")
        System.clearProperty("coursier.fallback-mirrors")
        fastFail.keys.foreach(System.clearProperty)
end ResolutionRunSpec
