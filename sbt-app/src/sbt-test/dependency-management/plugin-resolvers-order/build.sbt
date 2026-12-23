lazy val checkBuildOrder = taskKey[Unit]("")
lazy val checkDefaultOrder = taskKey[Unit]("")
lazy val checkSbtResolversFirst = taskKey[Unit]("")
lazy val checkNoSbtResolvers = taskKey[Unit]("")
lazy val checkExternalResolverOverride = taskKey[Unit]("")
lazy val checkSbtResolverOverride = taskKey[Unit]("")

def names(resolvers: Seq[Resolver]): Seq[String] =
  resolvers.map(_.name).filterNot(Set("inter-project", "local-publish"))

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
    checkBuildOrder := Def.uncached {
      val actual = names(fullResolvers.value)
      assert(actual == Seq("local", "google", "maven-central"), actual)
    },
    checkDefaultOrder := Def.uncached {
      val actual = names(fullResolvers.value)
      assert(actual == Seq("local", "public"), actual)
    },
    checkSbtResolversFirst := Def.uncached {
      val actual = names(fullResolvers.value)
      assert(actual == Seq("public", "local"), actual)
    },
    checkNoSbtResolvers := Def.uncached {
      val actual = names(fullResolvers.value)
      assert(actual == Seq("local"), actual)
    },
    checkExternalResolverOverride := Def.uncached {
      val actual = names(fullResolvers.value)
      assert(actual == Seq("public", "local"), actual)
    },
    checkSbtResolverOverride := Def.uncached {
      val actual = names(fullResolvers.value)
      assert(actual == Seq("company", "local"), actual)
    },
  )
