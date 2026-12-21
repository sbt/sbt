/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal.util

import java.io.InputStream
import java.util.concurrent.TimeUnit
import scala.util.Using
import verify.BasicTestSuite

object WriteableInputStreamSpec extends BasicTestSuite:
  test("close wakes a parked reader with EOF"):
    checkClose(false)

  test("close on an interrupted thread keeps the interrupt and wakes a parked reader"):
    checkClose(true)

  private def checkClose(interrupted: Boolean): Unit =
    Using.resource(new InputTestFixture): f =>
      val entered = f.gate()
      val release = f.gate()
      val stream = f.stream(new InputStream:
        override def read(): Int =
          entered.countDown()
          release.await()
          105)

      val reader = f.start(stream.read())
      f.await(entered)
      f.run:
        if interrupted then Thread.currentThread().interrupt()
        stream.close()
        Predef.assert(Thread.currentThread().isInterrupted == interrupted)
      Predef.assert(reader.result() == -1)
      Predef.assert(stream.read() == -1)
      Predef.assert(stream.executor.awaitTermination(5, TimeUnit.SECONDS))
end WriteableInputStreamSpec
