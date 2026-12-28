/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal.util

import java.io.{ IOException, InputStream }
import org.scalatest.funsuite.AnyFunSuite

/** Exercises the production startup mux with controlled sources instead of global boot/console state.
 * Explicit source interrupts place execution at the consumption-to-publication boundary.
 */
class InputStreamMuxSpec extends AnyFunSuite {
  private def withFixture[A](body: InputTestFixture => A): A = {
    val fixture = new InputTestFixture
    try body(fixture)
    finally fixture.close()
  }

  // Track mux-owned threads for teardown and cap retries so a routing spin fails deterministically.
  private def source(f: InputTestFixture)(readByte: => Int): InputStream = new InputStream {
    private var remaining = 64
    override def read(): Int = {
      remaining -= 1
      if (remaining < 0) throw new IOException("Excessive source reads")
      f.watch(Thread.currentThread())
      readByte
    }
  }

  // Run the same late-interrupt schedule on both sources. Successive distinct bytes check that each
  // handoff survives and that later reads are neither stranded nor supplied duplicate data.
  for (fromBoot <- List(true, false)) {
    test(
      s"interrupted ${if (fromBoot) "boot" else "console"} publication preserves successive bytes"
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
          () => if (fromBoot) input else idle,
          () => if (fromBoot) idle else input,
          true
        )
        assert(List.fill(3)(f.run(mux.read())) == List(105, 0, 255))
      }
    }
  }

  // Interrupt just before the no-client sentinel is published. With a console, continue there;
  // without one, EOF must still reach the caller despite that interrupt.
  for (consoleAvailable <- List(true, false)) {
    test(s"no boot clients with console available = $consoleAvailable") {
      withFixture { f =>
        val boot = source(f) {
          Thread.currentThread().interrupt(); Terminal.NO_BOOT_CLIENTS_CONNECTED
        }
        val console = source(f)(105)
        val mux = new Terminal.InputStreamMux(() => boot, () => console, consoleAvailable)
        assert(f.run(mux.read()) == (if (consoleAvailable) 105 else -1))
      }
    }
  }
}
