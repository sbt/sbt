/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt

import java.io.File
import _root_.sbt.internal.util.PMap
import _root_.sbt.io.IO
import _root_.sbt.std.Streams
import _root_.sbt.std.TaskExtra.*
import _root_.sbt.util.LogExchange
import hedgehog.*
import hedgehog.runner.*
import sjsonnew.BasicJsonProtocol.IntJsonFormat

object PreviousTest extends Properties:
  override def tests: List[Test] = List(
    example(
      "Previous.References caches snapshot and invalidates on recordReference",
      testReferences
    ),
    example(
      "Previous.complete persists only referenced tasks with succeeded enclosing tasks",
      testComplete
    ),
  )

  private def testReferences: Result =
    val tk1 = TaskKey[Int]("t1").scopedKey
    val tk2 = TaskKey[Int]("t2").scopedKey
    val k1 = Previous.Key(tk1, tk1)
    val k1Dup = Previous.Key(tk1, tk1)
    val k2 = Previous.Key(tk2, tk1)
    val refs = new Previous.References
    refs.recordReference(k1, IntJsonFormat)
    val snap1 = refs.snapshot
    val snap1Again = refs.snapshot
    refs.recordReference(k2, IntJsonFormat)
    val snap2 = refs.snapshot
    Result.all(
      List(
        (k1 ==== k1Dup).log("Previous.Key equality"),
        (k1.hashCode ==== k1Dup.hashCode).log("Previous.Key hashCode"),
        Result.assert(snap1 eq snap1Again).log("snapshot cached between reads"),
        Result.assert(!(snap1 eq snap2)).log("snapshot invalidated by recordReference"),
        (snap2._2.keySet ==== Set(
          tk1.asInstanceOf[Def.ScopedKey[Task[Any]]],
          tk2.asInstanceOf[Def.ScopedKey[Task[Any]]]
        )).log("reverse index updated"),
      )
    )
  end testReferences

  private def testComplete: Result =
    IO.withTemporaryDirectory: dir =>
      val tk1 = TaskKey[Int]("prevTarget1")
      val enclosingOk1 = TaskKey[Int]("prevEnclosingOk1")
      val enclosingOk2 = TaskKey[Int]("prevEnclosingOk2")
      val enclosingMissing = TaskKey[Int]("prevEnclosingMissing")
      val k1 = Previous.Key(tk1.scopedKey, enclosingOk1.scopedKey)
      val k2 = Previous.Key(tk1.scopedKey, enclosingOk2.scopedKey)
      val k3 = Previous.Key(tk1.scopedKey, enclosingMissing.scopedKey)

      val refs = new Previous.References
      refs.recordReference(k1, IntJsonFormat)
      refs.recordReference(k2, IntJsonFormat)
      refs.recordReference(k3, IntJsonFormat)

      val t1 = task(7).set(Def.taskDefinitionKey, tk1.scopedKey)
      val tEnc1 = task(1).set(Def.taskDefinitionKey, enclosingOk1.scopedKey)
      val tEnc2 = task(2).set(Def.taskDefinitionKey, enclosingOk2.scopedKey)

      val results = PMap.empty[TaskId, _root_.sbt.Result]
      results(t1) = _root_.sbt.Result.Value(7)
      results(tEnc1) = _root_.sbt.Result.Value(1)
      results(tEnc2) = _root_.sbt.Result.Value(2)

      val dirs = scala.collection.mutable.HashMap.empty[Def.ScopedKey[?], File]
      val streams: Streams[Def.ScopedKey[?]] = Streams(
        key => dirs.getOrElseUpdate(key, new File(dir, s"stream-${dirs.size + 1}")),
        key => key.key.label,
        (_, _) => LogExchange.logger("test")
      )
      Previous.complete(refs, results, streams)

      val written1 = refs.getReferences.get(k1).flatMap(_.read(streams))
      val written2 = refs.getReferences.get(k2).flatMap(_.read(streams))
      val written3 = refs.getReferences.get(k3).flatMap(_.read(streams))
      Result.all(
        List(
          (written1 ==== Some(7)).log("persisted for first succeeded enclosing task"),
          (written2 ==== Some(7)).log("persisted for second succeeded enclosing task"),
          (written3 ==== None).log("skipped when enclosing task did not run"),
        )
      )
end PreviousTest
