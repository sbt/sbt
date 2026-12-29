/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal.util

import java.io.InputStream
import java.util.concurrent.{
  ConcurrentHashMap,
  CountDownLatch,
  CopyOnWriteArrayList,
  LinkedBlockingQueue,
  ThreadPoolExecutor,
  TimeUnit
}
import scala.jdk.CollectionConverters.*

/**
 * Owns threads, streams and gates for controlled input-interruption schedules.
 * Bounded waits, propagated producer failures and checked teardown keep a broken read from hanging tests.
 */
private[util] final class InputTestFixture extends AutoCloseable:
  private val threads = new CopyOnWriteArrayList[Thread]
  private val releases = new CopyOnWriteArrayList[CountDownLatch]
  private val streams = new CopyOnWriteArrayList[Terminal.WriteableInputStream]
  private val failures = new LinkedBlockingQueue[Throwable]
  private val executors = new CopyOnWriteArrayList[java.util.concurrent.ExecutorService]
  private val stopped = new ConcurrentHashMap[java.util.concurrent.ExecutorService, CountDownLatch]
  private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)

  private def remaining = math.max(1L, deadline - System.nanoTime())

  def gate(): CountDownLatch =
    val result = new CountDownLatch(1)
    releases.add(result)
    result

  def await(gate: CountDownLatch): Unit =
    assert(gate.await(remaining, TimeUnit.NANOSECONDS), diagnostics)

  /** Waits until the thread is parked, so a test can act on a reader that is certainly blocked. */
  def awaitParked(t: Thread): Unit =
    while t.getState != Thread.State.WAITING && System.nanoTime() < deadline do Thread.`yield`()
    assert(t.getState == Thread.State.WAITING, diagnostics)

  private def thread(name: String, body: Runnable): Thread =
    val result = new Thread(body, s"input-test-$name")
    result.setDaemon(true)
    threads.add(result)
    result

  /** Runs blocking assertions on an owned thread and returns failures to the test thread. */
  final class Worker[A](body: () => A):
    private val outcome = new LinkedBlockingQueue[Either[Throwable, A]]
    val underlying: Thread = thread(
      "caller",
      () =>
        try Util.ignoreResult(outcome.add(Right(body())))
        catch case error: Throwable => Util.ignoreResult(outcome.add(Left(error)))
        finally
          Util
            .ignoreResult(Thread.interrupted())
    )
    underlying.start()

    def result(): A =
      val value = outcome.poll(remaining, TimeUnit.NANOSECONDS)
      assert(value != null, diagnostics)
      value match
        case Right(result) => result
        case Left(error)   => throw error

  def start[A](body: => A): Worker[A] = new Worker(() => body)

  def run[A](body: => A): A = start(body).result()

  def thrown[E <: Throwable: scala.reflect.ClassTag](body: => Any): E =
    scala.util.Try(body) match
      case scala.util.Failure(error)
          if summon[scala.reflect.ClassTag[E]].runtimeClass.isInstance(error) =>
        error.asInstanceOf[E]
      case scala.util.Failure(error) => throw error
      case _                         =>
        throw new AssertionError(
          "Expected " + summon[scala.reflect.ClassTag[E]].runtimeClass.getName
        )

  def watch(t: Thread): Unit =
    threads.addIfAbsent(t); ()

  /** Creates a fixture-owned stream with the ordinary demand queue. */
  def stream(input: InputStream): Terminal.WriteableInputStream =
    stream(input, new LinkedBlockingQueue[Unit])

  /** Injects demand admission without changing the source or read-entry behavior. */
  def stream(input: InputStream, demand: LinkedBlockingQueue[Unit]): Terminal.WriteableInputStream =
    stream(input, null, demand, () => ())

  /** Allows an intentionally injected source failure to reach the waiting caller. */
  def stream(input: InputStream, expectedFailure: Throwable): Terminal.WriteableInputStream =
    stream(input, expectedFailure, new LinkedBlockingQueue[Unit], () => ())

  /** Combines a deliberate source failure with an observable demand queue. */
  def stream(
      input: InputStream,
      expectedFailure: Throwable,
      demand: LinkedBlockingQueue[Unit]
  ): Terminal.WriteableInputStream =
    stream(input, expectedFailure, demand, () => ())

  /** Signals entry before read ownership, allowing a test to coordinate a contended read. */
  def stream(input: InputStream, onRead: () => Unit): Terminal.WriteableInputStream =
    stream(input, null, new LinkedBlockingQueue[Unit], onRead)

  /**
   * Creates a stream whose source worker is owned by this fixture.
   * @param input controllable underlying source
   * @param expectedFailure deliberate source error, excluded from unexpected producer failures
   * @param demand replaceable queue for observing or gating source-read admission
   * @param onRead hook before read ownership, used to signal a reader queued behind another
   */
  private def stream(
      input: InputStream,
      expectedFailure: Throwable,
      demand: LinkedBlockingQueue[Unit],
      onRead: () => Unit
  ): Terminal.WriteableInputStream =
    val finished = gate()
    val executor = new ThreadPoolExecutor(
      1,
      1,
      0L,
      TimeUnit.MILLISECONDS,
      new LinkedBlockingQueue[Runnable],
      r => thread("producer", r)
    ):
      override def afterExecute(task: Runnable, error: Throwable): Unit = finished.countDown()
    executors.add(executor)
    stopped.put(executor, finished)
    val source = new InputStream:
      override def read(): Int =
        try input.read()
        catch
          case error: InterruptedException                  => throw error
          case error: Throwable if error eq expectedFailure => throw error
          case error: Throwable                             =>
            failures.add(error)
            throw error
    val result = new Terminal.WriteableInputStream(source, "test", executor, demand):
      override def read(): Int =
        onRead()
        super.read()
    streams.add(result)
    result
  end stream

  def awaitProducer(stream: Terminal.WriteableInputStream): Unit =
    await(stopped.get(stream.executor))

  def diagnostics: String =
    threads.asScala
      .filter(_.isAlive)
      .take(20)
      .map(t => s"${t.getName}: ${t.getState}\n${t.getStackTrace.take(32).mkString("\n")}")
      .mkString("\n") +
      failures.asScala.mkString("\nProducer failures: ", ", ", "")

  override def close(): Unit =
    releases.asScala.foreach(_.countDown())
    threads.asScala.foreach(_.interrupt())
    streams.asScala.foreach(_.close())
    executors.asScala.foreach(_.shutdownNow())
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    threads.asScala.foreach { t =>
      val remaining = deadline - System.nanoTime()
      if remaining > 0 then t.join(math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining)))
    }
    assert(!threads.asScala.exists(_.isAlive), diagnostics)
    val error = failures.poll()
    if error != null then throw error
end InputTestFixture
