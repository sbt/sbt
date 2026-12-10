Global / localCacheDirectory := baseDirectory.value / "diskcache"

val munit = "org.scalameta" %% "munit" % "1.0.4" % Test
val junit = "com.novocode" % "junit-interface" % "0.11" % Test

lazy val scala3Forked = project
  .settings(
    scalaVersion := "3.9.0",
    libraryDependencies ++= Seq(munit, junit),
    Test / fork := true,
    Test / testLoader := Def.uncached(
      sys.error("Test / testLoader must not be evaluated for forked-only tests")
    ),
  )

lazy val mixedGrouping = project
  .settings(
    scalaVersion := "3.9.0",
    libraryDependencies += munit,
    Test / fork := true,
    Test / testGrouping := Def.uncached {
      val tests = (Test / definedTests).value
      Seq(Tests.Group("in-process-override", tests, Tests.InProcess))
    },
  )

lazy val root = (project in file(".")).aggregate(scala3Forked, mixedGrouping)
