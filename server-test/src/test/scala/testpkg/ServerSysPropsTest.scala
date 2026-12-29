/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package testpkg

import java.io.{ File, IOException, InputStream, OutputStream, PrintStream }
import java.nio.channels.FileChannel
import java.nio.file.{ Files, Path, StandardOpenOption }
import java.util.concurrent.TimeoutException
import scala.collection.mutable
import scala.concurrent.duration._

import sbt.internal.client.NetworkClient
import sbt.internal.util.Util
import sbt.io.IO
import sbt.io.syntax._
import sbt.{ ForkOptions, OutputStrategy, RunFromSourceMain }

import org.scalatest.Assertion
import org.scalatest.funsuite.AnyFunSuite

/**
 * The thin client can only pass `-D` options and resolution environment to a server it starts
 * itself, so a server that is already running has to be restarted for them to take effect.
 */
class ServerSysPropsTest extends AnyFunSuite {
  private val testDirectory = "client"
  private val sysPropsEnv = "SBT_SERVER_SYS_PROPS"
  private val sysPropsPortfileEnv = "SBT_SERVER_SYS_PROPS_PORTFILE"

  private val serverTestBase: File = {
    val p0 = new File(".").getAbsoluteFile / "server-test" / "src" / "server-test"
    val p1 = new File(".").getAbsoluteFile / "src" / "server-test"
    if (p0.exists) p0 else p1
  }

  private def portfile(buildDir: File): File =
    buildDir / "project" / "target" / "active.json"

  /** A script that stands in for the sbt script and never brings a server up. */
  private def deadScript(): String = {
    val f = Files.createTempFile("dead-sbt", ".sh")
    IO.write(f.toFile, "#!/usr/bin/env bash\necho dead-server >&2\nexit 1\n")
    Util.ignoreResult(f.toFile.setExecutable(true))
    f.toFile.deleteOnExit()
    f.toString
  }

  /** Blocks until the server wrote its connection file, or gave up trying. */
  private def waitForPortfile(pf: File, isAlive: => Boolean): Unit = {
    def portfileIsEmpty(): Boolean =
      try IO.read(pf).isEmpty
      catch { case _: IOException => true }
    val deadline = 2.minutes.fromNow
    while (portfileIsEmpty() && !deadline.isOverdue() && isAlive) Thread.sleep(10)
    if (deadline.isOverdue())
      throw new TimeoutException(s"${pf.getAbsolutePath} was not created within 2 minutes")
    if (!isAlive) sys.error("Server unexpectedly terminated.")
  }

  /**
   * Forks a server with the environment a client sets when it starts one. `optionsFor` is
   * the build the recorded options claim to belong to, which is this one unless a test says
   * otherwise, since the server only trusts options that name its own connection file.
   */
  private def withServer(
      sysProps: Seq[String],
      optionsFor: Option[File] = None,
      env: Map[String, String] = Map.empty
  )(f: (File, scala.sys.process.Process) => Assertion): Unit = {
    val base: Path = Files.createTempDirectory("sbt-sysprops")
    val buildDir = base.toFile / testDirectory
    IO.copyDirectory(serverTestBase / testDirectory, buildDir)

    val classpath = TestProperties.classpath.split(File.pathSeparator).map(new File(_))
    val process = RunFromSourceMain.fork(
      ForkOptions()
        .withOutputStrategy(OutputStrategy.StdoutOutput)
        .withRunJVMOptions(
          Vector(
            "-Djline.terminal=none",
            "-Dsbt.io.virtual=false",
            "-Dsbt.banner=false",
          )
        )
        .withEnvVars(
          Map(
            sysPropsEnv -> NetworkClient.recordedSysProps(sysProps, env),
            sysPropsPortfileEnv -> portfile(optionsFor.getOrElse(buildDir)).getCanonicalPath,
          )
        ),
      buildDir,
      TestProperties.scalaVersion,
      TestProperties.version,
      classpath.toSeq
    )

    try {
      waitForPortfile(portfile(buildDir), process.isAlive())
      f(buildDir, process)
      ()
    } finally {
      if (process.isAlive()) process.destroy()
      IO.delete(base.toFile)
    }
  }

