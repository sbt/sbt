/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt

import sbt.Def.{ Initialize, ScopedKey }
import sbt.Previous.*
import sbt.Scope.Global
import sbt.ScopeAxis.Select
import sbt.internal.util.*
import sbt.std.TaskExtra.*
import sbt.util.StampedFormat
import sjsonnew.JsonFormat

import scala.collection.mutable
import scala.util.control.NonFatal

/**
 * Reads the previous value of tasks on-demand.  The read values are cached so that they are only read once per task execution.
 * `referenced` provides the `Format` to use for each key.
 */
private[sbt] final class Previous(streams: Streams, referenced: IMap[Previous.Key, Referenced]):
  private var map = IMap.empty[Previous.Key, ReferencedValue]
  // We can't use mapValues to transform the map because mapValues is lazy and evaluates the
  // transformation function every time a value is fetched from the map, defeating the entire
  // purpose of ReferencedValue.
  for case referenced.TPair(k, v) <- referenced.toTypedSeq do
    map = map.put(k, new ReferencedValue(v))

  private final class ReferencedValue[T](referenced: Referenced[T]):
    lazy val previousValue: Option[T] = referenced.read(streams)

  /** Used by the .previous runtime implementation to get the previous value for task `key`. */
  private def get[T](key: Key[T]): Option[T] =
    map.get(key).flatMap(_.previousValue)
