/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package internal

import java.io.{ File, IOException }
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ Files, Path }
import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger
import _root_.sbt.internal.inc.MappedFileConverter
import _root_.sbt.internal.util.CacheEventLog
import _root_.sbt.io.IO
import _root_.sbt.protocol.testing.TestResult
import _root_.sbt.util.*
import hedgehog.*
import hedgehog.runner.*
import xsbti.{ HashedVirtualFileRef, VirtualFile }

object IncrementalTestCacheSpec extends Properties:
  override def tests: List[Test] = List(
    example(
      "reuses hits across fresh AggregateActionCacheStore configs and batches restore",
      testDedup
    ),
    example("runs multi-suite cache lookups concurrently", testParallel),
    example(
      "isolates missing blobs, thrown findBlobs/syncBlobs, and partial/stale syncs",
      testFallbacks
    ),
    example(
      "respects clean invalidation, selection filter, disable flag, and batch bounds",
      testGuards
    ),
  )

  private final class StubStore(underlying: ActionCacheStore) extends AbstractActionCacheStore:
    val getCalls, findCalls, syncCalls = new AtomicInteger(0)
    var onGet: () => Unit = () => ()
    var failBatchedFind, failBatchedSync, stripInline = false
    var dropSyncId: Option[String] = None
    override def storeName: String = underlying.storeName
    override def put(req: UpdateActionResultRequest) = underlying.put(req)
    override def get(req: GetActionResultRequest) =
      getCalls.incrementAndGet()
      onGet()
      underlying.get(req).map(r => if stripInline then r.withContents(Vector.empty) else r)
    override def putBlobs(blobs: Seq[VirtualFile]) = underlying.putBlobs(blobs)
    override def findBlobs(refs: Seq[HashedVirtualFileRef]) =
      findCalls.incrementAndGet()
      if failBatchedFind && refs.size > 2 then throw new IOException("batch find failure")
      underlying.findBlobs(refs)
    override def syncBlobs(refs: Seq[HashedVirtualFileRef], out: Path) =
      syncCalls.incrementAndGet()
      if failBatchedSync && refs.size > 2 then throw new IOException("batch sync failure")
      underlying.syncBlobs(dropSyncId.fold(refs)(id => refs.filterNot(_.id.contains(id))), out)
  end StubStore

  private final class Fixture(root: File, n: Int):
    val (outDir, cacheDir) = (new File(root, "out"), new File(root, "cache"))
    val reportDir = new File(outDir, "reports")
    IO.createDirectories(Seq(outDir, cacheDir, reportDir))
    val disk = DiskActionCacheStore(cacheDir.toPath, MappedFileConverter.empty)
    val store = new StubStore(disk)
    val listener = new JUnitXmlTestsListener(reportDir.getAbsolutePath, false, Logger.Null)
    val digests =
      (1 to n).map(i => s"example.Suite$i" -> Digest.sha256Hash(s"d-$i".getBytes(UTF_8))).toMap
    def cfg: BuildWideCacheConfiguration =
      new BuildWideCacheConfiguration(
        AggregateActionCacheStore(Seq(store)),
        outDir.toPath,
        MappedFileConverter.empty,
        Logger.Null,
        CacheEventLog(),
      )
    def isMarked(name: String): Boolean =
      val f = listener.reportFile(name)
      f.isFile && IO.read(f).contains("""name="sbt.cached" value="true"""")
    def resetCounts(): Unit =
      store.getCalls.set(0); store.findCalls.set(0); store.syncCalls.set(0)
    private val seeder = TestStatusReporter(digests, cfg, Seq(listener))
    seeder.setCacheTestResult(true)
    digests.keys.foreach: name =>
      val report = listener.reportFile(name)
      IO.write(
        report,
        s"""<?xml version="1.0" encoding="UTF-8"?><testsuite name="$name"><properties/></testsuite>"""
      )
      seeder.endGroup(name, TestResult.Passed)
      Files.deleteIfExists(report.toPath)
    resetCounts()
  end Fixture

  private def withFixture[A](n: Int)(f: Fixture => A): A =
    IO.withTemporaryDirectory(root => f(new Fixture(root, n)))

  private def testDedup: Result =
    withFixture(10): fx =>
      val (filterCfg, taskCfg, reporterCfg) = (fx.cfg, fx.cfg, fx.cfg)
      val (filters, session) = IncrementalTest.withCacheLookupSession(true):
        IncrementalTest.filterForArgs(fx.digests, filterCfg, "p / Test / testQuick", Nil)
      val runnable = fx.digests.keys.filter(name => filters.exists(_(name)))
      val (cached, hits) = IncrementalTest.cachedTestResults(
        fx.digests,
        taskCfg,
        "p / Test / testQuick",
        Set.empty,
        Nil,
        Nil,
        true,
        session.reuse(fx.digests, taskCfg, Nil)
      )
      val reporter = TestStatusReporter(fx.digests, reporterCfg, Seq(fx.listener))
      reporter.setCacheTestResult(true)
      IncrementalTest.restoreCachedReports(Seq(reporter), fx.digests, cached, hits, taskCfg, Nil)
      Result.all(
        List(
          Result.assert(runnable.isEmpty),
          cached.size ==== 10,
          fx.store.getCalls.get() ==== 10,
          fx.store.findCalls.get() ==== 1,
          fx.store.syncCalls.get() ==== 1,
          Result.assert(cached.forall(fx.isMarked)),
        )
      )

  private def testParallel: Result =
    withFixture(8): fx =>
      val barrier = new CountDownLatch(2)
      val inFlight, maxInFlight = new AtomicInteger(0)
      fx.store.onGet = () =>
        maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), math.max)
        barrier.countDown()
        val _ = barrier.await(5, TimeUnit.SECONDS)
        inFlight.decrementAndGet(); ()
      val hits = IncrementalTest.lookupCachedResults(
        fx.digests,
        fx.cfg,
        "p / Test",
        fx.digests.keys.toVector,
        Nil,
        true
      )
      Result.all(
        List(
          hits.size ==== 8,
          fx.store.getCalls.get() ==== 8,
          Result.assert(maxInFlight.get() >= 2)
        )
      )

  private def testFallbacks: Result =
    def runCase(
        beforeLookup: Fixture => Unit,
        afterLookup: (Fixture, Map[String, ActionResult]) => Unit,
        stale: Boolean,
    ): Result =
      withFixture(4): fx =>
        beforeLookup(fx)
        val c = fx.cfg
        val hits = IncrementalTest.lookupCachedResults(
          fx.digests,
          c,
          "p / Test",
          fx.digests.keys.toVector,
          Nil,
          true
        )
        afterLookup(fx, hits)
        val reporter = TestStatusReporter(fx.digests, c, Seq(fx.listener))
        reporter.setCacheTestResult(true)
        reporter.restoreReports(fx.digests.keys.toVector.sorted, hits)
        val intact = fx.digests.keys.filterNot(_ == "example.Suite2").forall(fx.isMarked)
        val badOk = if stale then !fx.isMarked("example.Suite2")
        else !fx.listener.reportFile("example.Suite2").exists()
        Result.assert(intact && badOk)

    Result.all(
      List(
        runCase(
          _ => (),
          (fx, hits) =>
            Files.deleteIfExists(
              fx.disk.toCasFile(
                Digest(hits("example.Suite2").outputFiles.find(_.id.contains("Suite2")).get)
              )
            ),
          stale = false,
        ).log("missing CAS blob"),
        runCase(
          _ => (),
          (fx, _) =>
            fx.store.failBatchedFind = true
            fx.store.dropSyncId = Some("Suite2")
          ,
          stale = false,
        ).log("thrown batched findBlobs"),
        runCase(
          _ => (),
          (fx, _) =>
            fx.store.failBatchedSync = true
            fx.store.dropSyncId = Some("Suite2")
          ,
          stale = false,
        ).log("thrown batched syncBlobs"),
        runCase(
          fx => fx.store.stripInline = true,
          (fx, hits) =>
            assert(hits.values.forall(_.contents.isEmpty))
            fx.store.dropSyncId = Some("Suite2")
          ,
          stale = false,
        ).log("partial sync without inline"),
        runCase(
          _ => (),
          (fx, _) =>
            fx.store.dropSyncId = Some("Suite2")
            IO.write(
              fx.listener.reportFile("example.Suite2"),
              """<?xml version="1.0" encoding="UTF-8"?><testsuite name="stale"><properties/></testsuite>"""
            )
          ,
          stale = true,
        ).log("partial sync with inline does not mark stale report"),
      )
    )
  end testFallbacks

  private def testGuards: Result =
    withFixture(4): fx =>
      val c = fx.cfg
      val disabled = IncrementalTest.lookupCachedResults(
        fx.digests,
        c,
        "p / Test",
        fx.digests.keys.toVector,
        Nil,
        false
      )
      val hits = IncrementalTest.lookupCachedResults(
        fx.digests,
        c,
        "p / Test",
        fx.digests.keys.toVector,
        Nil,
        true
      )
      val (subset, _) = IncrementalTest.cachedTestResults(
        fx.digests,
        c,
        "p / Test",
        Set.empty,
        Seq("*Suite1"),
        Nil,
        true,
        Some(hits)
      )
      val bigRef = HashedVirtualFileRef.of("big.xml", "sha256-0", 400L * 1024L)
      val byteBatches = ActionCache.chunkRestoreEntries(
        (1 to 3).map(i => s"B$i" -> ActionResult(Vector(bigRef), Some("disk"))).toVector
      )
      val countBatches = ActionCache.chunkRestoreEntries(
        (1 to 70)
          .map(i =>
            s"S$i" -> ActionResult(
              Vector(HashedVirtualFileRef.of(s"s$i.xml", "sha256-0", 10L)),
              Some("disk")
            )
          )
          .toVector
      )
      fx.resetCounts()
      val prefix = "inv-proj / Test"
      try
        ActionCache.invalidateScope(prefix)
        val afterClean = IncrementalTest.lookupCachedResults(
          fx.digests,
          c,
          s"$prefix / testQuick",
          fx.digests.keys.toVector,
          Nil,
          true
        )
        Result.all(
          List(
            Result.assert(disabled.isEmpty),
            subset ==== Vector("example.Suite1"),
            Result.assert(afterClean.isEmpty),
            fx.store.getCalls.get() ==== 0,
            byteBatches.map(_.size) ==== Vector(1, 1, 1),
            countBatches.map(_.size) ==== Vector(64, 6),
          )
        )
      finally
        ActionCache.agePendingScopes()
        ActionCache.markScopePending(s"$prefix / testQuick")
        ActionCache.agePendingScopes()
      end try
end IncrementalTestCacheSpec
