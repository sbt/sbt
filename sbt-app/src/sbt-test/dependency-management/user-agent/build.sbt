import scala.collection.JavaConverters._

lazy val check = taskKey[Unit]("checks the User-Agent sent to the repository")

ThisBuild / csrCacheDirectory := (ThisBuild / baseDirectory).value / "coursier-cache"

lazy val root = (project in file("."))
  .settings(
    autoScalaLibrary := false,
    managedScalaInstance := false,
    crossPaths := false,
    externalResolvers := Seq(("local-repo" at Repo.url).withAllowInsecureProtocol(true)),
    libraryDependencies += "org.example" % "dep" % "1.0",
    check := {
      val sbtMajorMinor = CrossVersion.partialVersion(sbtVersion.value) match {
        case Some((major, minor)) => s"$major.$minor"
        case _                    => sys.error(s"unexpected sbt version ${sbtVersion.value}")
      }
      val expected =
        s"Coursier/2.1 (+https://github.com/coursier) sbt/$sbtMajorMinor (+https://www.scala-sbt.org/)"
      val userAgents = Repo.userAgents.asScala.toList
      assert(userAgents.nonEmpty, "the repository received no request")
      assert(
        userAgents.forall(_ == expected),
        s"expected User-Agent $expected, got ${userAgents.distinct.mkString(", ")}"
      )
    }
  )
