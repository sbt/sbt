/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package testpkg

import java.io.File
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ Files, Path }
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.{ Properties, Using }
import org.scalatest.funsuite.AnyFunSuite
import sbt.internal.langserver.SbtExecParams
import sbt.internal.langserver.codec.JsonProtocol.given
import sbt.io.IO
import sbt.io.syntax.*
import sbt.protocol.{ ExecsResponse, ServerSession }
import sbt.protocol.codec.JsonProtocol.given

class ConsolePromptTest extends AnyFunSuite:
  private val script = "/usr/bin/script"
  private val prompt = "sbt:proj> "

  private def startConsole(base: File, transcript: File): Process =
    val java = Path.of(sys.props("java.home"), "bin", "java").toString
    val classpath = TestProperties.classpath
    val args = Seq(
      java,
      "-Dsbt.io.virtual=true",
      "-Dsbt.color=false",
      "-Dsbt.log.format=true",
      "-Dsbt.supershell=false",
      "-Dsbt.server.autostart=true",
      "-cp",
      classpath,
      "sbt.RunFromSourceMain",
      base.toString,
      TestProperties.scalaVersion,
      TestProperties.version,
      classpath
    )
    def quote(arg: String): String = "'" + arg.replace("'", "'\"'\"'") + "'"
    val launch = args.map(quote).mkString("stty rows 24 cols 80; exec ", " ", "")
    val command =
      if Properties.isMac then Seq(script, "-q", "/dev/null", "/bin/sh", "-c", launch)
      else Seq(script, "-q", "-e", "-c", launch, "/dev/null")
    val builder =
      new ProcessBuilder(command*)
        .directory(base)
        .redirectErrorStream(true)
        .redirectOutput(transcript)
    builder.environment().put("SBT_GLOBAL_SERVER_DIR", (base / "server").toString)
    builder.environment().put("TERM", "xterm")
    builder.environment().put("SHELL", "/bin/sh")
    Seq("CI", "BUILD_NUMBER", "SBT_TERMINAL_PROPS").foreach(builder.environment().remove)
    builder.start()
  end startConsole

  test("a local console command queued behind a remote task prints its result before the prompt"):
    assume(
      (Properties.isMac || Properties.isLinux) && Files.isExecutable(Path.of(script)),
      "This test requires script to allocate a PTY on macOS or Linux"
    )
    val base = Files.createTempDirectory(Path.of("/tmp"), "sbt-console-").toFile
    val transcript = base / "console.log"
    def output: String =
      new String(Files.readAllBytes(transcript.toPath), UTF_8)
        .replaceAll("\u001b(?:\\[[0-?]*[ -/]*[@-~]|[=>])", "")
        .replaceAll("\r+\n", "\n")
    try
      IO.write(
        base / "build.sbt",
        """name := "proj"
          |lazy val gatedTask = taskKey[Unit]("Wait for the release file")
          |gatedTask := Def.uncached {
          |  streams.value.log.info("gated task started")
          |  val base = baseDirectory.value
          |  IO.touch(base / "started")
          |  val deadline = System.nanoTime + 120000000000L
          |  val release = base / "release"
          |  while !release.exists && System.nanoTime < deadline do Thread.sleep(100)
          |  assert(release.exists, "gatedTask was never released")
          |}
          |""".stripMargin
      )
      val process = startConsole(base, transcript)
      def await(timeout: FiniteDuration)(condition: => Boolean): Unit =
        val deadline = timeout.fromNow
        while !condition && process.isAlive && deadline.hasTimeLeft() do Thread.sleep(50)
        assert(condition, output)
      def send(command: String): Unit =
        process.getOutputStream.write((command + "\r").getBytes(UTF_8))
        process.getOutputStream.flush()
      try
        val portfile = base / "project" / "target" / "active.json"
        await(90.seconds)(portfile.exists && output.contains(prompt))
        Using.resource(ServerSession.connect(portfile)): session =>
          session.initialize(10.seconds, subscribeToAll = false).get
          session.sendJsonRpc(session.nextId(), "sbt/exec", SbtExecParams("gatedTask")).get
          await(30.seconds)((base / "started").exists)
          send("show name")
          await(10.seconds):
            session
              .sendJsonRpcAwaitResult[ExecsResponse](
                "sbt/execs",
                Map.empty[String, String],
                5.seconds
              )
              .get
              .execs
              .exists(e =>
                e.channelName == "console0" && e.commandLine == "show name" && e.status == "waiting"
              )
          IO.touch(base / "release")
          def afterCommand: String = output.split("show name\n", 2).lift(1).getOrElse("")
          await(10.seconds)(afterCommand.contains("[info] proj") && afterCommand.contains(prompt))
          val result = afterCommand
          assert(!result.take(result.indexOf("[info] proj")).contains(prompt), result)
          assert(result.linesIterator.sliding(2).contains(Seq("[info] proj", prompt)), result)
          send("exit")
          assert(process.waitFor(10, TimeUnit.SECONDS), output)
      finally
        process.descendants().iterator().asScala.foreach(_.destroyForcibly())
        if process.isAlive then
          process.destroyForcibly()
          process.waitFor(10, TimeUnit.SECONDS)
      end try
    finally IO.delete(base)
    end try
end ConsolePromptTest
