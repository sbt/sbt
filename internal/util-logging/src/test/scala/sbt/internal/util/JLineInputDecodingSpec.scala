/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal.util

import java.io.{ InputStream, OutputStream }
import java.nio.charset.StandardCharsets.UTF_8
import org.jline.terminal.Terminal as JTerminal
import scala.util.Using
import verify.BasicTestSuite

/**
 * Interrupts decoding at chosen byte/code-point boundaries and retries the same live reader.
 * This distinguishes retained input from an accidental successful retry with fresh data.
 */
object JLineInputDecodingSpec extends BasicTestSuite:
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

  for text <- List("i", "ä", "😂") do
    test(s"completed $text survives interruption and retry on the live reader") {
      val bytes = (text + "q").getBytes(UTF_8).map(_ & 0xff)
      val length = text.getBytes(UTF_8).length
      withReader(new InputStream:
        private var position = 0
        override def read(): Int =
          val result = if position < bytes.length then bytes(position) else -1
          position += 1
          if position == length then Thread.currentThread().interrupt()
          result) { (f, term) =>
        f.run {
          intercept[InterruptedException](term.reader().read())
          Predef.assert(term.reader().read() == text.codePointAt(0))
          Predef.assert(term.reader().read() == 'q'.toInt)
        }
      }
    }

  for (text, interruptedAt) <- List(("ä", 1), ("😂", 1), ("😂", 3)) do
    test(s"partial $text survives interruption at byte $interruptedAt") {
      val bytes = (text + "q").getBytes(UTF_8).map(_ & 0xff)
      withReader(new InputStream:
        private var position = 0
        private var interrupted = false
        override def read(): Int =
          if !interrupted && position == interruptedAt then
            interrupted = true
            throw new InterruptedException
          val result = if position < bytes.length then bytes(position) else -1
          position += 1
          result) { (f, term) =>
        f.run {
          intercept[InterruptedException](term.reader().read())
          Predef.assert(term.reader().read() == text.codePointAt(0))
          Predef.assert(term.reader().read() == 'q'.toInt)
        }
      }
    }

  test("buffered reads report interruption consistently") {
    withReader(new InputStream:
      def read(): Int = throw new InterruptedException) { (f, term) =>
      f.run {
        intercept[InterruptedException](term.reader().readBuffered(new Array[Char](4), 0, 4, 0L))
      }
    }
  }

  test("a second interruption cannot strand a live reader") {
    withReader(new InputStream:
      private var first = true
      override def read(): Int =
        if first then
          first = false
          Thread.currentThread().interrupt()
          throw new InterruptedException
        113) { (f, term) =>
      f.run {
        intercept[InterruptedException](term.reader().read())
        Predef.assert(Thread.interrupted()) // Observe and clear the pending second interruption.
        Predef.assert(term.reader().read() == 113)
      }
    }
  }
end JLineInputDecodingSpec
