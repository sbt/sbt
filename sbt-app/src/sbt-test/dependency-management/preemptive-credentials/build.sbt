ThisBuild / organization := "com.example"
ThisBuild / version := "1.0.0"
ThisBuild / scalaVersion := "3.9.0"

def privateRepo = ("private" at Repo.url).withAllowInsecureProtocol(true)

lazy val noPreemptive = project.settings(
  resolvers += privateRepo,
  libraryDependencies += "com.example" % "private-no-preemptive" % "1.0",
  credentials := Seq(Credentials(baseDirectory.value.getParentFile / "no-preemptive.credentials")),
  resetRequests := Def.uncached(Repo.resetRequests()),
  checkAnonymous := Def.uncached(Repo.anonymousRequests())
)

lazy val withPreemptive = project.settings(
  resolvers += privateRepo,
  libraryDependencies += "com.example" % "private-preemptive" % "1.0",
  credentials := Seq(Credentials(baseDirectory.value.getParentFile / "preemptive.credentials")),
  resetRequests := Def.uncached(Repo.resetRequests()),
  checkPreemptive := Def.uncached(Repo.authenticatedRequests())
)

lazy val resetRequests = taskKey[Unit]("")
lazy val checkAnonymous = taskKey[Unit]("")
lazy val checkPreemptive = taskKey[Unit]("")

lazy val ambiguous = project.settings(
  resolvers += privateRepo,
  libraryDependencies += "com.example" % "private-ambiguous" % "1.0",
  credentials := {
    val directory = baseDirectory.value.getParentFile
    Seq(Credentials(directory / "preemptive.credentials"), Credentials(directory / "other-realm.credentials"))
  },
  resetRequests := Def.uncached(Repo.resetRequests()),
  checkAnonymous := Def.uncached(Repo.anonymousRequests())
)
