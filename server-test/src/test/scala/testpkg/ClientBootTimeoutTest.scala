/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package testpkg

import java.io.{ File, InputStream }
import java.net.{ StandardProtocolFamily, UnixDomainSocketAddress }
import java.nio.channels.{ Channels, SelectionKey, Selector, ServerSocketChannel }
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ Files, Path }
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.*
import scala.util.Using
import sbt.internal.BootServerSocket
import sbt.internal.client.NetworkClient
import sbt.internal.util.Util
import sbt.internal.util.hashing.Hashing
import sbt.io.IO

/** Fork the client so each test can set SBT_CLIENT_CONNECT_TIMEOUT. */
object ClientBootTimeoutMain:
  def main(args: Array[String]): Unit =
    val Array(base, script) = args
    val code = NetworkClient.client(
      new File(base),
      Array(s"--sbt-script=$script", "willSucceed"),
      InputStream.nullInputStream(),
      System.out,
      System.err,
      false
    )
    System.exit(code)
end ClientBootTimeoutMain

class ClientBootTimeoutTest extends AbstractServerTest:
  override val testDirectory: String = "client"

  private def runClient(script: String, timeout: Int)(
      duringBoot: (Path, Process) => Unit
  ): (Int, String, String) =
    IO.withTemporaryDirectory: dir =>
      val base = dir.toPath.toRealPath()
      Files.writeString(base.resolve("build.sbt"), "lazy val root = (project in file(\".\"))\n")
      val launcher = base.resolve(if Util.isWindows then "sbt.bat" else "sbt.sh")
      if Util.isWindows then
        Files.writeString(launcher, "@echo off\r\n" + script.replace("\n", "\r\n") + "\r\n")
      else
        Files.writeString(launcher, "#!/bin/sh\n" + script + "\n")
        launcher.toFile.setExecutable(true)
      val out = base.resolve("out.log")
      val err = base.resolve("err.log")
      val javaBin =
        Path.of(sys.props("java.home"), "bin", if Util.isWindows then "java.exe" else "java")
      val testClasses = Path.of(getClass.getProtectionDomain.getCodeSource.getLocation.toURI)
      val pb = new ProcessBuilder(
        javaBin.toString,
        "-cp",
        TestProperties.classpath + File.pathSeparator + testClasses,
        "testpkg.ClientBootTimeoutMain",
        base.toString,
        launcher.toString
      )
      pb.environment().put("SBT_CLIENT_CONNECT_TIMEOUT", timeout.toString)
      val client = pb.redirectOutput(out.toFile).redirectError(err.toFile).start()
      try
        duringBoot(base, client)
        assert(client.waitFor(30, TimeUnit.SECONDS), "client is still hanging after 30 seconds")
        (client.exitValue, Files.readString(out), Files.readString(err))
      finally
        if client.isAlive then
          client.descendants().forEach(_.destroyForcibly())
          client.destroyForcibly()
  end runClient

  test("a forked server that never starts fails within the connect timeout"):
    val waitForInput = if Util.isWindows then "set /p line=" else "read line"
    val script = s"echo fake-server-wedged >&2\n$waitForInput"
    val (code, _, err) = runClient(script, 3)((_, _) => ())
    assert(code == 1)
    assert(err.contains("did not start within 3 seconds"), err)
    assert(err.contains("fake-server-wedged"), err)

  test("a launcher that fails before opening the boot socket reports stderr without timing out"):
    val exit = if Util.isWindows then "exit /b 1" else "exit 1"
    val (code, out, err) = runClient(s"echo failed-early >&2\n$exit", 10)((_, _) => ())
    assert(code == 1)
    assert(out.contains("failed to connect to server"), out)
    assert(err.contains("failed-early"), err)
    assert(!err.contains("did not start within"), err)

  private def sharedBoot(succeed: Boolean): (Int, String, String) =
    val script =
      if Util.isWindows then """echo ready > ready
                               |:wait
                               |ping.exe -n 2 127.0.0.1 >nul
                               |if exist ready goto wait
                               |exit /b 1""".stripMargin
      else
        val exit = if succeed then 2 else 1
        s"touch ready\nwhile [ -f ready ]; do sleep 0.05; done\nexit $exit"
    runClient(script, 10): (base, client) =>
      val ready = base.resolve("ready")
      assert(waitUntil(10.seconds)(Files.exists(ready)))
      val launcher = client
        .children()
        .filter(p => !Util.isWindows || Path.of(p.info.command.orElse("")).endsWith("cmd.exe"))
        .findFirst()
        .orElseThrow()
      val target = Files.createDirectories(base.resolve("project/target"))
      val bytes = target.toString.getBytes(UTF_8)
      val hash = Hashing.farmNaHash64.hash(bytes, 0, bytes.length)
      val socket = Path.of(BootServerSocket.socketLocation(base, hash))
      Files.createDirectories(socket.getParent)
      try
        Using
          .Manager: use =>
            val server = use(ServerSocketChannel.open(StandardProtocolFamily.UNIX))
            server.bind(UnixDomainSocketAddress.of(socket))
            server.configureBlocking(false)
            val selector = use(Selector.open())
            server.register(selector, SelectionKey.OP_ACCEPT)
            assert(selector.select(10000) > 0, "client never connected to the boot socket")
            val peer = use(server.accept())
            Channels.newOutputStream(peer).write("boot diagnostic\n".getBytes(UTF_8))
            assert(
              waitUntil(5.seconds)(
                Files.readString(base.resolve("out.log")).contains("boot diagnostic")
              )
            )
            Files.delete(ready)
            assert(waitUntil(5.seconds)(!launcher.isAlive))
            if succeed then
              Files.copy(
                testPath.resolve("project/target/active.json"),
                target.resolve("active.json")
              )
          .get
      finally
        Files.deleteIfExists(ready)
        if launcher.isAlive then launcher.destroyForcibly()
        Files.deleteIfExists(socket)
        Files.deleteIfExists(socket.getParent)
      end try
  end sharedBoot

  test("the client follows another starting server after its own launcher exits"):
    val (code, out, err) = sharedBoot(succeed = true)
    assert(code == 0, out + err)

  test("a failed shared boot reports the diagnostic without timing out"):
    val (code, out, err) = sharedBoot(succeed = false)
    assert(code == 1)
    assert(out.contains("boot diagnostic"), out)
    assert(out.contains("failed to connect to server"), out)
    assert(!err.contains("did not start within"), err)
end ClientBootTimeoutTest
