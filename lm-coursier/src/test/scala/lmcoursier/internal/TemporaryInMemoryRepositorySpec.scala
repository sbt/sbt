package lmcoursier.internal

import com.sun.net.httpserver.{ HttpExchange, HttpHandler, HttpServer }
import coursier.cache.FileCache
import coursier.util.Task
import verify.*

import java.net.{ InetSocketAddress, URI }
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

object TemporaryInMemoryRepositorySpec extends BasicTestSuite:
  private val userAgent =
    "Coursier/2.1 (+https://github.com/coursier) sbt/2.1 (+https://www.scala-sbt.org/)"

  private class RecordingHandler(headStatus: Int) extends HttpHandler:
    val received = new ConcurrentLinkedQueue[(String, String)]
    override def handle(exchange: HttpExchange): Unit =
      val method = exchange.getRequestMethod
      received.add(method -> String.valueOf(exchange.getRequestHeaders.getFirst("User-Agent")))
      exchange.sendResponseHeaders(if method == "HEAD" then headStatus else 200, -1)
      exchange.close()

  private def requests(headStatus: Int): List[(String, String)] =
    val handler = new RecordingHandler(headStatus)
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/", handler)
    server.start()
    try
      val uri = new URI(s"http://127.0.0.1:${server.getAddress.getPort}/dep.jar")
      val cache: FileCache[Task] = FileCache().withUserAgent(userAgent)
      assert(
        TemporaryInMemoryRepository.exists(uri, false, Some(cache.asInstanceOf[FileCache[Nothing]]))
      )
      handler.received.asScala.toList
    finally server.stop(0)

  test("the HEAD request sends the cache's User-Agent") {
    val received = requests(headStatus = 200)
    assert(received.map(_._1) == List("HEAD"))
    assert(received.forall(_._2 == userAgent))
  }

  test("the fallback GET request sends the cache's User-Agent") {
    val received = requests(headStatus = 500)
    assert(received.map(_._1) == List("HEAD", "GET"))
    assert(received.forall(_._2 == userAgent))
  }

end TemporaryInMemoryRepositorySpec
