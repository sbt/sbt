package lmcoursier.internal

import coursier.CoursierEnv
import coursier.core.{ Module, ModuleName, Organization, Resolution }
import coursier.error.ResolutionError.CantDownloadModule
import coursier.util.EnvValues
import coursier.version.VersionConstraint
import sbt.io.IO
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.io.File
import java.nio.file.Files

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

  private def withDefaultScalaCliConfig(f: (File, File) => Unit): Unit =
    val pathsClass = Class.forName("coursier.paths.CoursierPaths")
    val fields = Seq("scalaCliDirectories0", "scalaConfigFile0").map { name =>
      val field = pathsClass.getDeclaredField(name)
      field.setAccessible(true)
      field -> field.get(null)
    }
    val userHome = System.getProperty("user.home")
    IO.withTemporaryDirectory: dir =>
      try
        System.setProperty("user.home", dir.getAbsolutePath)
        fields.foreach { case (field, _) => field.set(null, null) }
        val configFile = coursier.paths.CoursierPaths
          .scalaConfigFile(null, null)
          .toAbsolutePath
          .normalize()
        val originalConfig =
          if Files.exists(configFile) then Some(Files.readAllBytes(configFile)) else None
        try
          IO.createDirectory(configFile.getParent.toFile)
          f(configFile.toFile, new File(dir, "coursier"))
        finally
          originalConfig match
            case Some(contents) => Files.write(configFile, contents)
            case None           => Files.deleteIfExists(configFile)
      finally
        fields.foreach { case (field, value) => field.set(null, value) }
        if userHome == null then System.clearProperty("user.home")
        else System.setProperty("user.home", userHome)
  end withDefaultScalaCliConfig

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

  test("Coursier mirror.properties are still used"):
    IO.withTemporaryDirectory: dir =>
      val config = new File(dir, "mirror.properties")
      IO.write(
        config,
        """central.from=https://repo1.maven.org/maven2
          |central.to=https://mirror.example.com/maven
          |central.type=maven
          |""".stripMargin
      )
      val mirrors = ResolutionRun.coursierMirrors(
        EnvValues(None, Some(config.getAbsolutePath)),
        unset,
        unset
      )
      assert(mirrors.exists(_.toString.contains("mirror.example.com/maven")))

  test("Scala CLI mirrors from the default config file are ignored"):
    withDefaultScalaCliConfig: (configFile, coursierConfigDir) =>
      IO.write(configFile, """{"repositories":{"mirrors":["https://127.0.0.1:1=*"]}}""")
      val configDir = EnvValues(Some(coursierConfigDir.getAbsolutePath), None)
      assert(
        CoursierEnv
          .defaultMirrors(unset, unset, unset, configDir)
          .exists(_.toString.contains("127.0.0.1:1"))
      )
      assert(ResolutionRun.coursierMirrors(unset, unset, configDir).isEmpty)
end ResolutionRunSpec
