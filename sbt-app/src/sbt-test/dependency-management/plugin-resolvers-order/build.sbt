lazy val checkBuildOrder = taskKey[Unit]("")
lazy val checkDefaultOrder = taskKey[Unit]("")
lazy val checkSbtResolversFirst = taskKey[Unit]("")
lazy val checkNoSbtResolvers = taskKey[Unit]("")

def names(resolvers: Seq[Resolver]): Seq[String] =
  resolvers.map(_.name).filterNot(_ == "inter-project")

lazy val root = (project in file("."))
  .settings(
    sbtPlugin := true,
    // the default depends on whether sbt is a snapshot
    sbtResolvers := Vector(Resolver.DefaultMavenRepository),
    externalResolvers := Vector(
      Resolver.defaultLocal,
      "google" at "https://maven-central.storage-download.googleapis.com/maven2/",
      // Maven Central again, under another name and without the trailing slash
      "maven-central" at "https://repo1.maven.org/maven2",
    ),
    checkBuildOrder := {
      val actual = names(fullResolvers.value)
      assert(actual == Seq("local", "google", "maven-central"), actual)
    },
    checkDefaultOrder := {
      val actual = names(fullResolvers.value)
      assert(actual == Seq("local", "public"), actual)
    },
    checkSbtResolversFirst := {
      val actual = names(fullResolvers.value)
      assert(actual == Seq("public", "local"), actual)
    },
    checkNoSbtResolvers := {
      val actual = names(fullResolvers.value)
      assert(actual == Seq("local"), actual)
    },
  )
