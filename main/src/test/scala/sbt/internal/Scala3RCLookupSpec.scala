/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package internal

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import hedgehog.*
import hedgehog.runner.*
import _root_.sbt.util.Logger

object Scala3RCLookupSpec extends Properties:
  private val userAgent = "sbt/2.1 (+https://www.scala-sbt.org/)"
  private val metadata =
    """<metadata><versioning><versions>
      |<version>3.7.0</version><version>3.8.0-RC1</version><version>3.8.0-RC2</version>
      |<version>3.9.0-RC1-bin-20260101-abcdef-NIGHTLY</version>
      |</versions></versioning></metadata>""".stripMargin.getBytes(StandardCharsets.UTF_8)

  override def tests: List[Test] = List(
    example("the Scala 3 RC lookup sends the sbt User-Agent", sendsUserAgent),
  )

  def sendsUserAgent: Result =
    val received = new AtomicReference[String]
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (exchange: HttpExchange) =>
        received.set(exchange.getRequestHeaders.getFirst("User-Agent"))
        exchange.sendResponseHeaders(200, metadata.length.toLong)
        exchange.getResponseBody.write(metadata)
        exchange.close()
    )
    server.start()
    try
      val url = s"http://127.0.0.1:${server.getAddress.getPort}/maven-metadata.xml"
      val version = LibraryManagement.fetchScala3RCFromMaven(url, userAgent, Logger.Null)
      Result
        .assert(version == "3.8.0-RC2")
        .log(s"unexpected version $version")
        .and(Result.assert(received.get == userAgent).log(s"got User-Agent ${received.get}"))
    finally server.stop(0)
end Scala3RCLookupSpec
