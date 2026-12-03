/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal.sona

import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import gigahorse.support.apachehttp.Gigahorse
import org.scalatest.flatspec.AnyFlatSpec

import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.Await
import scala.concurrent.duration.*

class SonaUserAgentTest extends AnyFlatSpec {
  "SonaClient" should "send the given User-Agent" in {
    val received = new AtomicReference[String]
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (exchange: HttpExchange) => {
        received.set(exchange.getRequestHeaders.getFirst("User-Agent"))
        exchange.sendResponseHeaders(200, -1)
        exchange.close()
      }
    )
    server.start()
    val http = Gigahorse.http(Gigahorse.config)
    try {
      val userAgent = "sbt/1.13 (+https://www.scala-sbt.org/)"
      val transform = OAuthClient("user", "token").andThen(SonaClient.withUserAgent(userAgent))
      val req = transform(Gigahorse.url(s"http://127.0.0.1:${server.getAddress.getPort}/"))
      Await.result(http.run(req, Gigahorse.asString), 30.seconds)
      assert(received.get == userAgent)
    } finally {
      http.close()
      server.stop(0)
    }
  }
}
