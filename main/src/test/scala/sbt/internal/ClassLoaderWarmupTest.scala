/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal

import java.util.concurrent.{ Executors, TimeUnit }

object ClassLoaderWarmupTest extends verify.BasicTestSuite:
  test("warmup should terminate its threads"):
    val executorService = Executors.newFixedThreadPool(2)
    try
      ClassLoaderWarmup.warmup(executorService)
      assert(executorService.awaitTermination(1, TimeUnit.MINUTES))
    finally
      executorService.shutdownNow()
      ()
end ClassLoaderWarmupTest
