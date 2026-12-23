/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package internal

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.util.ArrayList
import java.util.concurrent.{ ConcurrentHashMap, Semaphore }
import java.util.zip.ZipFile
import org.scalasbt.shadedgson.com.google.gson.JsonParser
import sbt.Keys.*
import sbt.internal.util.Attributed.data
import sbt.internal.worker1.{ FilePath, RunInfo, TestInfo, WorkerMain }
import sbt.testing.{ Fingerprint, Framework, Runner, Task as TestTask, TaskDef }
import sbt.util.{ ActionCache, BuildWideCacheConfiguration, CacheImplicits, CacheLevelTag, Digest }
import CacheImplicits.given
import xsbti.{ FileConverter, HashedVirtualFileRef }
import scala.collection.concurrent.TrieMap
import scala.concurrent.{ Await, Future, Promise }
import scala.concurrent.duration.Duration
import scala.jdk.CollectionConverters.*
import scala.sys.process.Process
import scala.util.{ Random, Try, Using }

/** Loads test framework metadata in a worker JVM so forked tests never load frameworks into sbt. */
private[sbt] object ForkedTestFrameworks:
  private val permits = Semaphore(4)
  private val cache = ConcurrentHashMap[Seq[String], Future[String]]()
  private val jarEntries = TrieMap.empty[(String, String), Boolean]
  private val codeDigest =
    Digest.sha256Hash("ForkedTestFrameworks.v1".getBytes(StandardCharsets.UTF_8))
  private val gson = WorkerMain.mkGson()

  def task: Def.Initialize[Task[Map[TestFramework, Framework]]] = Def.task:
    discover(
      testFrameworks.value,
      data(fullClasspath.value),
      fileConverter.value,
      forkOptions.value.withRunJVMOptions(Vector.empty).withEnvVars(Map.empty),
      Def.cacheConfiguration.value,
    )

  def discover(
      frameworks: Seq[TestFramework],
      cp: Seq[HashedVirtualFileRef],
      converter: FileConverter,
      fo: ForkOptions,
      config: BuildWideCacheConfiguration,
  ): Map[TestFramework, Framework] =
    val entries = cp.map(vf => (converter.toPath(vf), vf.contentHashStr()))
    val jars = entries
      .collect:
        case (p, h) if h.nonEmpty && Files.isRegularFile(p) => h
      .toSet
    def query(tf: TestFramework) = load(request(tf, cp, converter, fo))
    frameworks.distinct
      .flatMap: tf =>
        entries
          .find(contains(tf))
          .flatMap: (path, hash) =>
            val info =
              if hash.isEmpty || Files.isDirectory(path) then query(tf)
              else
                val key = Vector(hash, fo.javaHome.fold("")(_.toString)) ++ tf.implClassNames
                val cached = load(
                  memo(key):
                    ActionCache.cache(
                      key,
                      codeDigest,
                      Digest.zero,
                      List(CacheLevelTag.Local),
                      config,
                    ): _ =>
                      ActionCache.actionResult(request(tf, cp, converter, fo))
                )
                if cached != null && cached.usedJarHashes != null &&
                  cached.usedJarHashes.asScala.forall(jars)
                then cached
                else query(tf)
            Option(info).map(i => tf -> ForkedFramework(i))
      .toMap
  end discover

  private def load(json: String): TestInfo.DiscoveredFramework =
    gson.fromJson(json, classOf[TestInfo.DiscoveredFramework])

  private def contains(tf: TestFramework)(path: Path, hash: String): Boolean =
    tf.implClassNames.exists: impl =>
      val cf = impl.replace('.', '/') + ".class"
      def inJar = Using(ZipFile(path.toFile))(_.getEntry(cf) != null).getOrElse(false)
      if Files.isDirectory(path) then Files.isRegularFile(path.resolve(cf))
      else if hash.nonEmpty then jarEntries.getOrElseUpdate((hash, cf), inJar)
      else inJar

  private def memo(key: Seq[String])(f: => String): String =
    val fresh = Promise[String]()
    cache.putIfAbsent(key, fresh.future) match
      case null =>
        try
          val v = f
          fresh.success(v)
          v
        catch
          case t: Throwable =>
            cache.remove(key, fresh.future)
            fresh.failure(t)
            throw t
      case existing =>
        Try(Await.result(existing, Duration.Inf)).getOrElse(f)

  private def request(
      tf: TestFramework,
      cp: Seq[HashedVirtualFileRef],
      converter: FileConverter,
      fo: ForkOptions,
  ): String =
    permits.acquire()
    try
      val id = Random.nextLong()
      val cpList = ArrayList[FilePath](
        cp.map(vf => FilePath(converter.toPath(vf).toUri(), vf.contentHashStr())).asJava
      )
      val runner =
        TestInfo.TestRunner(ArrayList(tf.implClassNames.asJava), ArrayList(), ArrayList())
      val param = TestInfo(
        true,
        RunInfo.JvmRunInfo(ArrayList(), cpList, "", false),
        null,
        false,
        false,
        null,
        ArrayList(),
        ArrayList(java.util.Collections.singletonList(runner)),
      )
      WorkerExchange.withWorker(fo, Nil, persistent = false, maxPoolSize = 0): w =>
        val listener = Listener(id, w.process)
        try
          WorkerExchange.registerListener(listener)
          w.println(
            s"""{ "jsonrpc": "2.0", "method": "discoverFrameworks", "params": ${gson.toJson(
                param
              )}, "id": $id }"""
          )
          Await.result(listener.promise.future, Duration.Inf)
        finally WorkerExchange.unregisterListener(listener)
    finally permits.release()
    end try
  end request

  private final class Listener(id: Long, process: Process) extends WorkerResponseListener:
    val promise = Promise[String]()
    override def apply(line: String): Unit =
      Try(JsonParser.parseString(line).getAsJsonObject()).foreach: o =>
        if o.has("id") && o.getAsJsonPrimitive("id").getAsLong() == id && !promise.isCompleted then
          if o.has("error") then
            val msg = Try(o.getAsJsonObject("error").get("message").getAsString).getOrElse(line)
            promise.tryFailure(RuntimeException(s"Test framework discovery failed: $msg"))
          else
            val res = o.get("result")
            if res != null && res.isJsonArray then
              val arr = res.getAsJsonArray
              promise.trySuccess(if arr.size() > 0 then arr.get(0).toString else "null")
            else promise.tryFailure(RuntimeException(s"Unexpected discoverFrameworks reply: $line"))
    override def notifyExit(p: Process): Unit =
      if (p eq process) && !process.isAlive() && !promise.isCompleted then
        promise.tryFailure(RuntimeException(s"Discovery worker exited with ${process.exitValue()}"))

  private final class ForkedFramework(info: TestInfo.DiscoveredFramework) extends Framework:
    def name(): String = info.name
    def fingerprints(): Array[Fingerprint] = info.fingerprints.asScala.toArray
    def runner(a: Array[String], r: Array[String], cl: ClassLoader): Runner = ForkedRunner(a, r)

  private final class ForkedRunner(a: Array[String], r: Array[String]) extends Runner:
    def args(): Array[String] = a
    def remoteArgs(): Array[String] = r
    def tasks(taskDefs: Array[TaskDef]): Array[TestTask] =
      throw UnsupportedOperationException("ForkedRunner cannot execute in-process tests")
    def done(): String = ""
end ForkedTestFrameworks
