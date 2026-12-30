package lmcoursier.internal

import coursier.CoursierEnv
import coursier.core.{ Module, ModuleName, Organization, Repository, Resolution }
import coursier.error.ResolutionError.CantDownloadModule
import coursier.maven.SbtMavenRepository
import coursier.params.Mirror
import coursier.util.EnvValues
import coursier.version.VersionConstraint
import sbt.io.IO
import sbt.librarymanagement.{ MavenRepository, Resolver }
import sbt.util.Logger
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

  private def sbtRepository(resolver: Resolver): Repository =
    Resolvers
      .repository(resolver, Map.empty, Logger.Null, None, Nil)
      .getOrElse(sys.error(s"Can't convert $resolver"))

  private def roots(repositories: Seq[Repository]): Seq[String] =
    repositories.collect:
      case m: SbtMavenRepository => m.root

  private val gcsRoot = "https://maven-central.storage-download.googleapis.com/maven2"
  private val centralRoot = "https://repo1.maven.org/maven2"

  test("the preferred Maven Central mirror is tried before Maven Central"):
    val central = sbtRepository(Resolver.DefaultMavenRepository)
    val other = sbtRepository(MavenRepository("other", "https://repo.example.com/maven2/"))
    val mirrors = CoursierEnv.preferredCentralMirrors(EnvValues(Some("gcs"), None))
    val repositories = Mirror.replace(Seq(central, other), mirrors)
    assert(roots(repositories) == Seq(gcsRoot, centralRoot, "https://repo.example.com/maven2"))
    assert(repositories.drop(1) == Seq(central, other))

  test("default mirrors include the preferred Maven Central mirror after the other mirrors"):
    withMirrorOfAll: dir =>
      def defaults(mavenSettings: EnvValues) =
        ResolutionRun.mirrorsFrom(
          EnvValues(Some(new File(dir, "mirror.properties").getAbsolutePath), None),
          unset,
          EnvValues(Some(new File(dir, "config.json").getAbsolutePath), None),
          EnvValues(Some(dir.getAbsolutePath), None),
          mavenSettings,
          unset,
          unset,
          EnvValues(Some("gcs"), None)
        )
      val central = Seq(sbtRepository(Resolver.DefaultMavenRepository))
      assert(roots(Mirror.replace(central, defaults(unset))) == Seq(gcsRoot, centralRoot))
      val settings = EnvValues(Some(new File(dir, "settings.xml").getAbsolutePath), None)
      assert(
        roots(Mirror.replace(central, defaults(settings))) ==
          Seq("https://nexus.example.com/repository/maven-public")
      )
end ResolutionRunSpec
