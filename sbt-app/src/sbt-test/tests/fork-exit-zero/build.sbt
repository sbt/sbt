// Keep test results out of the shared disk cache
Global / localCacheDirectory := baseDirectory.value / "diskcache"
ThisBuild / scalaVersion := "2.12.21"

libraryDependencies += "org.scala-sbt" % "test-interface" % "1.0"

testFrameworks := new TestFramework("build.MyFramework") :: Nil

Test / fork := true

Test / definedTests += new sbt.TestDefinition(
  "exit-zero",
  // marker fingerprint since there are no test classes
  // to be discovered by sbt:
  new sbt.testing.AnnotatedFingerprint {
    def isModule = true
    def annotationName = "my"
  },
  true,
  Array()
)
