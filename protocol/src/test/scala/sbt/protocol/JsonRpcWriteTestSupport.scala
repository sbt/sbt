/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.protocol

import java.io.OutputStream
import java.lang.management.ManagementFactory
import java.util.Arrays
import java.util.concurrent.{ CountDownLatch, FutureTask, TimeUnit }
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.duration.*
import scala.util.Using

/**
 * Forces frame-write races using output gates, monitor-owner observations and bounded workers.
 */
private[protocol] object JsonRpcWriteTestSupport:
  def await(latch: CountDownLatch): Unit =
    assert(latch.await(10, TimeUnit.SECONDS), "Writer did not reach its gate")

  /** Observe contention with the writer or completion before releasing the first frame. */
  def awaitContender(thread: Thread, owner: Thread, done: => Boolean): Unit =
    // Match by name because reading a thread ID portably needs different APIs before and after JDK 19.
    def blockedByWriter: Boolean =
      ManagementFactory.getThreadMXBean
        .dumpAllThreads(false, false)
        .exists: info =>
          info.getThreadName == thread.getName && info.getThreadState == Thread.State.BLOCKED &&
            info.getLockOwnerName == owner.getName

    val deadline = 10.seconds.fromNow
    while !done && !blockedByWriter && deadline.hasTimeLeft() do Thread.`yield`()
    assert(done || blockedByWriter, s"Contender state: ${thread.getState}")

  /**
   * Runs a competing send on its own thread; bounded joins surface worker failures and leaks.
   */
  final class Task(action: => Unit) extends AutoCloseable:
    private val result = new FutureTask[Unit](() => action)
    val thread = new Thread(result)
    thread.setDaemon(true)
    thread.start()

    def awaitContender(owner: Thread): Unit =
      JsonRpcWriteTestSupport.awaitContender(thread, owner, result.isDone)

    override def close(): Unit =
      try result.get(10, TimeUnit.SECONDS)
      finally
        thread.interrupt()
        thread.join(10000)
        assert(!thread.isAlive, "Writer thread did not stop")
  end Task

  /**
   * Pauses one matching array write outside the delegate's lock to expose split frames.
   */
  final class PausedOutput(delegate: OutputStream, pauseAfter: Array[Byte]) extends OutputStream:
    val paused = new CountDownLatch(1)
    private val released = new CountDownLatch(1)
    private val armed = new AtomicBoolean(true)

    def resume(): Unit = released.countDown()

    override def write(value: Int): Unit = delegate.write(value)

    override def write(bytes: Array[Byte], offset: Int, length: Int): Unit =
      delegate.write(bytes, offset, length)

      if Arrays.equals(Arrays.copyOfRange(bytes, offset, offset + length), pauseAfter) &&
        armed.compareAndSet(true, false)
      then
        paused.countDown()
        await(released)

    override def flush(): Unit = delegate.flush()

    override def close(): Unit = delegate.close()
  end PausedOutput

  def contend(out: PausedOutput)(first: => Unit)(second: => Unit): Unit =
    Using.resource(new Task(first)): writer =>
      try
        await(out.paused)

        // Observe the competing sender before allowing the first frame to finish.
        Using.resource(new Task(second)): contender =>
          try contender.awaitContender(writer.thread)
          finally out.resume()
      finally out.resume()
end JsonRpcWriteTestSupport
