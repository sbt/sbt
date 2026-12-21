/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal.util

import java.io.{ IOException, InputStream }
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }
import verify.BasicTestSuite

/**
 * Exercises the production startup mux with controlled sources instead of global boot/console state.
 * Explicit source interrupts place execution at the consumption-to-publication boundary.
 */
object InputStreamMuxSpec extends BasicTestSuite:
  private def withFixture[A](body: InputTestFixture => A): A =
    val fixture = new InputTestFixture
    try body(fixture)
    finally fixture.close()

  // Track mux-owned threads for teardown and cap retries so a routing spin fails deterministically.
  private def source(f: InputTestFixture)(readByte: => Int): InputStream = new InputStream:
    private var remaining = 64
    override def read(): Int =
      remaining -= 1
      if remaining < 0 then throw new IOException("Excessive source reads")
      f.watch(Thread.currentThread())
      readByte

  // Run the same late-interrupt schedule on both sources. Successive distinct bytes check that each
  // handoff survives and that later reads are neither stranded nor supplied duplicate data.
  for fromBoot <- List(true, false) do
    test(
      s"interrupted ${
          if fromBoot then "boot" else "console"
        } publication preserves successive bytes"
    ) {
      withFixture { f =>
        val bytes = Iterator(105, 0, 255)
        val input = source(f) {
          val result = bytes.next()
          Thread.currentThread().interrupt()
          result
        }
        val idle = source(f)(-1)
        val mux = new Terminal.InputStreamMux(
          () => if fromBoot then input else idle,
          () => if fromBoot then idle else input,
          true
        )
        Predef.assert(List.fill(3)(f.run(mux.read())) == List(105, 0, 255))
      }
    }
  end for

  // Interrupt just before the no-client sentinel is published. With a console, continue there;
  // without one, EOF must still reach the caller despite that interrupt.
  for consoleAvailable <- List(true, false) do
    test(s"no boot clients with console available = $consoleAvailable") {
      withFixture { f =>
        val boot = source(f) {
          Thread.currentThread().interrupt(); Terminal.NO_BOOT_CLIENTS_CONNECTED
        }
        val console = source(f)(105)
        val mux = new Terminal.InputStreamMux(() => boot, () => console, consoleAvailable)
        Predef.assert(f.run(mux.read()) == (if consoleAvailable then 105 else -1))
      }
    }

  // Fail inside the mux worker and require the original error at the caller; a worker exception
  // must not leave the caller polling for an outcome that will never arrive.
  test("source errors reach the caller") {
    withFixture { f =>
      val failure = new IOException("boot source failed")
      val mux = new Terminal.InputStreamMux(
        () => source(f)(throw failure),
        () => source(f)(-1),
        true
      )
      Predef.assert(f.run(f.thrown[IOException](mux.read())) eq failure)
    }
  }

  // Remove boot forwarding between the routing probe and worker startup, then interrupt the first
  // console attempt. The worker must refresh routing and retry the still-usable console.
  test("detached console retries a temporary source interruption") {
    withFixture { f =>
      val calls = new AtomicInteger
      val reads = new AtomicInteger
      val boot = source(f)(-1)
      val console = source(f) {
        if reads.incrementAndGet() == 1 then throw new InterruptedException
        105
      }
      val mux = new Terminal.InputStreamMux(
        () => if calls.incrementAndGet() == 1 then boot else null,
        () => console,
        true
      )
      Predef.assert(f.run(mux.read()) == 105)
    }
  }

  // A closed console is terminal for this read, unlike a boot source returning a temporary EOF.
  // Distinguish these outcomes so console closure cannot become an endless polling loop.
  test("a closed console completes the mux read with EOF") {
    withFixture { f =>
      val mux = new Terminal.InputStreamMux(
        () => source(f)(-1),
        () => source(f)(throw new java.nio.channels.ClosedChannelException),
        true
      )
      Predef.assert(f.run(mux.read()) == -1)
    }
  }

  // Keep the sources behind gates and cancel their caller. Assert worker termination before
  // fixture cleanup releases those gates, otherwise teardown could hide an abandoned worker.
  test("interrupting the mux caller stops its owned reader") {
    withFixture { f =>
      val entered = f.gate()
      val release = f.gate()
      val worker = new AtomicReference[Thread]
      val boot = source(f) {
        worker.set(Thread.currentThread())
        entered.countDown()
        release.await()
        Terminal.NO_BOOT_CLIENTS_CONNECTED
      }
      val console = source(f) { release.await(); -1 }
      val mux = new Terminal.InputStreamMux(() => boot, () => console, false)

      val caller = f.start(intercept[InterruptedException](mux.read()))
      f.await(entered)
      caller.underlying.interrupt()
      caller.result()
      f.run {
        worker.get().join(TimeUnit.SECONDS.toMillis(4))
        Predef.assert(!worker.get().isAlive, f.diagnostics)
      }
    }
  }

  // Drop boot forwarding after the initial routing probe. Refreshing the supplier must select
  // a usable console or EOF; a bounded lookup count detects spinning on a detached source.
  for consoleAvailable <- List(true, false) do
    test(s"boot detachment finishes with console available = $consoleAvailable") {
      withFixture { f =>
        val calls = new AtomicInteger
        val boot = source(f)(-1)
        val console = source(f)(105)
        val mux = new Terminal.InputStreamMux(
          () =>
            f.watch(Thread.currentThread())
            val n = calls.incrementAndGet()
            if n > 64 then throw new IOException("Spinning after boot detachment")
            if n == 1 then boot else null
          ,
          () => console,
          consoleAvailable
        )
        Predef.assert(f.run(mux.read()) == (if consoleAvailable then 105 else -1))
      }
    }
end InputStreamMuxSpec
