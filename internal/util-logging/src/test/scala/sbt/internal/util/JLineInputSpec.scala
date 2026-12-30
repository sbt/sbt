/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal.util

import java.io.{ ByteArrayInputStream, InputStream, OutputStream }
import java.lang.reflect.Proxy
import java.util.concurrent.{ Executors, LinkedBlockingQueue }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicReference }
import org.jline.terminal.Terminal as JTerminal
import org.jline.utils.ClosedException
import scala.util.Using
import verify.BasicTestSuite

/**
 * Exercises the real JLine adapter with controlled input and wrapper lifetimes.
 * Closing one wrapper must affect its own active read and leave unrelated owners usable.
 */
object JLineInputSpec extends BasicTestSuite:
  private def withReader[A](input: InputStream)(body: (InputTestFixture, JTerminal) => A): A =
    Using.resource(new InputTestFixture) { f =>
      Using.resource(
        JLine3.wrapTerminal(
          new Terminal.DefaultTerminal(
            input,
            OutputStream.nullOutputStream(),
            OutputStream.nullOutputStream()
          )
        )
      ) { terminal => body(f, terminal) }
    }

  test("closing after a completed fill does not interrupt the caller") {
    withReader(new InputStream:
      def read(): Int = 105) { (f, term) =>
      f.run {
        Predef.assert(term.reader().read() == 105)
        term.close()
        Predef.assert(!Thread.currentThread().isInterrupted)
      }
    }
  }

  // Terminal.get is a proxy whose input follows the active terminal. Model it without global state.
  test("the reader follows a terminal that switches its input"):
    Using.resource(new InputTestFixture): f =>
      def input(byte: Byte): InputStream = new ByteArrayInputStream(Array(byte))
      val current = new AtomicReference(input(105))
      val delegate = new Terminal.DefaultTerminal(
        InputStream.nullInputStream(),
        OutputStream.nullOutputStream(),
        OutputStream.nullOutputStream()
      )
      val proxy = Proxy
        .newProxyInstance(
          classOf[Terminal].getClassLoader,
          Array(classOf[Terminal]),
          (_, method, args) =>
            if method.getName == "inputStream" then current.get()
            else method.invoke(delegate, Option(args).getOrElse(Array.empty[AnyRef])*)
        )
        .asInstanceOf[Terminal]

      Using.resource(JLine3.wrapTerminal(proxy)): terminal =>
        Predef.assert(f.run(terminal.reader().read()) == 105)
        current.set(input(113))
        Predef.assert(f.run(terminal.reader().read()) == 113)

  // Close from another thread after the byte arrives but before the read releases its ownership.
  test("closing during a completed input read does not interrupt the caller's next work"):
    Using.resource(new InputTestFixture): f =>
      var terminal: JTerminal = null
      val executor = Executors.newSingleThreadExecutor()
      val stream = new Terminal.WriteableInputStream(
        new ByteArrayInputStream(Array[Byte](105)),
        "test",
        executor
      ):
        override def read(result: LinkedBlockingQueue[Integer]): Unit =
          super.read(result)
          val closer = f.start(terminal.close())
          // Spin because close interrupts this thread, which would abort any blocking wait.
          while closer.underlying.isAlive do Thread.onSpinWait()
      try
        terminal = JLine3.wrapTerminal(
          new Terminal.DefaultTerminal(
            stream,
            OutputStream.nullOutputStream(),
            OutputStream.nullOutputStream()
          )
        )
        f.run:
          Predef.assert(terminal.input().read() == 105)
          Predef.assert(!Thread.currentThread().isInterrupted)
      finally stream.close()

  test("closing an active fill cancels its caller and permanently closes the wrapper") {
    val fixture = new InputTestFixture
    val entered = fixture.gate()
    val release = fixture.gate()
    val sourceClosed = new AtomicBoolean
    val source = new InputStream:
      override def read(): Int =
        entered.countDown()
        release.await()
        105

      override def close(): Unit = sourceClosed.set(true)
    val terminal = JLine3.wrapTerminal(
      new Terminal.DefaultTerminal(
        source,
        OutputStream.nullOutputStream(),
        OutputStream.nullOutputStream()
      )
    )
    try
      val caller = fixture.start(intercept[InterruptedException](terminal.reader().read()))
      fixture.await(entered)
      fixture.run(terminal.close())
      caller.result()
      fixture.run {
        intercept[ClosedException](terminal.reader().read())
        terminal.close()
        Predef.assert(!Thread.currentThread().isInterrupted)
      }
      Predef.assert(!sourceClosed.get())
    finally
      terminal.close()
      fixture.close()
  }

  test("closing an idle wrapper does not cancel another wrapper's active read") {
    val f = new InputTestFixture
    val entered = f.gate()
    val release = f.gate()
    val stream = f.stream(new InputStream:
      override def read(): Int =
        entered.countDown(); release.await(); 105)
    val source = new Terminal.DefaultTerminal(
      stream,
      OutputStream.nullOutputStream(),
      OutputStream.nullOutputStream()
    )
    val idle = JLine3.wrapTerminal(source)
    val active = JLine3.wrapTerminal(source)
    try
      val caller = f.start(active.reader().read())
      f.await(entered)
      idle.close()
      release.countDown()
      Predef.assert(caller.result() == 105)
    finally
      idle.close(); active.close(); f.close()
  }

  test("closing a wrapper cancels its direct input read without closing the source") {
    val f = new InputTestFixture
    val entered = f.gate()
    val release = f.gate()
    val stream = f.stream(new InputStream:
      override def read(): Int =
        entered.countDown(); release.await(); 105)
    val terminal = JLine3.wrapTerminal(
      new Terminal.DefaultTerminal(
        stream,
        OutputStream.nullOutputStream(),
        OutputStream.nullOutputStream()
      )
    )
    try
      val caller = f.start(intercept[ClosedException](terminal.input().read()))
      f.await(entered)
      terminal.close()
      caller.result()
      release.countDown()
      Predef.assert(f.run(stream.read()) == 105)
      f.run(intercept[ClosedException](terminal.input().read()))
    finally
      terminal.close(); f.close()
  }

  test("closing a queued wrapper leaves another wrapper's active read alone"):
    Using.resource(new InputTestFixture): f =>
      val entered = f.gate()
      val release = f.gate()
      val queued = f.gate()
      val queuedThread = new AtomicReference[Thread]
      val stream = f.stream(
        new InputStream:
          override def read(): Int =
            entered.countDown()
            release.await()
            105
        ,
        onRead = () => if Thread.currentThread() == queuedThread.get() then queued.countDown()
      )
      val source = new Terminal.DefaultTerminal(
        stream,
        OutputStream.nullOutputStream(),
        OutputStream.nullOutputStream()
      )
      Using.resource(JLine3.wrapTerminal(source)): first =>
        Using.resource(JLine3.wrapTerminal(source)): second =>
          val active = f.start(first.reader().read())
          f.await(entered)
          val waiting = f.start:
            queuedThread.set(Thread.currentThread())
            intercept[InterruptedException](second.reader().read())
          f.await(queued)
          second.close()
          waiting.result()
          Predef.assert(active.underlying.isAlive)
          release.countDown()
          Predef.assert(active.result() == 105)

  test("repeated wrapper cancellation retires demand without closing the source"):
    Using.resource(new InputTestFixture): f =>
      val entered = f.gate()
      val release = f.gate()
      val accepted = new AtomicReference[java.util.concurrent.CountDownLatch]
      val demand = new LinkedBlockingQueue[Unit]:
        override def put(value: Unit): Unit =
          super.put(value)
          accepted.get().countDown()
      val stream = f.stream(
        new InputStream:
          override def read(): Int =
            entered.countDown()
            release.await()
            105
        ,
        demand = demand
      )
      val source = new Terminal.DefaultTerminal(
        stream,
        OutputStream.nullOutputStream(),
        OutputStream.nullOutputStream()
      )

      for i <- 1 to 5 do
        accepted.set(f.gate())
        Using.resource(JLine3.wrapTerminal(source)): wrapper =>
          val caller = f.start(intercept[InterruptedException](wrapper.reader().read()))
          f.await(accepted.get())
          if i == 1 then f.await(entered)
          wrapper.close()
          caller.result()
          Predef.assert(demand.isEmpty)

      release.countDown()
      Predef.assert(f.run(stream.read()) == 105)
end JLineInputSpec
