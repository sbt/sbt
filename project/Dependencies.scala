import sbt.*
import Keys.*

object Dependencies:
  // WARNING: Please Scala update versions in PluginCross.scala too
  val scala3 = "3.9.0"
  val scala212 = "2.12.21"
  val baseScalaVersion = scala3
  def nightlyVersion: Option[String] =
    sys.env.get("BUILD_VERSION") orElse sys.props.get("sbt.build.version")

  // sbt modules
  val ioVersion = nightlyVersion.getOrElse("1.13.6")
  val zincVersion = nightlyVersion.getOrElse("2.1.1")

  private val sbtIO = "org.scala-sbt" %% "io" % ioVersion

  val launcherVersion = "1.7.1"
  val launcherInterface = "org.scala-sbt" % "launcher-interface" % launcherVersion
  val rawLauncher = "org.scala-sbt" % "launcher" % launcherVersion
  val testInterface = "org.scala-sbt" % "test-interface" % "1.0"
  val ipcSocket = "org.scala-sbt.ipcsocket" % "ipcsocket" % "1.8.1"

  private val compilerInterface = "org.scala-sbt" % "compiler-interface" % zincVersion
  private val compilerClasspath = "org.scala-sbt" %% "zinc-classpath" % zincVersion
  private val compilerApiInfo = "org.scala-sbt" %% "zinc-apiinfo" % zincVersion
  private val zinc = "org.scala-sbt" %% "zinc" % zincVersion
  private val zincCompileCore = "org.scala-sbt" %% "zinc-compile-core" % zincVersion

  def getSbtModulePath(key: String) =
    val localProps = new java.util.Properties()
    IO.load(localProps, file("project/local.properties"))
    val path = Option(localProps.getProperty(key)).orElse(sys.props.get(key))
    path.foreach(f => println(s"Using $key=$f"))
    path

  lazy val sbtIoPath = getSbtModulePath("sbtio.path")
  lazy val sbtZincPath = getSbtModulePath("sbtzinc.path")

  def addSbtModule(
      path: Option[String],
      projectName: String,
      moduleId: ModuleID,
      c: Option[Configuration] = None // scruff: ignore(no_default_param)
  ) = (p: Project) =>
    val m0 = moduleId.withConfigurations(c.map(_.name))
    val m = m0
    path match
      case Some(f) =>
        p.dependsOn(ClasspathDependency(ProjectRef(file(f), projectName), c.map(_.name)))
      case None => p.settings(libraryDependencies += m, dependencyOverrides += m)

  def addSbtIO = addSbtModule(sbtIoPath, "io", sbtIO)
  def addSbtIOForTest = addSbtModule(sbtIoPath, "io", sbtIO, Some(Test))

  def addSbtCompilerInterface = addSbtModule(sbtZincPath, "compilerInterface", compilerInterface)
  def addSbtCompilerClasspath = addSbtModule(sbtZincPath, "zincClasspath", compilerClasspath)
  def addSbtCompilerApiInfo = addSbtModule(sbtZincPath, "zincApiInfo", compilerApiInfo)
  def addSbtZinc = addSbtModule(sbtZincPath, "zinc", zinc)
  def addSbtZincCompileCore = addSbtModule(sbtZincPath, "zincCompileCore", zincCompileCore)

  lazy val sjsonNewVersion = "0.15.1"
  def sjsonNew(n: String) = Def.setting(
    "com.eed3si9n" %% n % sjsonNewVersion
  ) // contrabandSjsonNewVersion.value
  val sjsonNewScalaJson = sjsonNew("sjson-new-scalajson")
  val sjsonNewMurmurhash = sjsonNew("sjson-new-murmurhash")
  val sjsonNewCore = sjsonNew("sjson-new-core")

  // JLine 3 version must be coordinated together with JAnsi version
  // and the JLine 2 fork version, which uses the same JAnsi
  val jline =
    "org.scala-sbt.jline" % "jline" % "2.14.7-sbt-9a88bc413e2b34a4580c001c654d1a7f4f65bf18"
  val jline3Version = "3.30.17"
  val jline3Terminal = "org.jline" % "jline-terminal" % jline3Version
  val jline3JNI = "org.jline" % "jline-terminal-jni" % jline3Version
  val jline3Native = "org.jline" % "jline-native" % jline3Version
  val jline3Reader = "org.jline" % "jline-reader" % jline3Version
  val jline3Builtins = "org.jline" % "jline-builtins" % jline3Version
  val scalatest = Seq(
    "scalatest-diagrams",
    "scalatest-flatspec",
    "scalatest-freespec",
    "scalatest-funspec",
    "scalatest-funsuite",
    "scalatest-propspec",
    "scalatest-shouldmatchers",
  ).map(
    "org.scalatest" %% _ % "3.2.20" % Test
  )
  val scalacheck = "org.scalacheck" %% "scalacheck" % "1.19.0"
  val junit = "junit" % "junit" % "4.13.2"
  val junitInterface = "com.github.sbt" % "junit-interface" % "0.13.3"
  val scalaVerify = "com.eed3si9n.verify" %% "verify" % "1.0.0"
  val templateResolverApi = "org.scala-sbt" % "template-resolver" % "0.1"
  val slf4jNop = "org.slf4j" % "slf4j-nop" % "1.7.36"
  val remoteapis =
    "com.eed3si9n.remoteapis.shaded" % "shaded-remoteapis-java" % "2.3.0-M1-9fe80facbdb38084ca18c5a75e1905f77ed0fa82"
  val gson = "org.scala-sbt.gson" % "shaded-gson" % "2.13.1"

  val scalaCompiler = "org.scala-lang" %% "scala3-compiler" % scala3
  val scala3Library = "org.scala-lang" %% "scala3-library" % scala3

  val scalaXml = "org.scala-lang.modules" %% "scala-xml" % "2.5.0"
  val scalaParsers = "org.scala-lang.modules" %% "scala-parser-combinators" % "2.5.0"
  val scalaPar = "org.scala-lang.modules" %% "scala-parallel-collections" % "1.3.0"
  val scalaCollectionCompat = "org.scala-lang.modules" %% "scala-collection-compat" % "2.14.0"

  val caffeine = "com.github.ben-manes.caffeine" % "caffeine" % "3.2.4"
  val blake3 = "pt.kcry" %% "blake3" % "3.1.2"
  val zeroAllocationHashing = "net.openhft" % "zero-allocation-hashing" % "0.16"

  val hedgehog = "qa.hedgehog" %% "hedgehog-sbt" % "0.15.1"

  // lm dependencies
  val jsch = ("com.github.mwiede" % "jsch" % "0.2.23").intransitive()
  val sshdSftp = "org.apache.sshd" % "sshd-sftp" % "2.15.0"
  val sshdScp = "org.apache.sshd" % "sshd-scp" % "2.15.0"
  val gigahorseApacheHttp = "com.eed3si9n" %% "gigahorse-apache-http" % "0.9.8"

  // lm-coursier dependencies
  val dataclassScalafixVersion = "0.3.0"
  val coursierVersion = "2.1.27"

  val coursier = "io.get-coursier" %% "coursier" % coursierVersion

  // lm-coursier/src/main/java/lmcoursier/internal/jniutils/LmNativeApi.java is copied from
  // windows-jni-utils-lmcoursier in coursier/jni-utils at this tag, which must match the
  // windows-jni-utils version pulled by coursier.
  val jniUtilsVersion = "0.5.0"

  val asm = "org.ow2.asm" % "asm" % "9.11.1" % Test
end Dependencies