  private class CachingOutputStream extends OutputStream {
    private val bytes = new mutable.ArrayBuffer[Byte]
    override def write(i: Int): Unit = { bytes += i.toByte; () }
    def text: String = new String(bytes.toArray, "UTF-8")
  }

  /** Runs the thin client, returning its exit code and everything it logged. */
  private def client(baseDirectory: File, args: String*): (Int, String) =
    clientWithEnv(baseDirectory, Map.empty, args: _*)

  private def clientWithEnv(
      baseDirectory: File,
      env: Map[String, String],
      args: String*
  ): (Int, String) = {
    val cos = new CachingOutputStream
    val out = new PrintStream(cos, true)
    try {
      val code = NetworkClient.client(
        baseDirectory,
        args.toArray,
        new InputStream { override def read(): Int = -1 },
        out,
        out,
        false,
        env
      )
      (code, cos.text)
    } finally {
      // the client sets every -D option it parses on its own JVM, which here is the test JVM
      args.foreach { a =>
        if (a.startsWith("-D")) System.clearProperty(a.drop(2).takeWhile(_ != '='))
      }
    }
  }

  private def exited(process: scala.sys.process.Process): Boolean = {
    val deadline = System.nanoTime + 60L * 1000000000L
    while (process.isAlive() && System.nanoTime < deadline) Thread.sleep(50)
    !process.isAlive()
  }

  test("the server records the -D options it was started with, without their values") {
    withServer(Seq("-Dmy.prop=hunter2")) { (buildDir, _) =>
      val recorded = IO.read(portfile(buildDir))
      assert(recorded.contains(""""sysProps":["my.prop="""), recorded)
      assert(recorded.contains(""""sysPropsRecorded":true"""), recorded)
      assert(!recorded.contains("hunter2"), recorded)
    }
  }

  test("a client passing the same -D options keeps the running server") {
    withServer(Seq("-Dmy.prop=first")) { (buildDir, process) =>
      val (code, log) = client(buildDir, "-Dmy.prop=first", "willSucceed")
      assert(code == 0, log)
      assert(process.isAlive(), s"the server was restarted even though nothing changed: $log")
    }
  }

  test("a completion query keeps the running server") {
    withServer(Seq("-Dmy.prop=first")) { (buildDir, process) =>
      // completion args never carry the user's -D options, so they say nothing about
      // the server and pressing tab must not take it down
      val out = new PrintStream(new CachingOutputStream, true)
      NetworkClient.complete(
        buildDir,
        Array("--completions=sbtn comp"),
        false,
        new InputStream { override def read(): Int = -1 },
        out
      )
      assert(process.isAlive(), "a completion query shut the server down")
    }
  }

  test("options inherited from another build are not recorded") {
    // an sbt server passes its environment on to every sbt it starts itself
    val otherBuild = Files.createTempDirectory("sbt-other-build").toFile
    withServer(Seq("-Dmy.prop=first"), optionsFor = Some(otherBuild)) { (buildDir, _) =>
      val recorded = IO.read(portfile(buildDir))
      assert(recorded.contains(""""sysProps":[]"""), recorded)
      assert(recorded.contains(""""sysPropsRecorded":false"""), recorded)
    }
  }

  test("a server no client started keeps the options it has") {
    // an editor's server, or one from sbt --server, records nothing, and it may well have
    // been started with the very options this client carries
    val otherBuild = Files.createTempDirectory("sbt-other-build").toFile
    withServer(Seq("-Dmy.prop=first"), optionsFor = Some(otherBuild)) { (buildDir, process) =>
      val (code, log) = client(buildDir, "-Dmy.prop=first", "willSucceed")
      assert(code == 0, log)
      assert(process.isAlive(), s"a server the client never started was shut down: $log")
      assert(log.contains("started by something other than the thin client"), log)
      assert(log.contains("added: my.prop"), log)
    }
  }

