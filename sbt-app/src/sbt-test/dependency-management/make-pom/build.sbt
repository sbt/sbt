import scala.xml._

lazy val root = (project in file(".")).settings(
  readPom := Def.uncached {
    val vf = makePom.value
    val converter = fileConverter.value
    XML.loadFile(converter.toPath(vf).toFile)
  },
  description := "pom.xml test description",
  homepage := Some(uri("https://example.com/pom_test_url")),
  TaskKey[Unit]("checkPom") := checkPom.value,
  TaskKey[Unit]("checkExtra") := checkExtra.value,
  TaskKey[Unit]("checkExclusions") := checkExclusions.value,
  TaskKey[Unit]("checkVersionPlusMapping") := checkVersionPlusMapping.value,
  TaskKey[Unit]("checkAPIURL") := checkAPIURL.value,
  TaskKey[Unit]("checkReleaseNotesURL") := checkReleaseNotesURL.value,
  resolvers += Resolver.sonatypeRepo("snapshots"),
  apiURL := Some(uri("https://www.scala-sbt.org/1.x/api/")),
  releaseNotesURL := Some(uri("https://github.com/sbt/sbt/releases")),
  makePomConfiguration := {
    val p = makePomConfiguration.value
    p.withExtra(<extra-tag/>)
  },
  excludeDependencies += "com.example" %% "project-excluded",
  libraryDependencies += ("com.google.code.findbugs" % "jsr305" % "1.3.+")
    .exclude("com.example" % "jsr305-excluded")
)

val readPom = TaskKey[Elem]("read-pom")

val fakeName = "fake"
val fakeURL = "http://example.org"
val fakeRepo = fakeName at fakeURL
def extraTagName = "extra-tag"

def checkProject(pom: Elem) =
  if (pom.label != "project") sys.error("Top level element was not 'project': " + pom.label)

def withRepositories[T](pomXML: Elem)(f: NodeSeq => T) = {
  val repositoriesElement = pomXML \ "repositories"
  if (repositoriesElement.size == 1) f(repositoriesElement)
  else sys.error("'repositories' element not found in generated pom")
}

lazy val checkExtra = readPom.map: pomXML =>
  checkProject(pomXML)
  val extra = pomXML \ extraTagName
  if (extra.isEmpty) sys.error("'" + extraTagName + "' not found in generated pom.xml.") else ()

lazy val checkVersionPlusMapping = readPom.map: pomXml =>
  var found = false
  for {
    dep <- pomXml \ "dependencies" \ "dependency"
    if (dep \ "artifactId").text == "jsr305"
    // TODO - Ignore space here.
    if (dep \ "version").text != "[1.3,1.4)"
  } sys.error(s"Found dependency with invalid maven version: $dep")
  ()

lazy val checkExclusions = Def.task:
  val pom = readPom.value
  val scalaBinary = scalaBinaryVersion.value
  val projectExclusion = "com.example" -> s"project-excluded_$scalaBinary"
  val dependencyExclusion = "com.example" -> "jsr305-excluded"
  val dependencies = pom \ "dependencies" \ "dependency"
  assert(dependencies.size > 1)
  assert(dependencies.exists(dep => (dep \ "artifactId").text == "jsr305"))
  dependencies.foreach: dep =>
    val artifactId = (dep \ "artifactId").text
    val actual = (dep \ "exclusions" \ "exclusion").map: exclusion =>
      (exclusion \ "groupId").text -> (exclusion \ "artifactId").text
    val expected =
      if artifactId == "jsr305" then Set(projectExclusion, dependencyExclusion)
      else Set(projectExclusion)
    assert(actual.toSet == expected, s"Expected $expected on $artifactId, got $actual")

lazy val checkAPIURL = readPom.map: pomXml =>
  val notes = pomXml \ "properties" \ "info.apiURL"
  if (notes.isEmpty) sys.error("'apiURL' not found in generated pom.xml.")
  else ()

lazy val checkReleaseNotesURL = readPom.map: pomXml =>
  val notes = pomXml \ "properties" \ "info.releaseNotesUrl"
  if (notes.isEmpty) sys.error("'releaseNotesUrl' not found in generated pom.xml.")
  else ()

lazy val checkPom = Def.task {
  val pomXML = readPom.value
  checkProject(pomXML)
  val urlFromPom = (pomXML \ "url").text
  assert(urlFromPom == "https://example.com/pom_test_url", s"Expected homepage url, got: $urlFromPom")
  val descriptionFromPom = (pomXML \ "description").text
  assert(descriptionFromPom == "pom.xml test description", s"Expected description, got: $descriptionFromPom")
  val ivyRepositories = fullResolvers.value
  withRepositories(pomXML) { repositoriesElement =>
    val repositories = repositoriesElement \ "repository"
    val writtenRepositories = repositories.map(read).distinct
    val mavenStyleRepositories = (ivyRepositories.collect {
      case x: MavenRepository
          if (x.name != "public") && (x.name != "jcenter") && !(x.root.startsWith("file:")) =>
        normalize(x)
    }).distinct

    lazy val explain =
      (("Written:" +: writtenRepositories) ++ ("Declared:" +: mavenStyleRepositories)).mkString(
        "\n\t"
      )

    if (writtenRepositories != mavenStyleRepositories)
      sys.error("Written repositories did not match declared repositories.\n\t" + explain)
    else
      ()
  }
}

def read(repository: xml.Node): MavenRepository =
  (repository \ "name").text at normalize((repository \ "url").text)

def normalize(url: String): String = {
  val base = uri(url).normalize.toString
  if (base.endsWith("/")) base else s"$base/"
}

def normalize(repo: MavenRepository): MavenRepository =
  MavenRepository(repo.name, normalize(repo.root))
