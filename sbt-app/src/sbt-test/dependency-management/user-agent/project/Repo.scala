import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import java.net.InetSocketAddress
import java.util.concurrent.{ ConcurrentHashMap, ConcurrentLinkedQueue }

/** A local Maven repository recording the method and User-Agent of each request. */
object Repo:
  val requests = new ConcurrentLinkedQueue[(String, String)]
  private val files = new ConcurrentHashMap[String, Array[Byte]]

  lazy val server: HttpServer =
    val s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    s.createContext(
      "/",
      (exchange: HttpExchange) =>
        val method = exchange.getRequestMethod
        val path = exchange.getRequestURI.getPath
        requests.add(method -> String.valueOf(exchange.getRequestHeaders.getFirst("User-Agent")))
        method match
          case "PUT" =>
            files.put(path, exchange.getRequestBody.readAllBytes())
            exchange.sendResponseHeaders(201, -1)
          case _ =>
            Option(files.get(path)) match
              case Some(content) if method == "GET" =>
                exchange.sendResponseHeaders(200, content.length.toLong)
                exchange.getResponseBody.write(content)
              case Some(_) => exchange.sendResponseHeaders(200, -1)
              case None    => exchange.sendResponseHeaders(404, -1)
        exchange.close()
    )
    s.start()
    s

  def url: String = s"http://127.0.0.1:${server.getAddress.getPort}/"
