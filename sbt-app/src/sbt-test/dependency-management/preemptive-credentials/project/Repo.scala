import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.util.Base64

object Repo:
  private val user = "test-user"
  private val password = "test-password"
  val expectedAuthorization =
    "Basic " + Base64.getEncoder.encodeToString(s"$user:$password".getBytes(StandardCharsets.UTF_8))
  private val requestsFile = Path.of("target", "auth-requests.txt")

  private val redirectRequestsFile = Path.of("target", "redirect-requests.txt")
  private val jarContent = Array[Byte](1, 2, 3)

  lazy val server: HttpServer =
    val s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    s.createContext(
      "/redirected/",
      (exchange: HttpExchange) =>
        val authorization = Option(exchange.getRequestHeaders.getFirst("Authorization"))
        Files.createDirectories(redirectRequestsFile.getParent)
        Files.writeString(
          redirectRequestsFile,
          authorization.fold("<anonymous>")(_ => "<authenticated>") + "\n",
          java.nio.file.StandardOpenOption.CREATE,
          java.nio.file.StandardOpenOption.APPEND
        )
        exchange.sendResponseHeaders(200, jarContent.length.toLong)
        exchange.getResponseBody.write(jarContent)
        exchange.close()
    )
    s.createContext(
      "/",
      (exchange: HttpExchange) =>
        val authorization = Option(exchange.getRequestHeaders.getFirst("Authorization"))
        val path = exchange.getRequestURI.getPath
        Files.createDirectories(requestsFile.getParent)
        Files.writeString(
          requestsFile,
          authorization.getOrElse("<anonymous>") + "\n",
          java.nio.file.StandardOpenOption.CREATE,
          java.nio.file.StandardOpenOption.APPEND
        )
        if authorization.contains(expectedAuthorization) && path.endsWith(".jar") then
          exchange.getResponseHeaders.add(
            "Location",
            s"http://localhost:${s.getAddress.getPort}/redirected$path"
          )
          exchange.sendResponseHeaders(302, -1)
        else if authorization.contains(expectedAuthorization) then
          val checksum = path.endsWith(".sha1")
          val contentPath = if checksum then path.stripSuffix(".sha1") else path
          val segments = contentPath.stripPrefix("/").split("/")
          val group = segments.dropRight(3).mkString(".")
          val artifact = segments(segments.length - 3)
          val version = segments(segments.length - 2)
          val artifactContent =
            if contentPath.endsWith(".pom") then
              s"""<project><modelVersion>4.0.0</modelVersion><groupId>$group</groupId><artifactId>$artifact</artifactId><version>$version</version></project>"""
                .getBytes(StandardCharsets.UTF_8)
            else jarContent
          val content =
            if checksum then
              val hash = java.security.MessageDigest
                .getInstance("SHA-1")
                .digest(artifactContent)
              (java.util.HexFormat.of().formatHex(hash) + "\n").getBytes(StandardCharsets.UTF_8)
            else artifactContent
          exchange.sendResponseHeaders(200, content.length.toLong)
          exchange.getResponseBody.write(content)
        else exchange.sendResponseHeaders(if authorization.isDefined then 403 else 404, -1)
        exchange.close()
    )
    s.start()
    s

  def url: String = s"http://127.0.0.1:${server.getAddress.getPort}/"

  def resetRequests(): Unit =
    Files.createDirectories(requestsFile.getParent)
    Files.deleteIfExists(requestsFile)
    Files.deleteIfExists(redirectRequestsFile)

  private def received: List[String] =
    if Files.exists(requestsFile) then Files.readAllLines(requestsFile).toArray.toList.map(_.toString)
    else Nil

  def anonymousRequests(): Unit =
    val received = this.received
    assert(received.nonEmpty, "the repository received no requests")
    assert(received.forall(_ == "<anonymous>"), s"expected anonymous requests, received $received")

  def authenticatedRequests(): Unit =
    val received = this.received
    assert(received.nonEmpty, "the repository received no requests")
    assert(
      received.forall(_ == expectedAuthorization),
      s"expected preemptive Authorization on every request, received $received"
    )

    assert(Files.exists(redirectRequestsFile), "the redirect destination received no requests")
    val redirected = Files.readAllLines(redirectRequestsFile)
    assert(
      !redirected.isEmpty && redirected.stream().allMatch(_ == "<anonymous>"),
      s"expected anonymous requests at the redirect destination, received $redirected"
    )
