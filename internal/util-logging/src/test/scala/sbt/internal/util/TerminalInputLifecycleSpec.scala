/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal.util

import java.io.{ ByteArrayInputStream, IOException, InputStream, InterruptedIOException }
import java.util.concurrent.{ LinkedBlockingQueue, TimeUnit }
import verify.BasicTestSuite

/**
 * Separates closure outcomes from owned-worker cleanup with explicit gates.
 * Every way a source can end must wake its waiting readers and stop its worker.
 */
object TerminalInputLifecycleSpec extends BasicTestSuite:
  private def withFixture[A](body: InputTestFixture => A): A =
    val fixture = new InputTestFixture
    try body(fixture)
    finally fixture.close()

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

  // The source ends without close or a byte, so only the producer's own cleanup can wake the reader.
  for failure <- List(new InterruptedException, new InterruptedIOException) do
    test(s"a source ended by ${failure.getClass.getSimpleName} wakes its reader with EOF"):
      withFixture: f =>
        val entered = f.gate()
        val release = f.gate()
        val stream = f.stream(
          new InputStream:
            override def read(): Int =
              entered.countDown()
              release.await()
              throw failure
          ,
          failure
        )

        val reader = f.start(stream.read())
        f.await(entered)
        f.awaitParked(reader.underlying)
        release.countDown()
        Predef.assert(reader.result() == -1)

        // The worker stops by itself; the test has not closed the stream.
        f.awaitProducer(stream)
        Predef.assert(stream.executor.isShutdown)
  end for

  // Close after the reader requests input but before it waits, and let the source fail in response.
  // The reader then finds both the EOF marker and a failure that only closing has caused.
  test("a source failure caused by close is reported as EOF"):
    withFixture: f =>
      val failure = new IOException("interrupted by close")
      val entered = f.gate()
      val release = f.gate()
      var input: Terminal.WriteableInputStream = null
      val demand = new LinkedBlockingQueue[Unit]:
        override def put(value: Unit): Unit =
          super.put(value)
          f.await(entered)
          input.close()
          f.awaitProducer(input)
      input = f.stream(
        new InputStream:
          override def read(): Int =
            entered.countDown()
            try release.await()
            catch case _: InterruptedException => throw failure
            105
        ,
        failure,
        demand
      )
      Predef.assert(f.run(input.read()) == -1)

  test("an interrupted caller still receives input that is already buffered"):
    withFixture: f =>
      val stream = f.stream(new ByteArrayInputStream(Array.emptyByteArray))
      stream.write(105)
      f.run:
        Thread.currentThread().interrupt()
        Predef.assert(stream.read() == 105)
        Predef.assert(Thread.interrupted())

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
      f.awaitParked(second.underlying)
      f.run(stream.close())
      Predef.assert(first.result() == -1)
      Predef.assert(second.result() == -1)
    }
  }
end TerminalInputLifecycleSpec
