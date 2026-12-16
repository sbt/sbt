lazy val checkPluginResolversExcluded = taskKey[Unit]("")
lazy val checkPluginResolversIncluded = taskKey[Unit]("")

def resolverNames(resolvers: Seq[Resolver]): Seq[String] =
  resolvers.map(_.name).filterNot(_ == "inter-project")

lazy val root = (project in file("."))
  .settings(
    externalResolvers := Seq.empty,
    checkPluginResolversExcluded := Def.uncached {
      val actual = resolverNames(fullResolvers.value)
      assert(!actual.contains("public"), actual)
    },
    checkPluginResolversIncluded := Def.uncached {
      val actual = resolverNames(fullResolvers.value)
      assert(actual.contains("public"), actual)
    },
  )
