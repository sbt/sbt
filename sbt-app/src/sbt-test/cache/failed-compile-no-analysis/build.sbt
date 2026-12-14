Global / localCacheDirectory := baseDirectory.value / "diskcache"

lazy val failedCompileNoAnalysis = project
  .in(file("."))
  .settings(
    scalaVersion := "3.9.0",
    TaskKey[Unit]("deleteAnalysis") := Def.uncached {
      IO.delete((Compile / compileAnalysisFile).value)
    },
    TaskKey[Unit]("checkClasses") := Def.uncached {
      val classes = ((Compile / classDirectory).value ** "*.class").get()
      assert(classes.nonEmpty, s"no class files under ${(Compile / classDirectory).value}")
    },
  )
