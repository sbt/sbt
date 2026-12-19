ThisBuild / scalaVersion := "3.9.0"

def munitProject(id: String, forked: Boolean) =
  Project(id, file(id)).settings(
    Test / fork := forked,
    libraryDependencies += "org.scalameta" %% "munit" % "1.0.4" % Test,
  )

lazy val a = munitProject("a", forked = true)
lazy val b = munitProject("b", forked = true)
lazy val c = munitProject("c", forked = false)

lazy val check = taskKey[Unit]("")

check := Def.uncached {
  def loaders(frameworks: Map[TestFramework, sbt.testing.Framework]) =
    frameworks.values.map(_.getClass.getClassLoader).toSet
  val forkedA = loaders((a / Test / loadedTestFrameworks).value)
  val forkedB = loaders((b / Test / loadedTestFrameworks).value)
  val inProcess = loaders((c / Test / loadedTestFrameworks).value)
  assert(forkedA.size == 1, s"one framework loader expected: $forkedA")
  assert(forkedA == forkedB, s"forked projects should share a loader: $forkedA, $forkedB")
  assert(forkedA != inProcess, s"tests in process should use the test loader: $inProcess")
}
