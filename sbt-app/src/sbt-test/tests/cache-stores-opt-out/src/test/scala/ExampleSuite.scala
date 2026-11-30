class ExampleSuite extends munit.FunSuite:
  test("example"):
    val n = new java.io.File("target/runs").listFiles match
      case null => 0
      case fs   => fs.length
    java.nio.file.Files.createDirectories(java.nio.file.Paths.get("target/runs"))
    java.nio.file.Files.createFile(java.nio.file.Paths.get(s"target/runs/run-${n + 1}"))
