import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue

/** A local Maven repository recording the User-Agent of each request. */
object Repo {
  val userAgents = new ConcurrentLinkedQueue[String]

  private val pom =
    """<?xml version="1.0" encoding="UTF-8"?>
      |<project xmlns="http://maven.apache.org/POM/4.0.0">
      |  <modelVersion>4.0.0</modelVersion>
      |  <groupId>org.example</groupId>
      |  <artifactId>dep</artifactId>
      |  <version>1.0</version>
      |</project>
      |""".stripMargin.getBytes("UTF-8")
  // an empty zip file
  private val jar = Array[Byte](0x50, 0x4b, 0x05, 0x06) ++ Array.fill[Byte](18)(0)

  private def hex(algo: String, bytes: Array[Byte]): Array[Byte] =
    MessageDigest.getInstance(algo).digest(bytes).map("%02x".format(_)).mkString.getBytes("UTF-8")

  private val files: Map[String, Array[Byte]] = {
    val base = "/org/example/dep/1.0/dep-1.0"
    Seq(s"$base.pom" -> pom, s"$base.jar" -> jar).flatMap {
      case (path, content) =>
        Seq(
          path -> content,
          s"$path.sha1" -> hex("SHA-1", content),
          s"$path.md5" -> hex("MD5", content)
        )
    }.toMap
  }

  lazy val server: HttpServer = {
    val s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    s.createContext(
      "/",
      (exchange: HttpExchange) => {
        userAgents.add(String.valueOf(exchange.getRequestHeaders.getFirst("User-Agent")))
        files.get(exchange.getRequestURI.getPath) match {
          case Some(content) =>
            exchange.sendResponseHeaders(200, content.length.toLong)
            exchange.getResponseBody.write(content)
          case None =>
            exchange.sendResponseHeaders(404, -1)
        }
        exchange.close()
      }
    )
    s.start()
    s
  }

  def url: String = s"http://127.0.0.1:${server.getAddress.getPort}/"
}