  test("a -D option written after the command keeps the running server") {
    withServer(Seq("-Dmy.prop=first")) { (buildDir, process) =>
      // sbt parses it as part of the command, so the server is not missing anything
      val (_, log) = client(buildDir, "compile", "-Dmy.prop=second")
      assert(!log.contains("restarting it"), log)
      assert(process.isAlive(), s"the server was restarted over a command argument: $log")
    }
  }

  test("a -D option written after the command doesn't hide the ones before it") {
    withServer(Seq("-Dmy.prop=first")) { (buildDir, process) =>
      // everything after the first command is a command argument, so a trailing option
      // must not take the leading ones out of the comparison (sbt/sbt#9682)
      val (_, log) = client(
        buildDir,
        s"--sbt-script=${deadScript()}",
        "-Dmy.prop=second",
        "compile",
        "-Dother.prop=x"
      )
      assert(log.contains("restarting it"), log)
      assert(exited(process), s"the server kept running with the options of an older client: $log")
    }
  }

  test("a bare exit keeps the running server") {
    withServer(Seq("-Dmy.prop=first")) { (buildDir, process) =>
      // there is nothing to run, so a fresh server would be started only to say goodbye
      val (code, log) = client(buildDir, "-Dmy.prop=second", "exit")
      assert(code == 0, log)
      assert(process.isAlive(), s"the server was restarted for an exit: $log")
    }
  }

  test("a client passing changed -D options restarts the server") {
    withServer(Seq("-Dmy.prop=first")) { (buildDir, process) =>
      // the client stops the running server and then fails to start a new one,
      // because the script it would start it with is a dead end
      val (_, log) =
        client(buildDir, s"--sbt-script=${deadScript()}", "-Dmy.prop=second", "compile")
      assert(log.contains("restarting it"), log)
      assert(exited(process), s"the server kept running with the options of an older client: $log")
    }
  }

  test("a client passing -D options restarts a server that recorded none") {
    // a server without any recorded options is running without them, so it is missing
    // the ones this client carries
    withServer(Nil) { (buildDir, process) =>
      val (_, log) =
        client(buildDir, s"--sbt-script=${deadScript()}", "-Dmy.prop=first", "compile")
      assert(log.contains("restarting it"), log)
      assert(exited(process), s"the server kept running without the options it was passed: $log")
    }
  }

  test("a restart lets go of the lock it takes") {
    withServer(Seq("-Dmy.prop=first")) { (buildDir, process) =>
      // a lock left behind would make every later client wait out the restart timeout
      val (_, log) =
        client(buildDir, s"--sbt-script=${deadScript()}", "-Dmy.prop=second", "compile")
      assert(exited(process), log)
      val lockfile = buildDir / "project" / "target" / "active.json.lock"
      assert(lockfile.exists, s"the restart took no lock: $log")
      val channel = FileChannel.open(lockfile.toPath, StandardOpenOption.WRITE)
      try assert(channel.tryLock() != null, "the client kept the restart lock")
      finally channel.close()
    }
  }

  test("a client that matches the running server takes no lock") {
    withServer(Seq("-Dmy.prop=first")) { (buildDir, _) =>
      val (code, log) = client(buildDir, "-Dmy.prop=first", "willSucceed")
      assert(code == 0, log)
      val lockfile = buildDir / "project" / "target" / "active.json.lock"
      assert(!lockfile.exists, s"a matching client locked the connection file: $log")
    }
  }

  test("a client that drops a -D option restarts the server") {
    withServer(Seq("-Dmy.prop=first")) { (buildDir, process) =>
      val (_, log) = client(buildDir, s"--sbt-script=${deadScript()}", "compile")
      assert(log.contains("restarting it"), log)
      assert(exited(process), s"the server kept running with the options of an older client: $log")
    }
  }