object Previous:
  import sjsonnew.BasicJsonProtocol.StringJsonFormat
  private[sbt] type ScopedTaskKey[T] = ScopedKey[Task[T]]
  private type AnyTaskKey = ScopedTaskKey[Any]
  private type Streams = sbt.std.Streams[ScopedKey[?]]

  /** The stream where the task value is persisted. */
  private final val StreamName = "previous"
  private[sbt] final val DependencyDirectory = "previous-dependencies"

  /** Represents a reference task.previous */
  private[sbt] final class Referenced[T](val key: Key[T], val format: JsonFormat[T]):
    def this(task: ScopedTaskKey[T], format: JsonFormat[T]) = this(Key(task, task), format)

    lazy val stamped: JsonFormat[T] =
      StampedFormat.withStamp(key.task.key.tag.toString)(format)

    def setTask(newTask: ScopedKey[Task[T]]) = new Referenced(newTask, format)
    private[sbt] def read(streams: Streams): Option[T] =
      try Option(streams(key.cacheKey).cacheStoreFactory.make(StreamName).read[T]()(using stamped))
      catch case NonFatal(_) => None

  private[sbt] val references = SettingKey[References](
    "previous-references",
    "Collects all static references to previous values of tasks.",
    KeyRanks.Invisible
  )
  private[sbt] val cache = TaskKey[Previous](
    "previous-cache",
    "Caches previous values of tasks read from disk for the duration of a task execution.",
    KeyRanks.Invisible
  )

  private[sbt] class Key[T](val task: ScopedKey[Task[T]], val enclosing: AnyTaskKey):
    override val hashCode: Int = (task.## * 31) ^ enclosing.##
    override def equals(o: Any): Boolean =
      (this eq o.asInstanceOf[AnyRef]) || (o match
        case that: Key[?] =>
          this.hashCode == that.hashCode && this.task == that.task && this.enclosing == that.enclosing
        case _ => false)
    def cacheKey: AnyTaskKey =
      if task == enclosing then task.asInstanceOf[ScopedKey[Task[Any]]]
      else
        val am = enclosing.scope.extra match
          case Select(a) => a.put(scopedKeyAttribute, task.asInstanceOf[AnyTaskKey])
          case _ => AttributeMap.empty.put(scopedKeyAttribute, task.asInstanceOf[AnyTaskKey])
        Def.ScopedKey(enclosing.scope.copy(extra = Select(am)), enclosing.key)
  private[sbt] object Key:
    def apply[T, U](key: ScopedKey[Task[T]], enclosing: ScopedKey[Task[U]]): Key[T] =
      new Key(key, enclosing.asInstanceOf[AnyTaskKey])

  /** Records references to previous task value. This should be completely populated after settings finish loading. */
  private[sbt] final class References:
    private type Snapshot =
      (IMap[Key, Referenced], Map[AnyTaskKey, Vector[Key[Any]]], Set[AnyTaskKey])
    private val refs = new mutable.HashMap[Key[Any], Referenced[Any]]
    private var cachedSnapshot: Option[Snapshot] = None

    // TODO: this arbitrarily chooses a JsonFormat.
    // The need to choose is a fundamental problem with this approach, but this should at least make a stable choice.
    def recordReference[T](key: Key[T], format: JsonFormat[T]): Unit = synchronized:
      refs.put(
        key.asInstanceOf[Key[Any]],
        new Referenced(key, format).asInstanceOf[Referenced[Any]]
      )
      cachedSnapshot = None
    def getReferences: IMap[Key, Referenced] = snapshot._1

    private[sbt] def snapshot: Snapshot =
      synchronized:
        cachedSnapshot.getOrElse:
          val immutableMap = new IMap.IMap0[Key, Referenced](refs.toMap)
          val reverseMap = refs.keys.toVector.groupBy(_.task.asInstanceOf[AnyTaskKey])
          val enclosingKeys = refs.keysIterator.map(_.enclosing).toSet
          val built = (immutableMap, reverseMap, enclosingKeys)
          cachedSnapshot = Some(built)
          built
  end References

  /** Persists values of tasks t where there is some task referencing it via t.previous. */
  private[sbt] def complete(
      referenced: References,
      results: RMap[TaskId, Result],
      streams: Streams
  ): Unit =
    val (map, reverse, enclosingKeys) = referenced.snapshot
    if reverse.nonEmpty then
      val matched = new mutable.HashMap[AnyTaskKey, Any]
      val succeededEnclosing = new mutable.HashSet[AnyTaskKey]
      results.toSeq.foreach:
        case (task: Task[?], Result.Value(v)) =>
          task
            .get(Def.taskDefinitionKey)
            .asInstanceOf[Option[AnyTaskKey]]
            .foreach: key =>
              if reverse.contains(key) then matched.put(key, v)
              if enclosingKeys.contains(key) then succeededEnclosing += key
        case _ => ()
      for
        (k, v) <- matched
        keys <- reverse.get(k)
        key <- keys if succeededEnclosing.contains(key.enclosing)
        ref <- map.get(key)
      do
        val out = streams(key.cacheKey).cacheStoreFactory.make(StreamName)
        try out.write(v)(using ref.stamped)
        catch
          case NonFatal(_) =>
    end if
  end complete
  private[sbt] val scopedKeyAttribute = AttributeKey[AnyTaskKey](
    "previous-scoped-key-attribute",
    "Specifies a scoped key for a task on which .previous is called. Used to " +
      "set the cache directory for the task-specific previous value: see Previous.runtimeInEnclosingTask."
  )

  /** Public as a macro implementation detail.  Do not call directly. */
  def runtime[T](skey: TaskKey[T])(using format: JsonFormat[T]): Initialize[Task[Option[T]]] =
    type Inputs = (Task[Previous], ScopedKey[Task[T]], References)
    val inputs = (Global / cache, Def.validated(skey, selfRefOk = true), Global / references)
    Def.app[Inputs, Task[Option[T]]](inputs) { (prevTask, resolved, refs) =>
      val key = Key(resolved, resolved)
      refs.recordReference(key, format) // always evaluated on project load
      prevTask.map(_.get(key)) // evaluated if this task is evaluated
    }

  /** Public as a macro implementation detail.  Do not call directly. */
  def runtimeInEnclosingTask[T](skey: TaskKey[T])(using
      format: JsonFormat[T]
  ): Initialize[Task[Option[T]]] =
    type Inputs = (Task[Previous], ScopedKey[Task[T]], References, ScopedKey[?])
    val inputs = (
      Global / cache,
      Def.validated(skey, selfRefOk = true),
      Global / references,
      Def.resolvedScoped
    )
    Def.app[Inputs, Task[Option[T]]](inputs) { (prevTask, resolved, refs, inTask) =>
      val key = Key(resolved, inTask.asInstanceOf[ScopedKey[Task[Any]]])
      refs.recordReference(key, format) // always evaluated on project load
      prevTask.map(_.get(key))
    }
end Previous
