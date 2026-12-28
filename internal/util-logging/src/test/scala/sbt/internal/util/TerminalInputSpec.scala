/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal.util

import java.io.{ ByteArrayInputStream, InputStream }
import java.nio.channels.ClosedChannelException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.funsuite.AnyFunSuite

/** Forces interruption at the data/demand handoff boundaries without relying on terminal timing.
 * Each case separates caller outcomes, delivered bytes and interrupt status.
 */
class TerminalInputSpec extends AnyFunSuite {
  private def withFixture[A](body: InputTestFixture => A): A = {
    val fixture = new InputTestFixture
    try body(fixture)
    finally fixture.close()
  }

  private def empty = new ByteArrayInputStream(Array.emptyByteArray)

  // Start with no buffered byte and an already-interrupted caller. Instrument both put and offer
  // so making demand publication noninterruptible cannot silently start a source read.
  test("a pre-interrupted empty read does not publish new input demand") {
    withFixture { f =>
      val admitted = new AtomicInteger
      val demand = new LinkedBlockingQueue[Unit] {
        override def put(value: Unit): Unit = {
          super.put(value)
          admitted.incrementAndGet()
          ()
        }

        override def offer(value: Unit): Boolean = {
          val accepted = super.offer(value)
          if (accepted) admitted.incrementAndGet()
          accepted
        }
      }
      val stream = f.stream(empty, demand = demand)
      f.run {
        Thread.currentThread().interrupt()
        intercept[InterruptedException](stream.read())
        assert(!Thread.currentThread().isInterrupted)
      }
      assert(admitted.get() == 0)
    }
  }

  // Seed the buffer before interrupting the caller to force the poll path. The old put could lose
  // the removed byte; delivery must occur exactly once without clearing the interrupt flag.
  test("buffered input survives interruption before delivery") {
    withFixture { f =>
      val stream = f.stream(empty)
      stream.write(105)
      f.run {
        val result = new LinkedBlockingQueue[Integer]
        Thread.currentThread().interrupt()
        stream.read(result)
        assert(result.poll() == Integer.valueOf(105))
        assert(result.isEmpty)
        assert(Thread.currentThread().isInterrupted)
      }
    }
  }

  // The destination injects an interrupt on entry to publication, after take consumed the byte.
  // Override put and offer so the schedule exercises both the old put and add-via-offer paths.
  test("input survives interruption between take and delivery") {
    withFixture { f =>
      val stream = f.stream(new ByteArrayInputStream(Array[Byte](105)))
      f.run {
        val result = new LinkedBlockingQueue[Integer] {
          override def put(value: Integer): Unit = {
            Thread.currentThread().interrupt()
            super.put(value)
          }

          override def offer(value: Integer): Boolean = {
            Thread.currentThread().interrupt()
            super.offer(value)
          }
        }
        stream.read(result)
        assert(result.poll() == Integer.valueOf(105))
        assert(result.isEmpty)
        assert(Thread.currentThread().isInterrupted)
      }
    }
  }

  // Interrupt before injecting a sequence containing zero and high-bit bytes. Check the sequence
  // and flag independently to catch dropped, reordered, or interruption-clearing writes.
  test("writing buffered input preserves interruption and ordering") {
    withFixture { f =>
      val stream = f.stream(empty)
      val expected = List(0, 105, 127, 128, 255)
      f.run {
        Thread.currentThread().interrupt()
        stream.write(expected: _*)
        assert(Thread.currentThread().isInterrupted)
      }
      assert(f.run(expected.map(_ => stream.read())) == expected)
    }
  }

  // The source interrupts its own reader just before returning a byte. This targets the separate
  // source-to-buffer handoff, before any consumer-side delivery is involved.
  test("underlying input survives producer interruption before buffering") {
    withFixture { f =>
      val stream = f.stream(new InputStream {
        override def read(): Int = {
          Thread.currentThread().interrupt()
          105
        }
      })
      assert(f.run(stream.read()) == 105)
    }
  }

  // Place EOF behind two bytes in the injected buffer. Preserve both ordering and the existing
  // buffered-EOF exception contract instead of treating EOF as ordinary data.
  test("buffered input preserves byte order and EOF") {
    withFixture { f =>
      val stream = f.stream(empty)
      stream.write(105, 113, -1)
      f.run {
        assert(stream.read() == 105)
        assert(stream.read() == 113)
        intercept[ClosedChannelException](stream.read())
      }
    }
  }

  // An empty source supplies EOF through the waiting path; the accepted read must finish.
  test("underlying EOF is delivered") {
    withFixture { f =>
      assert(f.run(f.stream(empty).read()) == -1)
    }
  }

  // Hold the source until the canceled caller has finished, then release its byte. Only a later
  // read may receive that input, so accidental resumption of the canceled call cannot pass.
  test("interrupting a waiting reader leaves later input available") {
    withFixture { f =>
      val entered = f.gate()
      val release = f.gate()
      val stream = f.stream(new InputStream {
        override def read(): Int = {
          entered.countDown()
          release.await()
          105
        }
      })

      val reader = f.start(intercept[InterruptedException](stream.read()))
      f.await(entered)
      reader.underlying.interrupt()
      reader.result()
      release.countDown()
      assert(f.run(stream.read()) == 105)
    }
  }

  // Repeat the late-interrupt schedule with distinct values. A sequence reveals duplication or
  // reordering that repeatedly delivering the same byte would hide.
  test("distinct waiting bytes survive repeated delivery interruptions") {
    withFixture { f =>
      val expected = List(0, 105, 127, 128, 255)
      val stream = f.stream(new ByteArrayInputStream(expected.map(_.toByte).toArray))
      expected.foreach { byte =>
        f.run {
          val result = new LinkedBlockingQueue[Integer] {
            override def offer(value: Integer): Boolean = {
              Thread.currentThread().interrupt()
              super.offer(value)
            }
          }
          stream.read(result)
          assert(result.poll() == Integer.valueOf(byte))
          assert(result.isEmpty)
          assert(Thread.currentThread().isInterrupted)
        }
      }
    }
  }
}
