/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package internal
package librarymanagement

import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import hedgehog.*
import hedgehog.runner.*
import lmcoursier.definitions.{ Info, Module, ModuleName, Organization, Project as CsrProject }
import _root_.sbt.io.IO
import _root_.sbt.io.syntax.*
import _root_.sbt.librarymanagement.*
import _root_.sbt.util.Logger
import scala.jdk.CollectionConverters.*

object GenericPublisherUserAgentTest extends Properties:
  private val userAgent = "sbt/2.1 (+https://www.scala-sbt.org/)"

  override def tests: List[Test] = List(
    example("release publish sends the User-Agent on HEAD and PUT", releaseSendsUserAgent),
    example("snapshot publish sends the User-Agent on GET", snapshotSendsUserAgent),
  )

  private def publish(version: String, overwrite: Boolean): List[(String, String)] =
    val received = new ConcurrentLinkedQueue[(String, String)]
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (exchange: HttpExchange) =>
        val ua = String.valueOf(exchange.getRequestHeaders.getFirst("User-Agent"))
        received.add(exchange.getRequestMethod -> ua)
        exchange.sendResponseHeaders(if exchange.getRequestMethod == "PUT" then 201 else 404, -1)
        exchange.close()
    )
    server.start()
    try
      IO.withTemporaryDirectory: dir =>
        val jar = dir / "demo.jar"
        IO.write(jar, "demo")
        val repo = MavenRepository("remote", s"http://127.0.0.1:${server.getAddress.getPort}/")
        val project = CsrProject(
          Module(Organization("com.example"), ModuleName("demo"), Map.empty),
          version,
          Nil,
          Map.empty,
          Nil,
          None,
          Nil,
          Info("", "", Nil, Nil, None),
        )
        val publisher =
          GenericPublisher(null, Vector.empty, project, Nil, Seq(repo), None, Some(userAgent))
        val artifacts = Vector[(Artifact, File)](Artifact("demo", "jar", "jar") -> jar)
        val config = PublishConfiguration(
          false,
          "dummy-deliver-pattern",
          "release",
          Vector.empty,
          "remote",
          artifacts,
          Vector("sha1"),
          UpdateLogging.Default,
          overwrite,
        )
        publisher.publish(null, config, Logger.Null)
      received.asScala.toList
    finally server.stop(0)
    end try
  end publish

  private def check(received: List[(String, String)], methods: Set[String]): Result =
    Result
      .assert(methods.subsetOf(received.map(_._1).toSet))
      .log(s"expected $methods requests, got ${received.map(_._1)}")
      .and(
        Result
          .assert(received.forall(_._2 == userAgent))
          .log(s"expected User-Agent $userAgent, got ${received.map(_._2).distinct}")
      )

  def releaseSendsUserAgent: Result =
    check(publish("1.0.0", overwrite = false), Set("HEAD", "PUT"))

  def snapshotSendsUserAgent: Result =
    check(publish("1.0.0-SNAPSHOT", overwrite = true), Set("GET", "PUT"))
end GenericPublisherUserAgentTest
