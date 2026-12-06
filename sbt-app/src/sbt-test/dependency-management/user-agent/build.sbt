import scala.jdk.CollectionConverters.*

ThisBuild / csrCacheDirectory := (ThisBuild / baseDirectory).value / "coursier-cache"
ThisBuild / organization := "com.example"
ThisBuild / version := "1.0.0"
ThisBuild / scalaVersion := "3.9.0"

def localRepo = ("local-repo" at Repo.url).withAllowInsecureProtocol(true)

lazy val a = project
  .settings(
    publishTo := Some(localRepo),
    Compile / packageDoc / publishArtifact := false,
    Compile / packageSrc / publishArtifact := false,
  )

lazy val b = project
  .settings(
    resolvers += localRepo,
    libraryDependencies += organization.value %% "a" % version.value,
  )

val sbtMajorMinor = settingKey[String]("")
ThisBuild / sbtMajorMinor := {
  val Some((major, minor)) = CrossVersion.partialVersion(sbtVersion.value): @unchecked
  s"$major.$minor"
}

def userAgents(methods: Set[String]): List[String] =
  Repo.requests.asScala.toList.collect { case (m, ua) if methods(m) => ua }

val checkPublish = taskKey[Unit]("checks the User-Agent sent when publishing")
checkPublish := Def.uncached {
  val expected = s"sbt/${sbtMajorMinor.value} (+https://www.scala-sbt.org/)"
  val received = userAgents(Set("PUT", "HEAD"))
  assert(received.nonEmpty, "the repository received no PUT or HEAD request")
  assert(received.forall(_ == expected), s"expected $expected, got ${received.distinct}")
}

val checkUpdate = taskKey[Unit]("checks the User-Agent sent when resolving")
checkUpdate := Def.uncached {
  val expected = "Coursier/2.1 (+https://github.com/coursier) " +
    s"sbt/${sbtMajorMinor.value} (+https://www.scala-sbt.org/)"
  val received = userAgents(Set("GET"))
  assert(received.nonEmpty, "the repository received no GET request")
  assert(received.forall(_ == expected), s"expected $expected, got ${received.distinct}")
}
