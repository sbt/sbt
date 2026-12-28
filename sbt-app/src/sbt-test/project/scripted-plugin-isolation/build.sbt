ThisBuild / organization := "com.example.scripted-plugin-isolation"
ThisBuild / version := "0.1.0"

lazy val root = (project in file("."))
  .enablePlugins(SbtPlugin)
  .dependsOn(lib)
  .settings(
    name := "isolated-plugin",
    scriptedLaunchOpts += s"-Dplugin.version=${version.value}",
  )

lazy val lib = project

val checkIsolated = taskKey[Unit]("Assert scripted published the plugin and lib only into its own repository")
checkIsolated := {
  val org = organization.value
  val published = rootOutputDirectory.value.toFile / "scripted-repo" / org
  val modules = Option(published.list).toList.flatten
  assert(modules.exists(_.startsWith("isolated-plugin")), s"plugin missing from $published: $modules")
  assert(modules.exists(_.startsWith("lib")), s"lib missing from $published: $modules")
  val ivyHome = ivyPaths.value.ivyHome.map(file).getOrElse(Path.userHome / ".ivy2")
  val locals = (ivyHome / "local") :: sys.props.get("sbt.local_repository").map(file).toList
  locals.foreach(l => assert(!(l / org).exists, s"scripted leaked into $l"))
}
