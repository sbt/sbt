/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.protocol

import java.io.{ ByteArrayInputStream, ByteArrayOutputStream, IOException, OutputStream }
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicBoolean
import scala.util.{ Try, Using }
import verify.BasicTestSuite
import JsonRpcWriteTestSupport.*

/**
 * Tests wire framing and concurrent writes by pausing in-memory streams at frame boundaries.
 */
object JsonRpcWriterSpec extends BasicTestSuite:
  private val first = "{\"text\":\"λ😀\"}"
  private val second = "{\"text\":\"second\"}"

  test("preserve UTF-8 byte lengths and trailing CRLF on the wire"):
    val out = new ByteArrayOutputStream
    JsonRpcWriter.write(out, first)
    val expected = s"Content-Length: ${first.getBytes(UTF_8).length + 2}\r\n\r\n$first\r\n"
    assert(out.toString(UTF_8) == expected)

  for (boundary, bytes) <- List(
      "header" -> s"Content-Length: ${first.getBytes(UTF_8).length + 2}".getBytes(UTF_8),
      "body" -> first.getBytes(UTF_8)
    )
  do
    test(s"keep concurrent frames intact when paused after the $boundary"):
      val buffer = new ByteArrayOutputStream
      val out = new PausedOutput(buffer, bytes)

      contend(out)(JsonRpcWriter.write(out, first))(JsonRpcWriter.write(out, second))

      val input = new ByteArrayInputStream(buffer.toByteArray)
      assert(JsonRpcReader.readAsString(input, new AtomicBoolean(true)) == first + "\r\n")
      assert(JsonRpcReader.readAsString(input, new AtomicBoolean(true)) == second + "\r\n")
      assert(input.read() == -1)

  test("a stalled frame does not block a different output stream"):
    val out = new PausedOutput(new ByteArrayOutputStream, first.getBytes(UTF_8))
    Using.resource(new Task(JsonRpcWriter.write(out, first))): _ =>
      try
        await(out.paused)

        val independent = new ByteArrayOutputStream
        Using.resource(new Task(JsonRpcWriter.write(independent, second)))(_ => ())
        assert(independent.toString(UTF_8).endsWith(second + "\r\n"))
      finally out.resume()

  test("release frame ownership when an output operation fails"):
    val failure = new IOException("write failed")
    val failOnce = new AtomicBoolean(true)
    val out = new OutputStream:
      override def write(value: Int): Unit =
        if failOnce.getAndSet(false) then throw failure

    assert(Try(JsonRpcWriter.write(out, first)).failed.get eq failure)
    Using.resource(new Task(JsonRpcWriter.write(out, second)))(_ => ())
end JsonRpcWriterSpec
