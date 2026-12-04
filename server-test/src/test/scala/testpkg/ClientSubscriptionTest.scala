/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package testpkg

import java.io.File
import java.util.concurrent.{ LinkedBlockingQueue, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }

import sbt.protocol.ClientSocket

import scala.annotation.tailrec
import scala.concurrent.duration._

object ClientSubscriptionTest extends AbstractServerTest {
  override val testDirectory: String = "client-subscription"

  test("subscribe-to-all client receives broadcast build/logMessage when command runs") { _ =>
    svr.sendJsonRpc(ClientSubscription.logMarker("own-subscribed"))
    assert(
      svr.waitForString(10.seconds)(ClientSubscription.isLogMessage("own-subscribed")),
      "subscribe-to-all client must receive broadcast build/logMessage when a command produces log output"
    )
  }

  test("subscribe-to-all client receives build/logMessage for another client's command") { _ =>
    val other = new ClientSubscription.OtherClient(svr.portfile, subscribeToAll = false)
    try {
      other.sendJsonRpc(ClientSubscription.logMarker("other-for-subscribed"))
      assert(
        svr.waitForString(10.seconds)(ClientSubscription.isLogMessage("other-for-subscribed")),
        "subscribe-to-all client must receive build/logMessage of another client's command"
      )
    } finally other.close()
  }
}

object ClientNoSubscriptionTest extends AbstractServerTest {
  override val testDirectory: String = "client-subscription"
  override def subscribeToAllForTest: Boolean = false

  test("non-subscribed client receives build/logMessage for its own command") { _ =>
    svr.sendJsonRpc(ClientSubscription.logMarker("own-not-subscribed"))
    assert(
      svr.waitForString(10.seconds)(ClientSubscription.isLogMessage("own-not-subscribed")),
      "non-subscribed client must still receive build/logMessage for its own command"
    )
  }

  test("non-subscribed client does not receive build/logMessage for another client's command") {
    _ =>
      val other = new ClientSubscription.OtherClient(svr.portfile, subscribeToAll = true)
      try {
        other.sendJsonRpc(ClientSubscription.logMarker("other-for-not-subscribed"))
        // The client that runs the command gets the log, so the command ran and logged.
        assert(
          other.waitForString(10.seconds)(
            ClientSubscription.isLogMessage("other-for-not-subscribed")
          ),
          "the client that runs the command must receive its build/logMessage"
        )
        assert(
          !svr.waitForString(3.seconds)(
            ClientSubscription.isLogMessage("other-for-not-subscribed")
          ),
          "non-subscribed client must not receive build/logMessage of another client's command"
        )
      } finally other.close()
  }
}

private object ClientSubscription {
  private val nextId = new AtomicInteger(100)

  /** An `sbt/exec` request that runs the `logMarker` task of the client-subscription build. */
  def logMarker(marker: String): String =
    s"""{ "jsonrpc": "2.0", "id": ${nextId
      .getAndIncrement()}, "method": "sbt/exec", "params": { "commandLine": "logMarker $marker" } }"""

  def isLogMessage(marker: String)(line: String): Boolean =
    line.contains(""""method":"build/logMessage"""") && line.contains(s"marker: $marker")

  /**
   * A second client that connects to the server that `svr` started.
   * It sends `initialize` with the given `subscribeToAll` and waits for the response.
   */
  final class OtherClient(portfile: File, subscribeToAll: Boolean) {
    private val socket = ClientSocket.socket(portfile)._1
    private val out = socket.getOutputStream
    private val in = socket.getInputStream
    private val lines = new LinkedBlockingQueue[String]
    private val running = new AtomicBoolean(true)
    private val readThread = new Thread(() => {
      while (running.get) {
        try lines.put(sbt.ReadJson(in, running))
        catch { case _: Exception => running.set(false) }
      }
    }, "sbt-server-test-other-client-read-thread")
    readThread.setDaemon(true)
    readThread.start()

    sendJsonRpc(
      s"""{ "jsonrpc": "2.0", "id": 1, "method": "initialize", "params": { "initializationOptions": { "skipAnalysis": true, "subscribeToAll": $subscribeToAll } } }"""
    )
    require(
      waitForString(10.seconds)(_.contains(""""capabilities":{""")),
      "the other client did not get the initialize response"
    )

    def sendJsonRpc(message: String): Unit = {
      val body = message.getBytes("UTF-8")
      out.write(s"Content-Length: ${body.length}\r\n\r\n".getBytes("UTF-8"))
      out.write(body)
      out.flush()
    }

    def waitForString(duration: FiniteDuration)(f: String => Boolean): Boolean = {
      val deadline = duration.fromNow
      @tailrec def impl(): Boolean =
        lines.poll(deadline.timeLeft.toMillis, TimeUnit.MILLISECONDS) match {
          case null => false
          case s    => if (!f(s) && !deadline.isOverdue) impl() else !deadline.isOverdue()
        }
      impl()
    }

    // The read thread is a daemon thread. A read on a Unix domain socket cannot be
    // interrupted, so the thread ends when the server shuts down.
    def close(): Unit = {
      running.set(false)
      socket.close()
    }
  }
}
