val myLocalResolverName = "my-tmp-local"

val myLocalResolver = Resolver.file(myLocalResolverName, file("tmp"))(using Resolver.defaultIvyPatterns)

val common = Def.settings(
  scalaVersion := "2.13.18"
)

val a1 = project
  .settings(
    common,
    otherResolvers += myLocalResolver,
    organization := "com.example",
    name := "a1",
    version := "0.1.0-SNAPSHOT",
    publishLocalConfiguration := publishLocalConfiguration.value.withResolverName(myLocalResolverName)
  )

val a2 = project
  .settings(
    common,
    resolvers += myLocalResolver,
    libraryDependencies += ("com.example" %% "a1" % "0.1.0-SNAPSHOT").withSources(),
  )
