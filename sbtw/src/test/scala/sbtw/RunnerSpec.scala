package sbtw

import java.io.File

object RunnerSpec extends verify.BasicTestSuite:
  test("javaVersion should parse modern Java versions") {
    assert(Runner.parseJavaVersion("openjdk version \"24.0.2\" 2025-07-15") == 24)
  }

  test("javaVersion should parse legacy Java versions") {
    assert(Runner.parseJavaVersion("java version \"1.8.0_452\"") == 8)
  }

  test("javaVersion should detect the current Java runtime") {
    val executableName =
      if System.getProperty("os.name").startsWith("Windows") then "java.exe" else "java"
    val javaExecutable = new File(new File(System.getProperty("java.home"), "bin"), executableName)
    val expectedVersion = System
      .getProperty("java.specification.version")
      .stripPrefix("1.")
      .takeWhile(_.isDigit)
      .toInt
    assert(Runner.javaVersion(javaExecutable.getAbsolutePath) == expectedVersion)
  }

  test("minimumJdkVersion should require JDK 17 for sbt 2.x") {
    assert(Runner.minimumJdkVersion(Some("2.0.0-RC9")) == 17)
  }

  test("minimumJdkVersion should require JDK 17 for sbt 2.x snapshot") {
    assert(Runner.minimumJdkVersion(Some("2.0.0-SNAPSHOT")) == 17)
  }

  test("minimumJdkVersion should require JDK 8 for sbt 1.x") {
    assert(Runner.minimumJdkVersion(Some("1.10.7")) == 8)
  }

  test("minimumJdkVersion should require JDK 8 when version is absent") {
    assert(Runner.minimumJdkVersion(None) == 8)
  }

  test("minimumJdkVersion should require JDK 17 for future sbt 3.x") {
    assert(Runner.minimumJdkVersion(Some("3.0.0")) == 17)
  }
end RunnerSpec
