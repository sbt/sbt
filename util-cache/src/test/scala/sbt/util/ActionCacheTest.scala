package sbt.util

import java.io.{ ByteArrayInputStream, IOException, InputStream, PrintWriter, StringWriter }
import java.nio.charset.StandardCharsets
import java.nio.file.{ AccessDeniedException, Files, LinkOption, NoSuchFileException, Path, Paths }
import java.nio.file.attribute.{ PosixFileAttributeView, PosixFilePermission }
import java.util.Optional
import java.util.zip.ZipFile
import java.util.concurrent.{ CyclicBarrier, ExecutorService, Executors, TimeUnit }
import scala.jdk.CollectionConverters.*

import sbt.internal.util.CacheEventLog
import sbt.internal.util.SpawnExec
import sbt.internal.util.StringVirtualFile1
import sbt.internal.util.Util
import sbt.io.IO
import sbt.io.syntax.*
import sjsonnew.support.scalajson.unsafe.{ Converter, Parser }
import verify.BasicTestSuite
import xsbti.{
  CompileFailed,
  FileConverter,
  HashedVirtualFileRef,
  PathBasedFile,
  Problem,
  Position,
  Severity,
  VirtualFile,
  VirtualFileRef,
}

import ActionCache.InternalActionResult

object ActionCacheTest extends BasicTestSuite:
  final case class Unserializable(n: Int)

  val tags = CacheLevelTag.all.toList

  test("findMissingFile extracts the path from a wrapped NoSuchFileException"):
    val chain = new RuntimeException(
      "error while writing LList",
      new RuntimeException(
        "error while writing the field sources",
        new NoSuchFileException("not-exists.txt")
      )
    )
    assert(ActionCache.findMissingFile(chain) == Some("not-exists.txt"))

  test("findMissingFile returns None when no file is missing"):
    val chain = new RuntimeException("boom", new IllegalStateException("unrelated"))
    assert(ActionCache.findMissingFile(chain) == None)

  final case class Locked(n: Int)

  def lockedWriter(failures: Int): sjsonnew.HashWriter[Locked] =
    var remaining = failures
    new sjsonnew.HashWriter[Locked]:
      override def write[J](obj: Locked, builder: sjsonnew.Builder[J]): Unit =
        if remaining > 0 then
          remaining -= 1
          throw sjsonnew.SerializationException(
            "error while writing the field sources",
            IOException(
              "The process cannot access the file because another process has locked a portion of the file"
            )
          )
        builder.writeInt(obj.n)

  test("A transiently locked input file is retried and the task is cached"):
    withDiskCache: cache =>
      import sjsonnew.BasicJsonProtocol.*
      given sjsonnew.HashWriter[Locked] = lockedWriter(1)
      var called = 0
      val action: Locked => InternalActionResult[Int] = l =>
        called += 1
        InternalActionResult(l.n, Nil)
      IO.withTemporaryDirectory: tempDir =>
        val config = getCacheConfig(cache, tempDir)
        val v1 = ActionCache.cache(Locked(1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v1 == 1)
        val v2 = ActionCache.cache(Locked(1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v2 == 1)
        assert(called == 1)

  test("Distinct inputs that collide in the 32-bit murmur hash get distinct cache keys"):
    import sjsonnew.BasicJsonProtocol.given
    import sjsonnew.support.murmurhash.Hasher
    // Find two distinct inputs whose 32-bit murmur hash collides (the old mkInput folded only
    // that 32-bit value into the key, so these used to produce an identical cache key). The
    // cache key must now distinguish them.
    val seen = scala.collection.mutable.HashMap.empty[Int, String]
    var a: String = null
    var b: String = null
    var i = 0
    val cap = 5000000
    while b == null && i < cap do
      val key = s"input-$i"
      Hasher.hashUnsafe[String](key) match
        case h if seen.contains(h) => a = seen(h); b = key
        case h                     => seen.update(h, key)
      i += 1
    assert(b != null, s"no 32-bit collision found within $cap inputs")
    assert(a != b)
    val ka = ActionCache.mkInput(a, Digest.zero, Digest.zero, 0L)
    val kb = ActionCache.mkInput(b, Digest.zero, Digest.zero, 0L)
    assert(
      ka != kb,
      s"distinct inputs '$a' and '$b' must not share a cache key, both hashed to $ka"
    )

  test("Disk cache can hold a blob"):
    withDiskCache(testHoldBlob)

  test("Disk cache rejects truncated blobs"):
    withDiskCache: cache =>
      val blob = StringVirtualFile1("a.txt", "hello")
      val digest = Digest(blob)
      val ref: HashedVirtualFileRef = blob
      val casFile = cache.toCasFile(digest)
      Files.writeString(casFile, "he", StandardCharsets.UTF_8)

      assert(cache.findBlobs(Seq(ref)).isEmpty)
      cache.putBlobs(Seq(blob))
      assert(cache.findBlobs(Seq(ref)) == Seq(ref))
      assert(Files.readString(casFile, StandardCharsets.UTF_8) == "hello")

  test("Disk cache removes staged blobs when writes fail"):
    withDiskCache: cache =>
      val blob = StringVirtualFile1("a.txt", "hello")
      val digest = Digest(blob)
      val casFile = cache.toCasFile(digest)
      try
        cache.putBlob(FailingInputStream("hello".getBytes(StandardCharsets.UTF_8), 2), digest)
        assert(false, "expected blob write to fail")
      catch case _: IOException => ()

      assert(!Files.exists(casFile))
      assert(Files.list(cache.casBase).toArray.isEmpty)

  test("Writing to a synced output leaves the CAS blob intact"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: tempDir =>
        val in = StringVirtualFile1(s"$tempDir/a.txt", "foo")
        val ref = cache.putBlobs(in :: Nil).head
        val casFile = cache.toCasFile(Digest(ref))
        val out = cache.syncBlobs(ref :: Nil, tempDir.toPath()).head
        IO.write(out.toFile(), "bar")
        assert(Files.readString(casFile, StandardCharsets.UTF_8) == "foo")
        assert(Files.readString(out, StandardCharsets.UTF_8) == "bar")
        val out2 = cache.syncBlobs(ref :: Nil, tempDir.toPath()).head
        IO.append(out2.toFile(), "+baz")
        assert(Files.readString(casFile, StandardCharsets.UTF_8) == "foo")
        assert(Files.readString(out2, StandardCharsets.UTF_8) == "foo+baz")
        assert(cache.findBlobs(ref :: Nil) == Seq(ref))

  private def supportsPosix(p: Path): Boolean =
    Files.getFileAttributeView(p, classOf[PosixFileAttributeView]) != null

  private def hasWritePermission(p: Path): Boolean =
    Files
      .getPosixFilePermissions(p)
      .asScala
      .exists(
        Set(
          PosixFilePermission.OWNER_WRITE,
          PosixFilePermission.GROUP_WRITE,
          PosixFilePermission.OTHERS_WRITE,
        )
      )

  test("Disk cache stores blobs without write permissions"):
    withDiskCache: cache =>
      val ref = cache.putBlobs(StringVirtualFile1("a.txt", "hello") :: Nil).head
      val casFile = cache.toCasFile(Digest(ref))
      assert(Files.readString(casFile, StandardCharsets.UTF_8) == "hello")
      if supportsPosix(casFile) then assert(!hasWritePermission(casFile))

  test("Disk cache removes write permissions from a blob it verifies"):
    withDiskCache: cache =>
      val blob = StringVirtualFile1("a.txt", "hello")
      val ref: HashedVirtualFileRef = blob
      val casFile = cache.toCasFile(Digest(blob))
      Files.writeString(casFile, "hello", StandardCharsets.UTF_8)
      assert(cache.findBlobs(ref :: Nil) == Seq(ref))
      if supportsPosix(casFile) then assert(!hasWritePermission(casFile))

  test("Disk cache replaces a truncated blob without write permissions"):
    withDiskCache: cache =>
      val blob = StringVirtualFile1("a.txt", "hello")
      val ref: HashedVirtualFileRef = blob
      val casFile = cache.toCasFile(Digest(blob))
      Files.writeString(casFile, "he", StandardCharsets.UTF_8)
      casFile.toFile().setWritable(false)
      cache.putBlobs(blob :: Nil)
      assert(cache.findBlobs(ref :: Nil) == Seq(ref))
      assert(Files.readString(casFile, StandardCharsets.UTF_8) == "hello")

  test("Writing through a synced symlink fails instead of corrupting the CAS blob"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: tempDir =>
        val in = StringVirtualFile1(s"$tempDir/a.txt", "foo")
        val ref = cache.putBlobs(in :: Nil).head
        val casFile = cache.toCasFile(Digest(ref))
        val out = cache.syncBlobs(ref :: Nil, tempDir.toPath()).head
        if Files.isSymbolicLink(out) && supportsPosix(casFile) then
          assert(!hasWritePermission(casFile))
          if !Files.isWritable(casFile) then
            intercept[AccessDeniedException](Files.writeString(out, "bar", StandardCharsets.UTF_8))
        else assert(Files.isWritable(out))
        assert(Files.readString(casFile, StandardCharsets.UTF_8) == "foo")
        assert(cache.findBlobs(ref :: Nil) == Seq(ref))

  test("Disk cache restores a SemanticDB file as a writable copy, replacing a link"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: tempDir =>
        val in = StringVirtualFile1(s"$tempDir/A.scala.semanticdb", "foo")
        val ref = cache.putBlobs(in :: Nil).head
        val casFile = cache.toCasFile(Digest(ref))
        val out = (tempDir / "A.scala.semanticdb").toPath()
        Util.ignoreResult(trySymlink(out, casFile))
        val synced = cache.syncBlobs(ref :: Nil, tempDir.toPath()).head
        assert(synced == out)
        assert(!Files.isSymbolicLink(out), s"$out was linked into the CAS")
        Files.writeString(out, "bar", StandardCharsets.UTF_8)
        assert(Files.readString(casFile, StandardCharsets.UTF_8) == "foo")
        assert(cache.findBlobs(ref :: Nil) == Seq(ref))

  test("A cache hit whose blob is gone from the CAS is a miss"):
    withDiskCache: cache =>
      import sjsonnew.BasicJsonProtocol.*
      IO.withTemporaryDirectory: tempDir =>
        var called = 0
        val blob = StringVirtualFile1(s"$tempDir/a.txt", "2")
        val action: ((Int, Int)) => InternalActionResult[Int] = (a, b) =>
          called += 1
          InternalActionResult(a + b, Seq(blob))
        val config = getCacheConfig(cache, tempDir)
        val v1 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v1 == 2)
        val out = tempDir / "a.txt"
        Files.delete(cache.toCasFile(Digest(blob)))
        val v2 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v2 == 2)
        assert(called == 2, "the task did not rerun although its output blob is gone")
        assert(out.exists() && IO.read(out) == "2")

  test("A cache hit whose blobs a store finds but fails to sync is a miss"):
    withDiskCache: disk =>
      import sjsonnew.BasicJsonProtocol.*
      IO.withTemporaryDirectory: tempDir =>
        // Like the remote store, whose batch read fails when one blob cannot be read.
        var failNextSync = false
        val store = new ActionCacheStore:
          override def storeName: String = "fails-to-sync"
          override def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult] =
            disk.put(request)
          override def get(request: GetActionResultRequest): Either[Throwable, ActionResult] =
            disk.get(request)
          override def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] =
            disk.putBlobs(blobs)
          override def syncBlobs(
              refs: Seq[HashedVirtualFileRef],
              outputDirectory: Path
          ): Seq[Path] =
            if failNextSync then
              failNextSync = false
              throw IOException("failed to read 1 of 2 blobs")
            else disk.syncBlobs(refs, outputDirectory)
          override def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef] =
            disk.findBlobs(refs)
        var called = 0
        val blob = StringVirtualFile1(s"$tempDir/a.txt", "2")
        val action: ((Int, Int)) => InternalActionResult[Int] = (a, b) =>
          called += 1
          InternalActionResult(a + b, Seq(blob))
        val config = getCacheConfig(store, tempDir)
        val v1 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v1 == 2)
        val out = tempDir / "a.txt"
        IO.delete(out)
        failNextSync = true
        val v2 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v2 == 2)
        assert(called == 2, "the task did not rerun although its output was not synced")
        assert(out.exists() && IO.read(out) == "2")

  // Probative where the store links: on APFS it copies, and a copy replaced the dangling link
  // before this change too.
  test("An aggregate store asks a later store only for the blobs an earlier one lacks"):
    withDiskCache: first =>
      withDiskCache: second =>
        IO.withTemporaryDirectory: tempDir =>
          val a = StringVirtualFile1(s"$tempDir/a.txt", "a")
          val b = StringVirtualFile1(s"$tempDir/b.txt", "b")
          first.putBlobs(a :: Nil)
          val refs = second.putBlobs(a :: b :: Nil)
          val asked = scala.collection.mutable.ListBuffer.empty[Seq[String]]
          val recording = new ActionCacheStore:
            override def storeName: String = "recording"
            override def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult] =
              second.put(request)
            override def get(request: GetActionResultRequest): Either[Throwable, ActionResult] =
              second.get(request)
            override def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] =
              second.putBlobs(blobs)
            override def syncBlobs(refs: Seq[HashedVirtualFileRef], outputDirectory: Path) =
              asked += refs.map(_.id)
              second.syncBlobs(refs, outputDirectory)
            override def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef] =
              asked += refs.map(_.id)
              second.findBlobs(refs)
          val aggregate = AggregateActionCacheStore(Seq(first, recording))
          val paths = aggregate.syncBlobs(refs, tempDir.toPath())
          assert(paths == Seq((tempDir / "a.txt").toPath(), (tempDir / "b.txt").toPath()))
          assert(IO.read(tempDir / "a.txt") == "a" && IO.read(tempDir / "b.txt") == "b")
          assert(asked.toList == List(Seq(b.id)), s"asked = $asked")
          asked.clear()
          assert(aggregate.findBlobs(refs) == refs)
          assert(asked.toList == List(Seq(b.id)), s"asked = $asked")

  test("An aggregate store returns what it synced when no store has every blob"):
    withDiskCache: first =>
      withDiskCache: second =>
        IO.withTemporaryDirectory: tempDir =>
          val a = StringVirtualFile1(s"$tempDir/a.txt", "a")
          val b = StringVirtualFile1(s"$tempDir/b.txt", "b")
          val c = StringVirtualFile1(s"$tempDir/c.txt", "c")
          first.putBlobs(a :: Nil)
          second.putBlobs(c :: Nil)
          val refs = Seq[HashedVirtualFileRef](a, b, c)
          val aggregate = AggregateActionCacheStore(Seq(first, second))
          val paths = aggregate.syncBlobs(refs, tempDir.toPath())
          assert(paths == Seq((tempDir / "a.txt").toPath(), (tempDir / "c.txt").toPath()))
          assert(aggregate.findBlobs(refs) == Seq[HashedVirtualFileRef](a, c))

  test("An aggregate store keeps the blobs a store took when another refuses them"):
    withDiskCache: disk =>
      IO.withTemporaryDirectory: tempDir =>
        val a = StringVirtualFile1(s"$tempDir/a.txt", "a")
        val refused = RefusingBlobStore()
        val stored = disk.putBlobs(a :: Nil)
        // Either order: a refusal must not abort the stores that come after it either.
        assert(AggregateActionCacheStore(Seq(disk, refused)).putBlobs(a :: Nil) == stored)
        assert(AggregateActionCacheStore(Seq(refused, disk)).putBlobs(a :: Nil) == stored)
        assert(refused.calls == 2, s"calls = ${refused.calls}")

  test("An aggregate store reports the refusal when no store took the blobs"):
    IO.withTemporaryDirectory: tempDir =>
      val a = StringVirtualFile1(s"$tempDir/a.txt", "a")
      val refused = RefusingBlobStore()
      val aggregate = AggregateActionCacheStore(Seq(refused, RefusingBlobStore()))
      val thrown =
        try
          aggregate.putBlobs(a :: Nil)
          None
        catch case e: RuntimeException => Some(e.getMessage)
      assert(thrown == Some("refused"))

  test("Disk cache syncs a blob over a dangling link"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: tempDir =>
        val in = StringVirtualFile1(s"$tempDir/a.txt", "foo")
        val ref = cache.putBlobs(in :: Nil).head
        val out = (tempDir / "a.txt").toPath()
        if trySymlink(out, (tempDir / "gone").toPath()) then
          val synced = cache.syncBlobs(ref :: Nil, tempDir.toPath()).head
          assert(synced == out)
          assert(Files.readString(out, StandardCharsets.UTF_8) == "foo")
          assertMaterialized(cache, out)

  test("Disk cache never leaves a synced output missing while replacing it"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: tempDir =>
        val in = StringVirtualFile1(s"$tempDir/out/a.jar", "foo")
        val ref = cache.putBlobs(in :: Nil).head
        val out = (tempDir / "out" / "a.jar").toPath()
        val staging = (tempDir / "staging").toPath()
        Files.createDirectories(out.getParent())
        Files.createDirectories(staging)
        @volatile var done = false
        @volatile var missing = 0
        val watcher = new Thread(() =>
          while !done do
            if Files.exists(out, LinkOption.NOFOLLOW_LINKS) then ()
            else missing += 1
        )
        Files.writeString(out, "foo", StandardCharsets.UTF_8)
        watcher.start()
        try
          for i <- 1 to 300 do
            val regular = staging.resolve(s"a$i.jar")
            Files.writeString(regular, "foo", StandardCharsets.UTF_8)
            Files.move(regular, out, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            Util.ignoreResult(cache.syncBlobs(ref :: Nil, tempDir.toPath()))
        finally
          done = true
          watcher.join()
        assert(missing == 0, s"$out was missing $missing times")
        assert(Files.readString(out, StandardCharsets.UTF_8) == "foo")
        assert(Files.list(out.getParent()).iterator().asScala.toList == List(out))

  test("packageDirectory drops a dangling link instead of failing"):
    IO.withTemporaryDirectory: tempDir =>
      val outputDirectory = tempDir.toPath()
      val dir = tempDir / "gen-dir"
      IO.write(dir / "a.txt", "contents A")
      val dangling = (dir / "b.txt").toPath()
      if trySymlink(dangling, (tempDir / "gone").toPath()) then
        val zipVf = ActionCache.packageDirectory(
          binaryFileConverter.toVirtualFile(dir.toPath()),
          binaryFileConverter,
          outputDirectory,
        )
        assert(!Files.exists(dangling, LinkOption.NOFOLLOW_LINKS), "the dangling link survived")
        val zip = new ZipFile(binaryFileConverter.toPath(zipVf).toFile)
        val entries =
          try zip.entries.asScala.map(_.getName).filterNot(_.endsWith("/")).toSet
          finally zip.close()
        assert(entries == Set("gen-dir/a.txt", ActionCache.manifestFileName), s"entries = $entries")

  /** Links `link` to `target`; false where the platform refuses symbolic links. */
  def trySymlink(link: Path, target: Path): Boolean =
    try
      Files.createSymbolicLink(link, target)
      true
    catch case _: IOException | _: UnsupportedOperationException => false

  def testHoldBlob(cache: ActionCacheStore): Unit =
    IO.withTemporaryDirectory: tempDir =>
      val in = StringVirtualFile1(s"$tempDir/a.txt", "foo")
      val hashRefs = cache.putBlobs(in :: Nil)
      assert(hashRefs.size == 1)
      val actual = cache.syncBlobs(hashRefs, tempDir.toPath()).head
      assert(actual.getFileName().toString() == "a.txt")

  final class FailingInputStream(bytes: Array[Byte], failAt: Int) extends InputStream:
    private var index = 0
    override def read(): Int =
      if index == failAt then throw IOException("simulated interrupted write")
      else if index >= bytes.length then -1
      else
        val b = bytes(index) & 0xff
        index += 1
        b

  test("Disk cache re-extracts a dirzip whose directory was deleted"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: tempDir =>
        val outputDirectory = tempDir.toPath()
        val dir = tempDir / "gen-dir"
        IO.write(dir / "a.txt", "contents A")
        IO.write(dir / "b.txt", "contents B")
        val zipVf = ActionCache.packageDirectory(
          binaryFileConverter.toVirtualFile(dir.toPath()),
          binaryFileConverter,
          outputDirectory,
        )
        val refs = cache.putBlobs(Seq(zipVf))
        assert(refs.size == 1)

        cache.syncBlobs(refs, outputDirectory)
        assert((dir / "a.txt").exists && (dir / "b.txt").exists)

        IO.delete(dir)
        assert(!dir.exists)
        cache.syncBlobs(refs, outputDirectory)
        assert((dir / "a.txt").exists, "a.txt not re-extracted after the directory was deleted")
        assert((dir / "b.txt").exists, "b.txt not re-extracted after the directory was deleted")
        assertMaterialized(cache, (dir / "a.txt").toPath)

  test("Disk cache does not re-extract a dirzip whose archive digest already matches"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: tempDir =>
        val outputDirectory = tempDir.toPath()
        val dir = tempDir / "gen-dir"
        IO.write(dir / "a.txt", "contents A")
        val zipVf = ActionCache.packageDirectory(
          binaryFileConverter.toVirtualFile(dir.toPath()),
          binaryFileConverter,
          outputDirectory,
        )
        val refs = cache.putBlobs(Seq(zipVf))

        // packageDirectory leaves a regular file whose digest already matches the blob, so the
        // extracted tree is in sync by construction and syncing must not unpackage it again.
        IO.write(dir / "a.txt", "diverged")
        cache.syncBlobs(refs, outputDirectory)
        assert(IO.read(dir / "a.txt") == "diverged")

  test("Disk cache materializes a digest-matching dirzip from the CAS"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: tempDir =>
        val outputDirectory = tempDir.toPath()
        val dir = tempDir / "gen-dir"
        IO.write(dir / "a.txt", "contents A")
        val zipVf = ActionCache.packageDirectory(
          binaryFileConverter.toVirtualFile(dir.toPath()),
          binaryFileConverter,
          outputDirectory,
        )
        val refs = cache.putBlobs(Seq(zipVf))
        val zipPath = Paths.get(dir.toString + ActionCache.dirZipExt)
        assert(!Files.isSymbolicLink(zipPath), "packageDirectory should leave a regular file")

        cache.syncBlobs(refs, outputDirectory)
        assertMaterialized(cache, zipPath)

  test("Disk cache re-extracts a dirzip whose archive digest differs"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: tempDir =>
        val outputDirectory = tempDir.toPath()
        val dir = tempDir / "gen-dir"
        IO.write(dir / "a.txt", "contents A")
        val zipVf = ActionCache.packageDirectory(
          binaryFileConverter.toVirtualFile(dir.toPath()),
          binaryFileConverter,
          outputDirectory,
        )
        val refs = cache.putBlobs(Seq(zipVf))

        IO.write(Paths.get(dir.toString + ActionCache.dirZipExt).toFile(), "not an archive")
        IO.write(dir / "a.txt", "diverged")
        IO.write(dir / "stray.txt", "stray")
        cache.syncBlobs(refs, outputDirectory)
        assert(IO.read(dir / "a.txt") == "contents A", "diverged file was not restored")
        assert(!(dir / "stray.txt").exists, "stray file was not removed")

  List(true, false).foreach: skipValue =>
    val missing = if skipValue then "task value" else "output file"
    test(s"A restore without an inlined value reruns the task after skipping the $missing"):
      import sjsonnew.BasicJsonProtocol.*
      IO.withTemporaryDirectory: root =>
        val out = root / "out"
        val path = out / "data.txt"
        var skip = false
        var calls = 0
        val cache = new DiskActionCacheStore((root / "store").toPath, fileConverter):
          override def get(req: GetActionResultRequest): Either[Throwable, ActionResult] =
            super.get(req).map(_.withContents(Vector.empty))
          override def syncBlobs(refs: Seq[HashedVirtualFileRef], dir: Path): Seq[Path] =
            if !skip then super.syncBlobs(refs, dir)
            else
              skip = false
              super.syncBlobs(if skipValue then refs.tail else refs.init, dir)
        val config = getCacheConfig(cache, out)
        def build(): Int =
          ActionCache.cache(1, Digest.zero, Digest.zero, tags, config): k =>
            calls += 1
            InternalActionResult(k, Seq(StringVirtualFile1(path.toString, "11")))
        assert(build() == 1)
        Files.delete(path.toPath)
        skip = true
        assert(build() == 1)
        assert(calls == 2)
        assert(IO.read(path) == "11")
        assert(build() == 1)
        assert(calls == 2)

  test("In-memory cache can hold action value"):
    withInMemoryCache(testActionCacheBasic)

  test("Disk cache can hold action value"):
    withDiskCache(testActionCacheBasic)

  def testActionCacheBasic(cache: ActionCacheStore): Unit =
    import sjsonnew.BasicJsonProtocol.*
    var called = 0
    val action: ((Int, Int)) => InternalActionResult[Int] = (a, b) =>
      called += 1
      InternalActionResult(a + b, Nil)
    IO.withTemporaryDirectory: (tempDir) =>
      val config = getCacheConfig(cache, tempDir)
      val v1 =
        ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
      assert(v1 == 2)
      val v2 =
        ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
      assert(v2 == 2)
      // check that the action has been invoked only once
      assert(called == 1)

  test("An empty store list runs the action every time"):
    import sjsonnew.BasicJsonProtocol.*
    var called = 0
    val action: ((Int, Int)) => InternalActionResult[Int] = (a, b) =>
      called += 1
      InternalActionResult(a + b, Nil)
    IO.withTemporaryDirectory: tempDir =>
      val config = getCacheConfig(AggregateActionCacheStore.empty, tempDir)
      val v1 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
      val v2 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
      assert(v1 == 2 && v2 == 2)
      assert(called == 2)
      val summary = config.cacheEventLog.summary.toString
      assert(summary == "cache 0%, 2 onsite tasks", summary)

  test("An empty store list does not hash the action input"):
    import sjsonnew.BasicJsonProtocol.*
    given sjsonnew.HashWriter[Locked] = lockedWriter(Int.MaxValue)
    IO.withTemporaryDirectory: tempDir =>
      val config = getCacheConfig(AggregateActionCacheStore.empty, tempDir)
      val v = ActionCache.cache(Locked(1), Digest.zero, Digest.zero, tags, config)(l =>
        InternalActionResult(l.n, Nil)
      )
      assert(v == 1)

  test("An empty store list leaves a directory unpackaged and drops a stale zip"):
    IO.withTemporaryDirectory: tempDir =>
      val config =
        getCacheConfig(AggregateActionCacheStore.empty, tempDir, converter = binaryFileConverter)
      val dir = tempDir / "classes"
      IO.write(dir / "A.class", "A")
      val zip = ActionCache.dirZipPath(dir.toPath)
      IO.write(zip.toFile, "stale")
      val vf = ActionCache.packageDirectory(binaryFileConverter.toVirtualFile(dir.toPath), config)
      assert(binaryFileConverter.toPath(vf) == dir.toPath)
      assert(!Files.exists(zip), s"$zip survived")

  test("Disk cache can hold action value with blob"):
    withDiskCache(testActionCacheWithBlob)

  def testActionCacheWithBlob(cache: ActionCacheStore): Unit =
    import sjsonnew.BasicJsonProtocol.*
    IO.withTemporaryDirectory: (tempDir) =>
      var called = 0
      val action: ((Int, Int)) => InternalActionResult[Int] = (a, b) =>
        called += 1
        val out = StringVirtualFile1(s"$tempDir/a.txt", (a + b).toString)
        InternalActionResult(a + b, Seq(out))
      val config = getCacheConfig(cache, tempDir)
      val v1 =
        ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
      assert(v1 == 2)
      // ActionResult only contains the reference to the files.
      // To retrieve them, separately call readBlobs or syncBlobs.
      val file1 = tempDir / "a.txt"
      assert(file1.exists())
      val content = IO.read(file1)
      assert(content == "2")

      val v2 =
        ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
      assert(v2 == 2)
      // check that the action has been invoked only once
      assert(called == 1)
  end testActionCacheWithBlob

  test("Disk cache can recover gracefully from invalid JSON"):
    withDiskCache(testActionCacheInvalidJson)

  test("Disk cache caches CompileFailed exceptions"):
    withDiskCache(testCachedCompileFailure)

  test("Disk cache replays compile failures at the current project source path"):
    import sjsonnew.BasicJsonProtocol.given
    withDiskCache: disk =>
      IO.withTemporaryDirectory: tempDir =>
        val relativePath = "src/main/scala/Fixture.scala"
        val rootA = tempDir / "a"
        val rootB = tempDir / "b"
        val sourceA = rootA / relativePath
        val sourceB = rootB / relativePath
        val lineContent = s"val x: Int = \"$sourceA\""
        IO.write(sourceA, lineContent)
        IO.write(sourceB, lineContent)

        def rendered(source: File): String =
          s"\u001b[31m\u001b[31m-- [E007] Type Mismatch Error: $source:1:13 \u001b[0m\u001b[0m\n1 |$lineContent"

        val errors = Vector.newBuilder[String]
        val logger = new Logger:
          override def trace(t: => Throwable): Unit = ()
          override def success(message: => String): Unit = ()
          override def log(level: Level.Value, message: => String): Unit =
            if level == Level.Error then errors += message

        val prefix = "${BASE}/"
        def converterFor(root: File): FileConverter = new FileConverter:
          override def toPath(ref: VirtualFileRef): Path =
            root.toPath.resolve(ref.id.stripPrefix(prefix))
          override def toVirtualFile(path: Path): VirtualFile =
            val relative = root.toPath.relativize(path).toString.replace('\\', '/')
            StringVirtualFile1(s"$prefix$relative", IO.read(path.toFile))

        val sourceId = converterFor(rootA).toVirtualFile(sourceA.toPath).id
        val pos = InterfaceUtil.position(
          Some(1),
          lineContent,
          Some(13),
          Some(13),
          Some(" " * 13),
          Some(sourceId),
          Some(sourceA),
          Some(13),
          Some(14),
          Some(1),
          Some(13),
          Some(1),
          Some(14),
        )
        val problemMessage = "Found: String, Required: Int"
        val otherLocation = rendered(rootA / "Inlined.scala")
        def problem(preview: Option[String]): Problem =
          InterfaceUtil.problem(
            "Test",
            pos,
            problemMessage,
            Severity.Error,
            preview,
            None,
            Nil,
            Nil
          )
        val failure = new CompileFailed:
          override def arguments(): Array[String] = Array.empty
          override def problems(): Array[Problem] =
            Array(problem(Some(rendered(sourceA))), problem(None), problem(Some(otherLocation)))
          override def getMessage(): String = "Compilation failed"
        var called = 0
        val action: String => InternalActionResult[Int] = _ =>
          called += 1
          throw failure

        def run(root: File, source: File): CompileFailed =
          val converter = converterFor(root)
          val config =
            BuildWideCacheConfiguration(disk, root.toPath, converter, logger, CacheEventLog())
          val key = converter.toVirtualFile(source.toPath).id
          try
            ActionCache.cache(key, Digest.zero, Digest.zero, tags, config)(action)
            throw AssertionError("Expected CompileFailed to be thrown")
          catch case e: CompileFailed => e

        run(rootA, sourceA)
        run(rootA, sourceA)
        val sameRootErrors = errors.result()
        errors.clear()
        val replayed = run(rootB, sourceB).problems()
        val fallback = s"$sourceId:1:13: $problemMessage\n$lineContent\n${" " * 13}^"
        val sameRootDisplay = Vector(rendered(sourceA), fallback, otherLocation)
        val movedDisplay = Vector(rendered(sourceB), fallback, fallback)
        val positions = replayed.toVector.map(_.position)
        val positionFiles = positions.map(_.sourceFile.get()).distinct
        val sourceIds = positions.map(_.sourcePath.get()).distinct
        val converter = converterFor(rootB)
        val locations = sourceIds.map(id => converter.toPath(VirtualFileRef.of(id)))
        val lines = positions.map(_.line.get().intValue).distinct
        val endColumns = positions.map(_.endColumn.get().intValue).distinct
        assert(called == 1)
        assert(sameRootErrors == sameRootDisplay)
        assert(errors.result() == movedDisplay)
        assert(positionFiles == Vector(sourceB))
        assert(sourceIds == Vector(sourceId))
        assert(locations == Vector(sourceB.toPath))
        assert(lines == Vector(1))
        assert(endColumns == Vector(14))

  test("Exec log records the store that served a cache hit"):
    import sjsonnew.BasicJsonProtocol.*
    val action: ((Int, Int)) => InternalActionResult[Int] =
      (a, b) => InternalActionResult(a + b, Nil)
    withDiskCache: disk =>
      IO.withTemporaryDirectory: tempDir =>
        val remote = new InMemoryActionCacheStore:
          override def storeName: String = "remote"
        val both = getCacheConfig(AggregateActionCacheStore(Seq(disk, remote)), tempDir)
        ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, getCacheConfig(remote, tempDir))(
          action
        )
        ActionCache.cache((2, 2), Digest.zero, Digest.zero, tags, getCacheConfig(disk, tempDir))(
          action
        )
        val events = withExecLog:
          ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, both)(action)
          ActionCache.cache((2, 2), Digest.zero, Digest.zero, tags, both)(action)
          ActionCache.cache((3, 3), Digest.zero, Digest.zero, tags, both)(action)
        assert(
          events.map(e => (e.cacheHit, e.origin)) == Vector(
            (true, Some("remote")),
            (true, Some("disk")),
            (false, None),
          )
        )

  test("Exec log records the store that served a cached failure"):
    import sjsonnew.BasicJsonProtocol.*
    val failure = new CompileFailed:
      override def arguments(): Array[String] = Array.empty
      override def problems(): Array[Problem] = Array(errorProblem)
      override def getMessage(): String = "Compilation failed"
    val action: ((Int, Int)) => InternalActionResult[Int] = _ => throw failure
    def run(config: BuildWideCacheConfiguration): Unit =
      try ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
      catch case _: CompileFailed => ()
    withDiskCache: disk =>
      IO.withTemporaryDirectory: tempDir =>
        val config = getCacheConfig(disk, tempDir)
        run(config)
        val events = withExecLog(run(config))
        assert(
          events.map(e => (e.cacheHit, e.exitCode, e.origin)) == Vector(
            (true, Some(1), Some("disk"))
          )
        )

  def errorProblem: Problem = new Problem:
    override def category(): String = "Test"
    override def severity(): Severity = Severity.Error
    override def message(): String = "Test error message"
    override def position(): Position = new Position:
      override def line(): Optional[Integer] = Optional.of(1)
      override def lineContent(): String = ""
      override def offset(): Optional[Integer] = Optional.empty()
      override def pointer(): Optional[Integer] = Optional.empty()
      override def pointerSpace(): Optional[String] = Optional.empty()
      override def sourcePath(): Optional[String] = Optional.of("/test/file.scala")
      override def sourceFile(): Optional[java.io.File] = Optional.empty()

  def withExecLog(f: => Unit): Vector[SpawnExec] =
    import sbt.internal.util.codec.SpawnCodec.given
    val records = Vector.newBuilder[String]
    val writer = new PrintWriter(new StringWriter):
      override def println(x: String): Unit = records += x
    val previous = ActionCache.execLog
    ActionCache.execLog = Some(writer)
    try f
    finally ActionCache.execLog = previous
    records.result().map(r => Converter.fromJsonUnsafe[SpawnExec](Parser.parseUnsafe(r)))

  def testActionCacheInvalidJson(cache: DiskActionCacheStore): Unit =
    import sjsonnew.BasicJsonProtocol.*
    var called = 0
    val action: ((Int, Int)) => InternalActionResult[Int] = (a, b) =>
      called += 1
      InternalActionResult(a + b, Nil)
    IO.withTemporaryDirectory: tempDir =>
      val config = getCacheConfig(cache, tempDir)

      val v1 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
      assert(v1 == 2)

      val acFiles = cache.acBase.toFile.listFiles
      assert(acFiles.length == 1)
      IO.write(acFiles.head, "{")

      val v2 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
      assert(v2 == 2)
      // check that the action has been invoked twice
      assert(called == 2)

  def testCachedCompileFailure(cache: DiskActionCacheStore): Unit =
    import sjsonnew.BasicJsonProtocol.*
    var called = 0
    val testProblem = new Problem:
      override def category(): String = "Test"
      override def severity(): Severity = Severity.Error
      override def message(): String = "Test error message"
      override def position(): Position = new Position:
        override def line(): Optional[Integer] = Optional.of(42)
        override def lineContent(): String = "val x = 1"
        override def offset(): Optional[Integer] = Optional.empty()
        override def pointer(): Optional[Integer] = Optional.empty()
        override def pointerSpace(): Optional[String] = Optional.empty()
        override def sourcePath(): Optional[String] = Optional.of("/test/file.scala")
        override def sourceFile(): Optional[java.io.File] = Optional.empty()

    val testException = new CompileFailed:
      override def arguments(): Array[String] = Array.empty
      override def problems(): Array[Problem] = Array(testProblem)
      override def getMessage(): String = "Compilation failed"

    val action: ((Int, Int)) => InternalActionResult[Int] = (a, b) =>
      called += 1
      throw testException
    IO.withTemporaryDirectory: tempDir =>
      val config = getCacheConfig(cache, tempDir)

      // First call should throw and cache the failure
      var caught1: CompileFailed = null
      try
        ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(false, "Expected CompileFailed to be thrown")
      catch case e: CompileFailed => caught1 = e

      assert(caught1 != null)
      assert(called == 1)

      // Second call should throw cached failure without calling action again
      var caught2: CompileFailed = null
      try
        ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(false, "Expected CompileFailed to be thrown")
      catch case e: CompileFailed => caught2 = e

      assert(caught2 != null)
      // Action should NOT have been called again - failure was cached
      assert(called == 1)
      // Verify the cached exception has the same data
      assert(caught2.problems().length == 1)
      assert(caught2.problems()(0).message() == "Test error message")
      assert(caught2.getMessage() == "Compilation failed")
  end testCachedCompileFailure

  test("Disk cache does not cache an environmental (position-less) CompileFailed"):
    withDiskCache(testEnvironmentalCompileFailureNotCached)

  def testEnvironmentalCompileFailureNotCached(cache: DiskActionCacheStore): Unit =
    import sjsonnew.BasicJsonProtocol.*
    var called = 0
    // An I/O write failure surfaced by zinc as a compiler problem: an error with no source position.
    val ioProblem = new Problem:
      override def category(): String = "Test"
      override def severity(): Severity = Severity.Error
      override def message(): String = "error writing Meta$.class: AccessDeniedException"
      override def position(): Position = new Position:
        override def line(): Optional[Integer] = Optional.empty()
        override def lineContent(): String = ""
        override def offset(): Optional[Integer] = Optional.empty()
        override def pointer(): Optional[Integer] = Optional.empty()
        override def pointerSpace(): Optional[String] = Optional.empty()
        override def sourcePath(): Optional[String] = Optional.empty()
        override def sourceFile(): Optional[java.io.File] = Optional.empty()

    val ioException = new CompileFailed:
      override def arguments(): Array[String] = Array.empty
      override def problems(): Array[Problem] = Array(ioProblem)
      override def getMessage(): String = "Compilation failed"

    val action: ((Int, Int)) => InternalActionResult[Int] = (_, _) =>
      called += 1
      throw ioException
    IO.withTemporaryDirectory: tempDir =>
      val config = getCacheConfig(cache, tempDir)

      try
        ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(false, "Expected CompileFailed to be thrown")
      catch case _: CompileFailed => ()
      assert(called == 1)

      // The environment may have healed, so the second call must re-run the action rather than
      // replay a stale cached failure.
      try
        ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(false, "Expected CompileFailed to be thrown")
      catch case _: CompileFailed => ()
      assert(
        called == 2,
        s"environmental failure must not be cached; action should re-run (called=$called)"
      )
  end testEnvironmentalCompileFailureNotCached

  private def writeFailure(msg: String, path: Option[String]): CompileFailed =
    val ioProblem = new Problem:
      override def category(): String = "Test"
      override def severity(): Severity = Severity.Error
      override def message(): String = msg
      override def position(): Position = new Position:
        override def line(): Optional[Integer] = Optional.empty()
        override def lineContent(): String = ""
        override def offset(): Optional[Integer] = Optional.empty()
        override def pointer(): Optional[Integer] = Optional.empty()
        override def pointerSpace(): Optional[String] = Optional.empty()
        override def sourcePath(): Optional[String] = Optional.ofNullable(path.orNull)
        override def sourceFile(): Optional[java.io.File] = Optional.empty()
    new CompileFailed:
      override def arguments(): Array[String] = Array.empty
      override def problems(): Array[Problem] = Array(ioProblem)
      override def getMessage(): String = "Compilation failed"

  private val javaSource = Some("/src/main/java/p/P.java")
  private val javacWriteErrors = Seq(
    "error while writing p.P: could not create parent directories",
    " error: error while writing p.P: could not create parent directories",
  )

  private def failingCalls(cache: DiskActionCacheStore, failure: CompileFailed): Int =
    import sjsonnew.BasicJsonProtocol.*
    var called = 0
    val action: ((Int, Int)) => InternalActionResult[Int] = (_, _) =>
      called += 1
      throw failure
    IO.withTemporaryDirectory: tempDir =>
      val config = getCacheConfig(cache, tempDir)
      for _ <- 1 to 2 do
        try
          ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
          assert(false, "Expected CompileFailed to be thrown")
        catch case _: CompileFailed => ()
    called

  test("Disk cache does not cache a javac write error that has a source position"):
    javacWriteErrors.foreach: msg =>
      withDiskCache: cache =>
        val called = failingCalls(cache, writeFailure(msg, javaSource))
        assert(called == 2, s"javac write error must not be cached: $msg (called=$called)")

  test("Disk cache caches a Scala source error that starts like a write error"):
    withDiskCache: cache =>
      val failure = writeFailure("error writing config: bad value", Some("/src/main/scala/A.scala"))
      val called = failingCalls(cache, failure)
      assert(called == 1, s"source error must stay cached (called=$called)")

  test("A position-less failure cached by an older sbt is not replayed and is cured by a re-run"):
    withDiskCache: cache =>
      val failure = writeFailure("error writing Meta$.class: AccessDeniedException", None)
      testLegacyPoisonedFailureCured(cache, failure)

  test("A javac write error cached by an older sbt is not replayed and is cured by a re-run"):
    withDiskCache: cache =>
      testLegacyPoisonedFailureCured(cache, writeFailure(javacWriteErrors.head, javaSource))

  def testLegacyPoisonedFailureCured(
      cache: DiskActionCacheStore,
      ioException: CompileFailed
  ): Unit =
    import sjsonnew.BasicJsonProtocol.*
    import sjsonnew.support.scalajson.unsafe.{ CompactPrinter, Converter }
    var called = 0
    val action: ((Int, Int)) => InternalActionResult[Int] = (a, b) =>
      called += 1
      InternalActionResult(a + b, Nil)
    IO.withTemporaryDirectory: tempDir =>
      val config = getCacheConfig(cache, tempDir)

      // Write the poisoned entry exactly the way sbt cached failures before the gate existed.
      val digest = ActionCache.mkInput((1, 1), Digest.zero, Digest.zero, config.cacheVersion)
      val json = Converter.toJsonUnsafe(CachedCompileFailure.fromException(ioException))
      val failureFile = StringVirtualFile1(ActionCache.mkValuePath(digest), CompactPrinter(json))
      cache.put(
        UpdateActionResultRequest(
          digest,
          Vector(failureFile),
          exitCode = ActionCache.failureExitCode
        )
      )

      // The poison must not replay: the action runs and succeeds.
      val v1 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
      assert(v1 == 2)
      assert(called == 1, s"poisoned failure must not replay; action should run (called=$called)")

      // The success overwrites the poison: the next call is a cache hit.
      val v2 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
      assert(v2 == 2)
      assert(called == 1, s"expected a success cache hit after the cure (called=$called)")
  end testLegacyPoisonedFailureCured

  test("A file vanishing after its blob is stored no longer breaks the cache write"):
    withDiskCache: cache =>
      import sjsonnew.BasicJsonProtocol.*
      var called = 0
      IO.withTemporaryDirectory: tempDir =>
        val config = getCacheConfig(cache, tempDir)
        val goodHash = Digest.sha256Hash("hello".getBytes(StandardCharsets.UTF_8)).contentHashStr
        val casFile = cache.toCasFile(Digest(s"$goodHash/5"))
        // Models the reported race: the backing file vanishes the moment its blob reaches the
        // CAS (the concurrent winner's syncFile swap), so any later stat throws.
        val vanishing = new xsbti.BasicVirtualFileRef(s"$tempDir/out.jar") with VirtualFile:
          private def maybeThrow[A](a: A): A =
            if Files.exists(casFile) then throw new NoSuchFileException(id) else a
          override def contentHash: Long = 0L
          override def sizeBytes: Long = maybeThrow(5L)
          override def contentHashStr: String = maybeThrow(goodHash)
          override def input: java.io.InputStream =
            new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8))
        val action: ((Int, Int)) => InternalActionResult[Int] = (a, b) =>
          called += 1
          InternalActionResult(a + b, Seq(vanishing))
        val v1 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v1 == 2)
        assert(called == 1)
        val v2 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v2 == 2)
        assert(called == 1, s"expected a cache hit: the write must have succeeded (called=$called)")

  test("A file already missing at the cache write degrades to an uncached task"):
    withDiskCache: cache =>
      import sjsonnew.BasicJsonProtocol.*
      var called = 0
      IO.withTemporaryDirectory: tempDir =>
        val config = getCacheConfig(cache, tempDir)
        val gone = new xsbti.BasicVirtualFileRef(s"$tempDir/out.jar") with VirtualFile:
          override def contentHash: Long = throw new NoSuchFileException(id)
          override def sizeBytes: Long = throw new NoSuchFileException(id)
          override def contentHashStr: String = throw new NoSuchFileException(id)
          override def input: java.io.InputStream = throw new NoSuchFileException(id)
        val action: ((Int, Int)) => InternalActionResult[Int] = (a, b) =>
          called += 1
          InternalActionResult(a + b, Seq(gone))
        val v1 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v1 == 2)
        assert(called == 1)
        val v2 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v2 == 2)
        assert(called == 2, "a degraded cache write must mean a cache miss on the next run")

  test("put materializes output refs so serialization does no file I/O"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: tempDir =>
        @volatile var vanished = false
        val goodHash = Digest.sha256Hash("hello".getBytes(StandardCharsets.UTF_8)).contentHashStr
        val ref = new xsbti.BasicVirtualFileRef(s"$tempDir/out.jar") with VirtualFile:
          private def maybeThrow[A](a: A): A =
            if vanished then throw new NoSuchFileException(id) else a
          override def contentHash: Long = 0L
          override def sizeBytes: Long = maybeThrow(5L)
          override def contentHashStr: String = maybeThrow(goodHash)
          override def input: java.io.InputStream =
            new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8))
        val stored =
          cache.put(UpdateActionResultRequest(Digest.dummy(42L), Vector(ref), exitCode = 0)) match
            case Right(r) => r.outputFiles.head
            case Left(e)  => throw new AssertionError(s"put failed: $e", e)
        vanished = true
        assert(stored.id == ref.id)
        assert(
          stored.contentHashStr == goodHash && stored.sizeBytes == 5L,
          "stored ref must not re-stat the file"
        )

  test("Restore preserves the last-modified time through the CAS round-trip"):
    withDiskCache: cache =>
      import sjsonnew.BasicJsonProtocol.*
      IO.withTemporaryDirectory: tempDir =>
        val outPath = (tempDir / "a.txt").toPath
        val midnightUTC = java.nio.file.attribute.FileTime.from(
          java.time.Instant.parse("2026-08-01T00:00:00Z")
        )
        val action: ((Int, Int)) => InternalActionResult[Int] = (a, b) =>
          Files.writeString(outPath, "foo")
          Files.setLastModifiedTime(outPath, midnightUTC)
          InternalActionResult(a + b, Seq(binaryConverter.toVirtualFile(outPath)))
        val config = getCacheConfig(cache, tempDir, converter = binaryConverter)
        val v1 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v1 == 2)
        val actual = Files.getLastModifiedTime(outPath)
        assert(
          actual == midnightUTC,
          s"expected the file's mtime to survive the CAS round-trip unchanged " +
            s"(wrote $midnightUTC, but after caching it reads $actual)"
        )

  test("A successful task whose value fails to serialize returns it uncached"):
    withDiskCache: cache =>
      var called = 0
      // Pins the value-serialization leg of the NonFatal recovery introduced in #9488, which
      // had no test: a codec that always throws, standing in for any serialization failure
      // during the cache write of a succeeded task.
      given sjsonnew.JsonFormat[Unserializable] = new sjsonnew.JsonFormat[Unserializable]:
        override def write[J](obj: Unserializable, builder: sjsonnew.Builder[J]): Unit =
          sjsonnew.serializationError("Unserializable is unserializable")
        override def read[J](
            jsOpt: Option[J],
            unbuilder: sjsonnew.Unbuilder[J]
        ): Unserializable = Unserializable(0)
      import sjsonnew.BasicJsonProtocol.*
      val action: ((Int, Int)) => InternalActionResult[Unserializable] = (a, b) =>
        called += 1
        InternalActionResult(Unserializable(a + b), Nil)
      IO.withTemporaryDirectory: tempDir =>
        val config = getCacheConfig(cache, tempDir)
        val v1 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v1 == Unserializable(2))
        assert(called == 1)
        val v2 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v2 == Unserializable(2))
        assert(called == 2, "a degraded cache write must mean a cache miss on the next run")

  test("Cache falls back to recompute when syncBlobs throws FileNotFoundException"):
    withDiskCache(testSyncBlobsThrowsFallback)

  def testSyncBlobsThrowsFallback(underlying: DiskActionCacheStore): Unit =
    import sjsonnew.BasicJsonProtocol.*
    var called = 0
    val action: ((Int, Int)) => InternalActionResult[Int] = (a, b) =>
      called += 1
      InternalActionResult(a + b, Nil)
    class ThrowingSyncStore extends AbstractActionCacheStore:
      override def storeName: String = "throwing-sync"
      override def get(request: GetActionResultRequest): Either[Throwable, ActionResult] =
        underlying.get(request)
      override def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult] =
        underlying.put(request)
      override def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] =
        underlying.putBlobs(blobs)
      override def syncBlobs(refs: Seq[HashedVirtualFileRef], outputDirectory: Path): Seq[Path] =
        throw new java.io.FileNotFoundException("simulated missing CAS entry")
      override def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef] =
        underlying.findBlobs(refs)
    IO.withTemporaryDirectory: tempDir =>
      val config = getCacheConfig(ThrowingSyncStore(), tempDir)
      val v1 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
      assert(v1 == 2)
      assert(called == 1)
      val v2 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
      assert(v2 == 2)
      assert(called == 2)
  end testSyncBlobsThrowsFallback

  test(
    "readFromSymlink fast path falls back to recompute when syncBlobs throws FileNotFoundException"
  ):
    IO.withTemporaryDirectory: cacheDir =>
      IO.withTemporaryDirectory: outputDir =>
        testReadFromSymlinkFallback(cacheDir, outputDir)

  def testReadFromSymlinkFallback(cacheDir: File, outputDir: File): Unit =
    import sjsonnew.BasicJsonProtocol.*
    val absConverter: FileConverter = new FileConverter:
      override def toPath(ref: VirtualFileRef): Path = outputDir.toPath.resolve(ref.id)
      override def toVirtualFile(path: Path): VirtualFile =
        val content = if Files.isRegularFile(path) then new String(Files.readAllBytes(path)) else ""
        StringVirtualFile1(path.toString, content)
    val diskCache = DiskActionCacheStore(cacheDir.toPath, absConverter)
    var called = 0
    val action: Unit => InternalActionResult[Int] = _ =>
      called += 1
      InternalActionResult(42, Nil)
    val logger = new Logger:
      override def trace(t: => Throwable): Unit = ()
      override def success(message: => String): Unit = ()
      override def log(level: Level.Value, message: => String): Unit = ()
    val config1 =
      BuildWideCacheConfiguration(
        diskCache,
        outputDir.toPath,
        absConverter,
        logger,
        CacheEventLog()
      )
    val v1 = ActionCache.cache((), Digest.zero, Digest.zero, tags, config1)(action)
    assert(v1 == 42)
    assert(called == 1)
    class ThrowingSyncStore extends AbstractActionCacheStore:
      override def storeName: String = "throwing-sync"
      override def get(request: GetActionResultRequest): Either[Throwable, ActionResult] =
        diskCache.get(request)
      override def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult] =
        diskCache.put(request)
      override def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] =
        diskCache.putBlobs(blobs)
      override def syncBlobs(refs: Seq[HashedVirtualFileRef], outputDirectory: Path): Seq[Path] =
        throw new java.io.FileNotFoundException("simulated missing CAS entry")
      override def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef] =
        diskCache.findBlobs(refs)
    val config2 =
      BuildWideCacheConfiguration(
        ThrowingSyncStore(),
        outputDir.toPath,
        absConverter,
        logger,
        CacheEventLog()
      )
    val v2 = ActionCache.cache((), Digest.zero, Digest.zero, tags, config2)(action)
    assert(v2 == 42)
    assert(called == 2)
  end testReadFromSymlinkFallback

  test("packageDirectory is safe when many threads package the same directory concurrently"):
    IO.withTemporaryDirectory: tmp =>
      val root = tmp.toPath
      val classesDir = root.resolve("classes")
      Files.createDirectories(classesDir)
      Files.writeString(classesDir.resolve("A.class"), "compiled")
      val classesPathStr = classesDir.toString
      val dirRef = VirtualFileRef.of(classesPathStr)
      val conv = new FileConverter:
        override def toPath(ref: VirtualFileRef): Path = Paths.get(ref.id)
        override def toVirtualFile(path: Path): VirtualFile =
          val content =
            if Files.isRegularFile(path) then
              new String(Files.readAllBytes(path), StandardCharsets.UTF_8)
            else ""
          StringVirtualFile1(path.toString, content)
      val threadCount = 64
      val barrier = new CyclicBarrier(threadCount)
      val pool: ExecutorService = Executors.newFixedThreadPool(threadCount)
      try
        val tasks =
          for _ <- 1 to threadCount yield pool.submit: () =>
            barrier.await(30, TimeUnit.SECONDS)
            ActionCache.packageDirectory(dirRef, conv, root)
        tasks.foreach(_.get(60, TimeUnit.SECONDS))
        val zipPath = Paths.get(classesPathStr + ActionCache.dirZipExt)
        assert(Files.isRegularFile(zipPath))
        assert(Files.size(zipPath) > 0L)
      finally pool.shutdown()

  // See https://github.com/sbt/sbt/issues/9349. With a warm cache, deleting the output tree
  // out-of-band must not break the next build: restore recreates the missing parent directories.
  test("Restore recreates a deleted output directory (direct blob)"):
    IO.withTemporaryDirectory: cacheDir =>
      IO.withTemporaryDirectory: outDir =>
        val conv = fileConverter
        val cache = DiskActionCacheStore(cacheDir.toPath, conv)
        val nested = outDir.toPath.resolve("classes/pkg/A.txt")
        val blob = StringVirtualFile1(nested.toString, "compiled")
        val refs = cache.putBlobs(Seq(blob))
        cache.syncBlobs(refs, outDir.toPath)
        assert(Files.exists(nested), "first sync should create the file")
        IO.delete(outDir.toPath.resolve("classes").toFile())
        assert(!Files.exists(nested.getParent))
        cache.syncBlobs(refs, outDir.toPath)
        assert(Files.exists(nested), "restore must recreate the deleted parent + file")

  test("Restore recreates a deleted output directory on a cache hit (dirzip)"):
    import sjsonnew.BasicJsonProtocol.*
    IO.withTemporaryDirectory: cacheDir =>
      IO.withTemporaryDirectory: outDir =>
        val conv = binaryConverter
        val cache = DiskActionCacheStore(cacheDir.toPath, conv)
        val classesDir = outDir.toPath.resolve("classes")
        val classFile = classesDir.resolve("pkg/A.class")
        var called = 0
        val action: Unit => InternalActionResult[Int] = _ =>
          called += 1
          Files.createDirectories(classFile.getParent)
          Files.writeString(classFile, "compiled")
          val dirzip =
            ActionCache.packageDirectory(
              VirtualFileRef.of(classesDir.toString),
              conv,
              outDir.toPath
            )
          InternalActionResult(1, Seq(dirzip))
        val config = getCacheConfig(cache, outDir, converter = conv)
        val v1 = ActionCache.cache((), Digest.zero, Digest.zero, tags, config)(action)
        assert(v1 == 1)
        assert(called == 1)
        assert(Files.exists(classFile))
        IO.delete(outDir.toPath.toFile())
        assert(!Files.exists(classesDir))
        val v2 = ActionCache.cache((), Digest.zero, Digest.zero, tags, config)(action)
        assert(v2 == 1)
        assert(
          Files.exists(classFile),
          s"class file must be restored after output dir deletion (called=$called)"
        )

  // A genuinely broken restore (syncFile write fails) must degrade to the onsite task rather than
  // being silently swallowed by syncBlobs, which would report a cache hit with incomplete outputs.
  test("Restore degrades to onsite recompute when materialising throws NoSuchFileException"):
    testBrokenRestoreDegrades(r => new NoSuchFileException(r.toString))

  test("Restore degrades to onsite recompute when materialising throws a non-IOException"):
    testBrokenRestoreDegrades(_ => new RuntimeException("disk exploded"))

  def testBrokenRestoreDegrades(mkError: HashedVirtualFileRef => Throwable): Unit =
    import sjsonnew.BasicJsonProtocol.*
    IO.withTemporaryDirectory: cacheDir =>
      IO.withTemporaryDirectory: outDir =>
        val broken = new DiskActionCacheStore(cacheDir.toPath, fileConverter):
          override def syncFile(
              ref: HashedVirtualFileRef,
              casFile: Path,
              outputDirectory: Path,
          ): Path = throw mkError(ref)
        var called = 0
        val action: ((Int, Int)) => InternalActionResult[Int] = (a, b) =>
          called += 1
          val out = StringVirtualFile1(s"$outDir/a.txt", (a + b).toString)
          InternalActionResult(a + b, Seq(out))
        val config = getCacheConfig(broken, outDir)
        val v1 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v1 == 2)
        assert(called == 1)
        val v2 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config)(action)
        assert(v2 == 2)
        assert(called == 2, s"broken restore must degrade to onsite recompute (called=$called)")
  end testBrokenRestoreDegrades

  test("Changing cacheVersion invalidates the cache"):
    withDiskCache(testCacheVersionInvalidation)

  def testCacheVersionInvalidation(cache: ActionCacheStore): Unit =
    import sjsonnew.BasicJsonProtocol.*
    var called = 0
    val action: ((Int, Int)) => InternalActionResult[Int] = (a, b) =>
      called += 1
      InternalActionResult(a + b, Nil)
    IO.withTemporaryDirectory: tempDir =>
      val config0 = getCacheConfig(cache, tempDir)
      // First call: computes the result
      val v1 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config0)(action)
      assert(v1 == 2)
      assert(called == 1)
      // Second call with same config: hits cache
      val v2 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config0)(action)
      assert(v2 == 2)
      assert(called == 1)
      // Third call with different cacheVersion: cache miss, recomputes
      val config1 = getCacheConfig(cache, tempDir, cacheVersion = 1L)
      val v3 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config1)(action)
      assert(v3 == 2)
      assert(called == 2)
      // Fourth call with same cacheVersion=1: hits cache again
      val v4 = ActionCache.cache((1, 1), Digest.zero, Digest.zero, tags, config1)(action)
      assert(v4 == 2)
      assert(called == 2)
  end testCacheVersionInvalidation

  // Adversarial cache entries: a poisoned shared/remote cache must not escape the output
  // directory (zip-slip / path traversal) or restore blobs whose bytes do not match their
  // content address (cache poisoning).

  private def poisonBlob(cache: DiskActionCacheStore, content: String): (String, Long) =
    val bytes = content.getBytes(StandardCharsets.UTF_8)
    val hashStr = Digest.sha256Hash(bytes).contentHashStr
    val ref = HashedVirtualFileRef.of("blob", hashStr, bytes.length.toLong)
    val casFile = cache.toCasFile(Digest(ref))
    Files.write(casFile, bytes)
    (hashStr, bytes.length.toLong)

  test("Security (path traversal): a relative ref escaping the output dir is refused"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: outDir =>
        val (hashStr, size) = poisonBlob(cache, "pwned")
        val evil = HashedVirtualFileRef.of("../escape.txt", hashStr, size)
        val escaped = outDir.toPath.resolveSibling("escape.txt")
        intercept[IOException](cache.syncBlobs(Seq(evil), outDir.toPath))
        assert(!Files.exists(escaped), s"path traversal wrote outside the output dir: $escaped")

  test("Security (path traversal): an absolute ref outside the output dir is refused"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: outDir =>
        IO.withTemporaryDirectory: elsewhere =>
          val (hashStr, size) = poisonBlob(cache, "pwned")
          val target = elsewhere.toPath.resolve("escape.txt")
          val evil = HashedVirtualFileRef.of(target.toString, hashStr, size)
          intercept[IOException](cache.syncBlobs(Seq(evil), outDir.toPath))
          assert(!Files.exists(target), s"absolute path traversal wrote to $target")

  test("Security (cache poisoning): a blob whose bytes mismatch its digest is not restored"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: outDir =>
        val bytes = "expected".getBytes(StandardCharsets.UTF_8)
        val hashStr = Digest.sha256Hash(bytes).contentHashStr
        val ref = HashedVirtualFileRef.of("out.txt", hashStr, bytes.length.toLong)
        // Write tampered content under the correct content-addressed name.
        Files.write(cache.toCasFile(Digest(ref)), "tampered".getBytes(StandardCharsets.UTF_8))
        assert(cache.findBlobs(Seq(ref)).isEmpty, "a digest-mismatched blob must not be found")
        assert(
          cache.syncBlobs(Seq(ref), outDir.toPath).isEmpty,
          "a digest-mismatched blob must not be restored"
        )
        assert(!Files.exists(outDir.toPath.resolve("out.txt")))

  test("Local path puts are not verified, but a digest-mismatched blob is never served"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: tempDir =>
        val digest = Digest.sha256Hash("expected".getBytes(StandardCharsets.UTF_8))
        val local = (tempDir / "out.txt").toPath
        Files.write(local, "tampered".getBytes(StandardCharsets.UTF_8))
        cache.putBlob(local, digest)
        val ref = HashedVirtualFileRef.of("out.txt", digest.contentHashStr, digest.sizeBytes)
        assert(cache.findBlobs(Seq(ref)).isEmpty, "an unverified put must not be stamped complete")

  test("Security (remote poisoning): putBlob rejects a stream whose bytes mismatch its digest"):
    withDiskCache: cache =>
      val digest = Digest.sha256Hash("expected".getBytes(StandardCharsets.UTF_8))
      val casFile = cache.toCasFile(digest)
      // A malicious/MITM'd cache server returns the requested digest but tampered bytes.
      val tampered = new ByteArrayInputStream("tampered".getBytes(StandardCharsets.UTF_8))
      intercept[IOException](cache.putBlob(tampered, digest))
      assert(!Files.exists(casFile), "tampered bytes must not remain in the CAS")

  // A build that may read a cache but not write it has to stop before the network, not collect a
  // rejection per cold task, so put must not reach the wrapped store at all.
  test("A read-only store serves reads and drops writes"):
    withDiskCache: disk =>
      IO.withTemporaryDirectory: outDir =>
        val blob = StringVirtualFile1(s"$outDir/a.txt", "hello")
        val ref: HashedVirtualFileRef = blob
        val store = ReadOnlyCacheStore(disk)
        val request = UpdateActionResultRequest(Digest.zero, Vector(blob), exitCode = 0)
        assert(store.put(request).isLeft)
        assert(store.putBlobs(Seq(blob)).isEmpty)
        assert(disk.findBlobs(Seq(ref)).isEmpty)
        // Reads keep working, which is the whole point of the wrapper.
        disk.putBlobs(Seq(blob))
        assert(store.findBlobs(Seq(ref)) == Seq(ref))
        assert(store.syncBlobs(Seq(ref), outDir.toPath).nonEmpty)
        assert(store.storeName == disk.storeName)

  // An action result recorded for blobs that did not land is an entry its own key cannot be
  // served from, so a store that drops blobs has to fail rather than report a shorter list.
  test("putBlobsIfNeeded fails when a blob did not land"):
    class DroppingStore extends AbstractActionCacheStore:
      override def storeName: String = "dropping"
      override def get(request: GetActionResultRequest): Either[Throwable, ActionResult] =
        Left(notFound)
      override def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult] =
        Left(notFound)
      override def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] = Nil
      override def syncBlobs(refs: Seq[HashedVirtualFileRef], outputDirectory: Path): Seq[Path] =
        Nil
      override def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef] = Nil
    val message =
      try
        DroppingStore().putBlobsIfNeeded(Seq(StringVirtualFile1("a.txt", "hello")))
        "no exception"
      catch case e: IOException => e.getMessage
    assert(message.contains("failed to store 1 of 1 blobs"), message)

  // StringVirtualFile1, like MappedVirtualFile, neither equals nor hashes like the plain refs a
  // remote store returns, which from five blobs on made every uploaded blob count as missing.
  test("putBlobsIfNeeded counts uploaded blobs whose refs are a different class"):
    class PlainRefStore(present: Set[String]) extends AbstractActionCacheStore:
      override def storeName: String = "plain-ref"
      override def get(request: GetActionResultRequest): Either[Throwable, ActionResult] =
        Left(notFound)
      override def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult] =
        Left(notFound)
      override def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] =
        blobs.map(b => HashedVirtualFileRef.of(b.id, b.contentHashStr, b.sizeBytes))
      override def syncBlobs(refs: Seq[HashedVirtualFileRef], outputDirectory: Path): Seq[Path] =
        Nil
      override def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef] =
        refs.filter(r => present(r.id))
    val blobs = (1 to 6).map(i => StringVirtualFile1(s"f$i.txt", s"content $i"))
    val ids = blobs.map(_.id)
    assert(PlainRefStore(Set.empty).putBlobsIfNeeded(blobs).map(_.id) == ids)
    assert(PlainRefStore(Set("f1.txt", "f4.txt")).putBlobsIfNeeded(blobs).map(_.id) == ids)

  test("putBlobsIfNeeded names the blobs that did not land, with the store's reasons"):
    class ReasonStore extends AbstractActionCacheStore:
      override def storeName: String = "reasons"
      override def get(request: GetActionResultRequest): Either[Throwable, ActionResult] =
        Left(notFound)
      override def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult] =
        Left(notFound)
      override def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] = Nil
      override private[sbt] def putBlobsWithReasons(blobs: Seq[VirtualFile]) =
        (blobs.take(1), Map("f2.txt" -> "code 7: denied"))
      override def syncBlobs(refs: Seq[HashedVirtualFileRef], outputDirectory: Path): Seq[Path] =
        Nil
      override def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef] = Nil
    val blobs = (1 to 8).map(i => StringVirtualFile1(s"f$i.txt", s"content $i"))
    val message =
      try
        ReasonStore().putBlobsIfNeeded(blobs)
        "no exception"
      catch case e: IOException => e.getMessage
    assert(
      message == "failed to store 7 of 8 blobs: f2.txt (code 7: denied), f3.txt (not stored), " +
        "f4.txt (not stored), f5.txt (not stored), f6.txt (not stored), and 2 more",
      message
    )

  test("Disk cache recovers when the cache directory is deleted mid-session"):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: outDir =>
        val blob = StringVirtualFile1(s"$outDir/a.txt", "hello")
        val ref: HashedVirtualFileRef = blob
        cache.putBlobs(Seq(blob))
        IO.delete(cache.casBase.toFile.getParentFile)
        assert(cache.findBlobs(Seq(ref)).isEmpty)
        cache.putBlobs(Seq(blob))
        assert(cache.findBlobs(Seq(ref)) == Seq(ref))
        assert(cache.syncBlobs(Seq(ref), outDir.toPath).nonEmpty)

  test(
    "Security (remote poisoning): putBlobInternal rejects a file whose bytes mismatch its digest"
  ):
    withDiskCache: cache =>
      IO.withTemporaryDirectory: tempDir =>
        val digest = Digest.sha256Hash("expected".getBytes(StandardCharsets.UTF_8))
        val casFile = cache.toCasFile(digest)
        val downloaded = (tempDir / "downloaded").toPath
        Files.write(downloaded, "tampered".getBytes(StandardCharsets.UTF_8))
        intercept[IOException](cache.putBlobInternal(downloaded, digest))
        assert(!Files.exists(casFile), "tampered bytes must not remain in the CAS")

  def withInMemoryCache(f: InMemoryActionCacheStore => Unit): Unit =
    val cache = InMemoryActionCacheStore()
    f(cache)

  def withDiskCache(f: DiskActionCacheStore => Unit): Unit =
    IO.withTemporaryDirectory(
      { tempDir0 =>
        val tempDir = tempDir0.toPath
        val cache = DiskActionCacheStore(tempDir, fileConverter)
        f(cache)
      },
      keepDirectory = false
    )

  def assertMaterialized(cache: DiskActionCacheStore, p: Path): Unit =
    if Util.isApfs(cache.casBase) then
      assert(!Files.isSymbolicLink(p), s"$p was symlinked instead of copied")
    else assert(Files.isSymbolicLink(p), s"$p was not symlinked into the CAS")

  def getCacheConfig(
      cache: ActionCacheStore,
      outputDir: File,
      cacheVersion: Long = 0L, // scruff: ignore(no_default_param)
      converter: FileConverter = fileConverter, // scruff: ignore(no_default_param)
  ): BuildWideCacheConfiguration =
    val logger = new Logger:
      override def trace(t: => Throwable): Unit = ()
      override def success(message: => String): Unit = ()
      override def log(level: Level.Value, message: => String): Unit = ()
    BuildWideCacheConfiguration(
      cache,
      outputDir.toPath(),
      converter,
      logger,
      CacheEventLog(),
      CacheImplicits.defaultLocalDigestCacheByteSize,
      cacheVersion,
    )

  // The String-based fileConverter mangles binary blobs (zips).
  def binaryFileConverter = new FileConverter:
    override def toPath(ref: VirtualFileRef): Path = Paths.get(ref.id)
    override def toVirtualFile(path: Path): VirtualFile =
      val bytes =
        if Files.isRegularFile(path) then Files.readAllBytes(path) else Array.empty[Byte]
      new xsbti.BasicVirtualFileRef(path.toString) with VirtualFile:
        override def contentHash: Long = sbt.util.HashUtil.xxhash64(bytes)
        override def sizeBytes: Long = bytes.length.toLong
        override def contentHashStr: String = Digest.sha256Hash(bytes).contentHashStr
        override def input: InputStream = new ByteArrayInputStream(bytes)

  def fileConverter = new FileConverter:
    override def toPath(ref: VirtualFileRef): Path = Paths.get(ref.id)
    override def toVirtualFile(path: Path): VirtualFile =
      val content = if Files.isRegularFile(path) then new String(Files.readAllBytes(path)) else ""
      StringVirtualFile1(path.toString, content)

  // A converter whose VirtualFiles read raw bytes off disk, so binary blobs (e.g. dirzips) survive
  // the put/sync round-trip instead of being mangled by a String round-trip.
  def binaryConverter = new FileConverter:
    override def toPath(ref: VirtualFileRef): Path = Paths.get(ref.id)
    override def toVirtualFile(path: Path): VirtualFile = DiskVirtualFile(path.toString)

  /** Stands in for a remote store that reports a refused upload rather than a short list. */
  final class RefusingBlobStore extends AbstractActionCacheStore:
    var calls = 0

    override def storeName: String = "refusing"

    override def get(request: GetActionResultRequest): Either[Throwable, ActionResult] =
      Left(notFound)

    override def put(request: UpdateActionResultRequest): Either[Throwable, ActionResult] =
      Left(notFound)

    override def findBlobs(refs: Seq[HashedVirtualFileRef]): Seq[HashedVirtualFileRef] = Nil

    override def putBlobs(blobs: Seq[VirtualFile]): Seq[HashedVirtualFileRef] =
      calls += 1
      throw RuntimeException("refused")

    override def syncBlobs(refs: Seq[HashedVirtualFileRef], outputDirectory: Path): Seq[Path] = Nil
  end RefusingBlobStore

  final class DiskVirtualFile(path: String)
      extends xsbti.BasicVirtualFileRef(path)
      with VirtualFile
      with PathBasedFile:
    private def bytes: Array[Byte] =
      if Files.isRegularFile(Paths.get(path)) then Files.readAllBytes(Paths.get(path))
      else Array.emptyByteArray
    override def contentHash: Long = HashUtil.xxhash64(bytes)
    override def sizeBytes: Long = bytes.length.toLong
    override def contentHashStr: String = Digest.sha256Hash(bytes).contentHashStr
    override def input: InputStream = new java.io.ByteArrayInputStream(bytes)
    override def toPath(): Path = Paths.get(path)
end ActionCacheTest
