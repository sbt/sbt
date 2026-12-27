import java.io.File

// I added lm-coursier/scala-cli-config.
// It sets scala-cli.config to a fixture containing a dead mirror, verifies that the config file is active,
// then runs update with a dependency. It succeeds because Scala CLI mirrors are disabled.
Global / onLoad := (Global / onLoad).value.andThen { state =>
  sys.props.update("scala-cli.config", new File("scala-cli-config.json").getAbsolutePath)
  state
}

lazy val checkScalaCliConfig = taskKey[Unit]("")

checkScalaCliConfig :=
  assert(sys.props.get("scala-cli.config").exists(path => new File(path).isFile))

scalaVersion := "2.13.18"

libraryDependencies += "org.typelevel" %% "cats-core" % "2.12.0"
