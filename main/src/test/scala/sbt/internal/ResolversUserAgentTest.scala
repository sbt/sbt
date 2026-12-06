/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package internal

import java.io.ByteArrayOutputStream
import java.net.{ InetSocketAddress, URI }
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.{ ZipEntry, ZipOutputStream }
import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import hedgehog.*
import hedgehog.runner.*
import _root_.sbt.Resolvers
import _root_.sbt.io.IO

object ResolversUserAgentTest extends Properties:
  private val userAgent = "sbt/2.1 (+https://www.scala-sbt.org/)"

  override def tests: List[Test] = List(
    example("remote build archives are downloaded with the sbt User-Agent", sendsUserAgent),
  )

  private def zip: Array[Byte] =
    val bytes = new ByteArrayOutputStream
    val out = new ZipOutputStream(bytes)
    out.putNextEntry(new ZipEntry("build.sbt"))
    out.write("name := \"remote\"".getBytes("UTF-8"))
    out.closeEntry()
    out.close()
    bytes.toByteArray

  def sendsUserAgent: Result =
    val content = zip
    val received = new AtomicReference[String]
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (exchange: HttpExchange) =>
        received.set(exchange.getRequestHeaders.getFirst("User-Agent"))
        exchange.sendResponseHeaders(200, content.length.toLong)
        exchange.getResponseBody.write(content)
        exchange.close()
    )
    server.start()
    try
      IO.withTemporaryDirectory: dir =>
        val url = URI(s"http://127.0.0.1:${server.getAddress.getPort}/build.zip").toURL
        val files = Resolvers.unzipURL(url, dir, userAgent)
        Result
          .assert(files.map(_.getName) == Set("build.sbt"))
          .log(s"unexpected files $files")
          .and(Result.assert(received.get == userAgent).log(s"got User-Agent ${received.get}"))
    finally server.stop(0)
  end sendsUserAgent
end ResolversUserAgentTest
