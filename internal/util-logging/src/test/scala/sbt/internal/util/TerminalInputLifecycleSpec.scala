/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal.util

import java.io.{ ByteArrayInputStream, IOException, InputStream }
import java.util.concurrent.TimeUnit
import verify.BasicTestSuite

/**
 * Separates cancellation/closure outcomes from owned-worker cleanup with explicit gates.
 * Completed reads must release ownership before their caller thread is reused.
 */
object TerminalInputLifecycleSpec extends BasicTestSuite:
  private def withFixture[A](body: InputTestFixture => A): A =
    val fixture = new InputTestFixture
    try body(fixture)
    finally fixture.close()

  test("cancel reaches the active waiter and leaves later input available") {
    withFixture { f =>
      val entered = f.gate()
      val release = f.gate()
      val stream = f.stream(new InputStream:
        override def read(): Int =
          entered.countDown()
          release.await()
          105)

      val reader = f.start(intercept[InterruptedException](stream.read()))
      f.await(entered)
      f.run(stream.cancel())
      reader.result()
      release.countDown()
      Predef.assert(f.run(stream.read()) == 105)
    }
  }

  for interruptedCloser <- List(false, true) do
    test(s"close wakes a parked reader with interrupted closer = $interruptedCloser") {
      withFixture { f =>
        val entered = f.gate()
        val release = f.gate()
        val stream = f.stream(new InputStream:
          override def read(): Int =
            entered.countDown()
            release.await()
            105)

        val reader = f.start(stream.read())
        f.await(entered)
        f.run {
          if interruptedCloser then Thread.currentThread().interrupt()
          stream.close()
          stream.close()
          Predef.assert(Thread.currentThread().isInterrupted == interruptedCloser)
        }
        Predef.assert(reader.result() == -1)
        Predef.assert(f.run(stream.read()) == -1)
        Predef.assert(stream.executor.awaitTermination(5, TimeUnit.SECONDS))
      }
    }
  end for

  test("close shuts down the executor after producer initiated closure") {
    withFixture { f =>
      val stream = f.stream(new InputStream:
        override def read(): Int =
          Thread.currentThread().interrupt()
          105)
      Predef.assert(f.run(stream.read()) == 105)
      f.awaitProducer(stream)
      stream.close()
      Predef.assert(stream.executor.isShutdown)
      Predef.assert(stream.executor.awaitTermination(5, TimeUnit.SECONDS))
    }
  }

  test("cancel after completion does not interrupt the caller's next activity") {
    withFixture { f =>
      val stream = f.stream(new ByteArrayInputStream(Array[Byte](105)))
      val completed = f.gate()
      val next = f.gate()

      val reader = f.start {
        Predef.assert(stream.read() == 105)
        completed.countDown()
        f.await(next)
        Predef.assert(!Thread.currentThread().isInterrupted)
      }
      f.await(completed)
      f.run(stream.cancel())
      next.countDown()
      reader.result()
    }
  }

  test("cancel without an active read does not close the stream") {
    withFixture { f =>
      val stream = f.stream(new ByteArrayInputStream(Array[Byte](105)))
      f.run(stream.cancel())
      Predef.assert(f.run(stream.read()) == 105)
    }
  }

  test("source failure wakes the waiter with the original error") {
    withFixture { f =>
      val failure = new IOException("source failed")
      val stream = f.stream(
        new InputStream:
          override def read(): Int = throw failure
        ,
        failure
      )
      Predef.assert(f.run(f.thrown[IOException](stream.read())) eq failure)
    }
  }

  test("readers serialized behind a closed read do not park again") {
    withFixture { f =>
      val entered = f.gate()
      val release = f.gate()
      val stream = f.stream(new InputStream:
        override def read(): Int =
          entered.countDown()
          release.await()
          105)

      val first = f.start(stream.read())
      f.await(entered)
      val second = f.start(stream.read())
      f.run(stream.close())
      Predef.assert(first.result() == -1)
      Predef.assert(second.result() == -1)
    }
  }
end TerminalInputLifecycleSpec