  test("sbt.server.autorestart=false keeps the running server and says what it is missing") {
    withServer(Seq("-Dmy.prop=first")) { (buildDir, process) =>
      try {
        val (code, log) =
          client(buildDir, "-Dsbt.server.autorestart=false", "-Dmy.prop=second", "willSucceed")
        assert(code == 0, log)
        assert(process.isAlive(), s"the server was restarted with autorestart turned off: $log")
        assert(log.contains("cannot pick up"), log)
        assert(log.contains("changed: my.prop"), log)
      } finally Util.ignoreResult(System.clearProperty("sbt.server.autorestart"))
    }
  }

  test("sbt.server.autostart=false keeps the running server and says what it is missing") {
    withServer(Seq("-Dmy.prop=first")) { (buildDir, process) =>
      try {
        val (code, log) =
          client(buildDir, "-Dsbt.server.autostart=false", "-Dmy.prop=second", "willSucceed")
        assert(code == 0, log)
        assert(process.isAlive(), s"the server was restarted with autostart turned off: $log")
        assert(log.contains("cannot pick up"), log)
        assert(log.contains("changed: my.prop"), log)
      } finally Util.ignoreResult(System.clearProperty("sbt.server.autostart"))
    }
  }

  test("what a client is missing doesn't include the values") {
    withServer(Seq("-Dmy.prop=hunter2")) { (buildDir, process) =>
      try {
        val (_, log) =
          client(buildDir, "-Dsbt.server.autorestart=false", "-Dmy.prop=hunter3", "willSucceed")
        assert(process.isAlive(), log)
        assert(!log.contains("hunter2") && !log.contains("hunter3"), log)
      } finally Util.ignoreResult(System.clearProperty("sbt.server.autorestart"))
    }
  }

  test("the server records coursier env without its value") {
    withServer(Nil, env = Map("COURSIER_MIRRORS" -> "/secret/m.properties")) { (buildDir, _) =>
      val recorded = IO.read(portfile(buildDir))
      assert(recorded.contains("env:COURSIER_MIRRORS="), recorded)
      assert(!recorded.contains("/secret/m.properties"), recorded)
    }
  }

  test("matching coursier mirror env keeps the running server") {
    withServer(Nil, env = Map("COURSIER_MIRRORS" -> "/m.properties")) { (buildDir, process) =>
      val (code, log) =
        clientWithEnv(buildDir, Map("COURSIER_MIRRORS" -> "/m.properties"), "willSucceed")
      assert(code == 0, log)
      assert(process.isAlive(), s"the server was restarted over unchanged env: $log")
    }
  }

  test("a client that drops coursier mirror env restarts the server") {
    withServer(Nil, env = Map("COURSIER_MIRRORS" -> "/m.properties")) { (buildDir, process) =>
      val (_, log) = client(buildDir, s"--sbt-script=${deadScript()}", "compile")
      assert(log.contains("restarting it"), log)
      assert(log.contains("dropped: env:COURSIER_MIRRORS"), log)
      assert(exited(process), s"the server kept running with the env of an older client: $log")
    }
  }

  test("a client carrying coursier mirror env warns about a server it never started") {
    val otherBuild = Files.createTempDirectory("sbt-other-build").toFile
    withServer(Nil, optionsFor = Some(otherBuild)) { (buildDir, process) =>
      val (code, log) =
        clientWithEnv(buildDir, Map("COURSIER_MIRRORS" -> "/m.properties"), "willSucceed")
      assert(code == 0, log)
      assert(process.isAlive(), s"a server the client never started was shut down: $log")
      assert(log.contains("started by something other than the thin client"), log)
      assert(log.contains("added: env:COURSIER_MIRRORS"), log)
    }
  }
}
