/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.protocol

import java.io.{ IOException, OutputStream }
import java.net.{
  InetAddress,
  ServerSocket,
  Socket,
  StandardProtocolFamily,
  UnixDomainSocketAddress
}
import java.nio.ByteBuffer
import java.nio.channels.{ Channels, ServerSocketChannel }
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{ LinkedBlockingQueue, TimeUnit }
import java.util.concurrent.atomic.AtomicBoolean
import scala.util.{ Try, Using }
import sbt.internal.protocol.*
import sbt.io.IO
import sjsonnew.BasicJsonProtocol.given
import sjsonnew.support.scalajson.unsafe.Converter
import verify.BasicTestSuite
import JsonRpcWriteTestSupport.*

/**
 * Checks concurrent session sends, replies and close over loopback sockets with gated writes.
 */
object ServerSessionWriteSpec extends BasicTestSuite:
  private val command = ExecCommand("~marker", "watch")
  private val request = Serialization.serializeCommandAsJsonMessage(command)
  private val params = Map("text" -> "λ😀")
  private val json = Converter.toJson(params).get
  private val note = JsonRpcNotificationMessage("2.0", "example", Some(json))
  private val response = JsonRpcResponseMessage("2.0", "other", Some(json), None)

  // Every public send method shares one private write path, so one pair represents them all.
  test("concurrent sends on one session keep their frames intact"):
    withConnection: (client, peer) =>
      Using.resource(new ServerSessionImpl(client)): session =>
        contend(client.output)(session.sendCommand(command).get)(
          session.sendJsonRpcNotification("example", params).get
        )
        assertFrames(peer, note)

  test("a read-thread reply cannot split an in-flight command"):
    withConnection: (client, peer) =>
      val replies = new LinkedBlockingQueue[Try[Unit]]
      val replying = new LinkedBlockingQueue[Thread]

      Using.resource(new ServerSessionImpl(client):
        override protected def onRequest(msg: JsonRpcRequestMessage): Unit =
          replying.put(Thread.currentThread())
          replies.put(sendJsonRpcResponse(msg.id, params))): session =>
        Using.resource(new Task(session.sendCommand(command).get)): writer =>
          try
            await(client.output.paused)

            // Make the session reader send a reply while the command frame is paused.
            JsonRpcWriter.write(
              peer.getOutputStream,
              "{\"jsonrpc\":\"2.0\",\"id\":\"other\",\"method\":\"terminal-query\"}"
            )

            val thread = replying.poll(10, TimeUnit.SECONDS)
            assert(thread != null, "Read thread did not receive the terminal query")
            awaitContender(thread, writer.thread, !replies.isEmpty)
          finally client.output.resume()

        assertFrames(peer, response)

        val sent = replies.poll(10, TimeUnit.SECONDS)
        assert(sent != null, "Read-thread reply did not complete")
        sent.get

  test("close does not wait for a sender holding frame ownership"):
    withConnection: (client, _) =>
      val session = new ServerSessionImpl(client)
      val result = new LinkedBlockingQueue[Try[Unit]]

      Using.resource(new Task(result.put(session.sendCommand(command)))): _ =>
        try
          await(client.output.paused)

          Using.resource(new Task(session.close()))(_ => ())
          assert(client.isClosed)
        finally
          client.output.resume()
          session.close()

      val sent = result.poll(10, TimeUnit.SECONDS)
      assert(
        sent != null && sent.failed.toOption.exists(_.isInstanceOf[IOException]),
        s"Write after closure: $sent"
      )

  // The peer reads one byte and stops, so a payload larger than the socket buffer must block halfway.
  test("an interrupted send closes the connection instead of corrupting the next frame"):
    IO.withTemporaryDirectory: dir =>
      val path = dir.toPath.resolve("json.sock")
      Using.resource(ServerSocketChannel.open(StandardProtocolFamily.UNIX)): server =>
        server.bind(UnixDomainSocketAddress.of(path))
        Using.resource(new ServerSessionImpl(ClientSocket.unixSocket(path))): session =>
          Using.resource(server.accept()): peer =>
            val result = new LinkedBlockingQueue[Try[Unit]]
            val large = "\"" + "a" * 4000000 + "\""

            Using.resource(
              new Task(result.add(session.sendJsonRpcNotificationRaw("large", large)))
            ): sender =>
              assert(peer.read(ByteBuffer.allocate(1)) == 1)
              sender.thread.interrupt()

              val sent = result.poll(10, TimeUnit.SECONDS)
              assert(sent != null && sent.isFailure, s"Interrupted send: $sent")

            // Nothing may follow the partial frame: the peer still expects the rest of its body.
            Using.resource(new Task(assert(session.sendCommand(command).isFailure)))(_ => ())
            val rest = Channels.newInputStream(peer).readAllBytes()
            assert(rest.length < large.length)
            assert(!new String(rest, UTF_8).contains("~marker"))

  private def parsed(bytes: Seq[Byte]): JsonRpcMessage =
    Serialization.deserializeJsonMessage(bytes).fold(error => sys.error(error), identity)

  private def assertFrames(peer: Socket, expected: JsonRpcMessage): Unit =
    val input = peer.getInputStream
    val running = new AtomicBoolean(true)
    assert(JsonRpcReader.readAsString(input, running) == request + "\r\n")
    assert(parsed(JsonRpcReader.read(input, running, None)) == expected)

  private def withConnection(f: (PausedSocket, Socket) => Unit): Unit =
    Using
      .Manager: use =>
        val server = use(new ServerSocket(0, 1, InetAddress.getLoopbackAddress))
        server.setSoTimeout(10000)

        val client = use(new PausedSocket(server.getLocalPort))
        val peer = use(server.accept())
        peer.setSoTimeout(10000)

        try f(client, peer)
        finally client.output.resume()
      .get

  /**
   * Keeps real socket I/O while gating a command body so a concurrent send can be observed.
   */
  private final class PausedSocket(port: Int) extends Socket(InetAddress.getLoopbackAddress, port):
    val output = new PausedOutput(super.getOutputStream, request.getBytes(UTF_8))

    override def getOutputStream: OutputStream = output
  end PausedSocket
end ServerSessionWriteSpec
