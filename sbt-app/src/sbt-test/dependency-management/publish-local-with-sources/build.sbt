val myLocalResolverName = "my-tmp-local"

val myLocalResolver = Resolver.file(myLocalResolverName, file("tmp"))(using Resolver.defaultIvyPatterns)

val a1 = project
  .settings(
    otherResolvers += myLocalResolver,
    organization := "com.example",
    name := "a1",
    version := "0.1.0-SNAPSHOT",
    publishLocalConfiguration := publishLocalConfiguration.value.withResolverName(myLocalResolverName)
  )

val a2 = project
  .settings(
    resolvers += myLocalResolver,
    libraryDependencies += ("com.example" %% "a1" % "0.1.0-SNAPSHOT").withSources().withJavadoc(),
  )

scalaVersion := "3.9.0"
