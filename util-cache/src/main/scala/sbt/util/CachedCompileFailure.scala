/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.util

import java.io.File
import scala.util.Try
import sjsonnew.{ Builder, JsonFormat, Unbuilder, deserializationError }
import sbt.internal.util.codec.{ ProblemFormats, SeverityFormats, PositionFormats }
import xsbti.{ CompileFailed, FileConverter, Problem, Severity, VirtualFileRef }

/**
 * A wrapper around GenericFailure for CompileFailed exceptions.
 * This allows caching compilation failures so that repeated builds
 * don't re-run failed compilations unnecessarily.
 *
 * Fixes https://github.com/sbt/sbt/issues/7662
 */
final case class CachedCompileFailure(underlying: GenericFailure):
  def toException: CompileFailed = new CompileFailed:
    override def arguments(): Array[String] = Array.empty
    override def problems(): Array[Problem] = underlying.problems.toArray
    override def getMessage(): String = underlying.message.getOrElse("")

  private[util] def rebase(converter: FileConverter): CachedCompileFailure =
    val problems = underlying.problems.map(CachedCompileFailure.rebaseProblem(_, converter))
    copy(underlying = underlying.withProblems(problems))

  /** Replay problems to the logger so users see the cached errors/warnings. */
  def replay(logger: Logger): Unit =
    underlying.problems.foreach: problem =>
      val msg = CachedCompileFailure.formatProblem(problem)
      problem.severity match
        case Severity.Error => logger.error(msg)
        case Severity.Warn  => logger.warn(msg)
        case Severity.Info  => logger.info(msg)
end CachedCompileFailure

object CachedCompileFailure
    extends ProblemFormats
    with SeverityFormats
    with PositionFormats
    with sjsonnew.BasicJsonProtocol:

  private val CompileFailedKind = "CompileFailed"

  private val Scala3Header =
    """((?:\x1b\[[0-9;]*m)*-- .+?: )(.+)(:\d+:\d+(?:[ \t-]|\x1b\[[0-9;]*m)*\r?)""".r

  private def rebaseProblem(problem: Problem, converter: FileConverter): Problem =
    import InterfaceUtil.{ jl2l, toOption }
    val pos = problem.position
    val previous = toOption(pos.sourceFile)
    val resolved = for
      id <- toOption(pos.sourcePath) if id.startsWith("${")
      file <- Try:
        val path = converter.toPath(VirtualFileRef.of(id))
        Option.when(path.isAbsolute)(path.toFile)
      .toOption.flatten
      if !previous.contains(file)
    yield (id, file)
    resolved.fold(problem): (id, file) =>
      val rebasedPos = InterfaceUtil.position(
        toOption(pos.line),
        pos.lineContent,
        toOption(pos.offset),
        toOption(pos.pointer),
        toOption(pos.pointerSpace),
        Some(id),
        Some(file),
        toOption(pos.startOffset),
        toOption(pos.endOffset),
        toOption(pos.startLine),
        toOption(pos.startColumn),
        toOption(pos.endLine),
        toOption(pos.endColumn),
      )
      val rendered = toOption(problem.rendered).flatMap: text =>
        rebaseRendered(text, id, previous, file)
      InterfaceUtil.problem(
        problem.category,
        rebasedPos,
        problem.message,
        problem.severity,
        rendered,
        toOption(problem.diagnosticCode),
        jl2l(problem.diagnosticRelatedInformation),
        jl2l(problem.actions),
      )
  end rebaseProblem

  private def rebaseRendered(
      text: String,
      id: String,
      previous: Option[File],
      file: File,
  ): Option[String] =
    val (header, body) = text.span(_ != '\n')
    header match
      case Scala3Header(prefix, path, suffix) =>
        val nativePath = path.replace('/', File.separatorChar)
        if path == id || nativePath == file.getPath then Some(text)
        else Option.when(previous.exists(_.getPath == nativePath))(s"$prefix$file$suffix$body")
      case _ => None

  /**
   * Format a problem for display. Uses the `rendered` field if available (Scala 3),
   * otherwise constructs a message from position and message (Scala 2.13).
   */
  private[util] def formatProblem(problem: Problem): String =
    import sbt.util.InterfaceUtil.toOption
    toOption(problem.rendered).getOrElse:
      val pos = problem.position
      val file = toOption(pos.sourcePath).getOrElse("unknown")
      val line = toOption(pos.line).map(l => s":$l").getOrElse("")
      val pointer = toOption(pos.pointer).map(p => s":$p").getOrElse("")
      val lineContent = Option(pos.lineContent).filter(_.nonEmpty).map(c => s"\n$c").getOrElse("")
      val pointerLine = toOption(pos.pointerSpace).map(s => s"\n$s^").getOrElse("")
      s"$file$line$pointer: ${problem.message}$lineContent$pointerLine"

  /**
   * Whether a compile failure carries enough source information to be safely cached and replayed.
   * It is a function of the sources only when every error has a source position; a position-less
   * error such as "error writing X.class" is an environmental I/O fault, and caching it replays a
   * stale failure on every later build until the global cache is cleared by hand (sbt/sbt#9455).
   * Such failures are treated as not cacheable. javac attaches the source position to its
   * "error while writing X" I/O errors, so those are also treated as not cacheable.
   */
  def hasSufficientInfo(e: CompileFailed): Boolean =
    import sbt.util.InterfaceUtil.toOption
    val errors = e.problems().filter(_.severity == Severity.Error)
    errors.nonEmpty && errors.forall: p =>
      toOption(p.position.sourcePath).exists: path =>
        !(path.endsWith(".java") && isWriteError(p.message))

  private val writeErrorPrefixes = Seq("error while writing ", "error writing ")

  private def isWriteError(message: String): Boolean =
    Option(message).exists: m =>
      val text = m.trim.stripPrefix("error:").trim
      writeErrorPrefixes.exists(text.startsWith)

  def fromException(e: CompileFailed): CachedCompileFailure =
    CachedCompileFailure(
      GenericFailure(
        kind = CompileFailedKind,
        message = Option(e.getMessage).getOrElse(""),
        problems = e.problems().toVector
      )
    )

  // Custom JsonFormat for GenericFailure since we disabled automatic codec generation
  given JsonFormat[GenericFailure] = new JsonFormat[GenericFailure]:
    override def read[J](jsOpt: Option[J], unbuilder: Unbuilder[J]): GenericFailure =
      jsOpt match
        case Some(js) =>
          unbuilder.beginObject(js)
          val kind = unbuilder.readField[Option[String]]("kind")
          val message = unbuilder.readField[Option[String]]("message")
          val problems = unbuilder.readField[Vector[Problem]]("problems")
          unbuilder.endObject()
          GenericFailure(kind, message, problems)
        case None =>
          deserializationError("Expected JsObject but found None")

    override def write[J](obj: GenericFailure, builder: Builder[J]): Unit =
      builder.beginObject()
      builder.addField("kind", obj.kind)
      builder.addField("message", obj.message)
      builder.addField("problems", obj.problems)
      builder.endObject()

  given JsonFormat[CachedCompileFailure] = new JsonFormat[CachedCompileFailure]:
    private val gf = summon[JsonFormat[GenericFailure]]
    override def read[J](jsOpt: Option[J], unbuilder: Unbuilder[J]): CachedCompileFailure =
      CachedCompileFailure(gf.read(jsOpt, unbuilder))
    override def write[J](obj: CachedCompileFailure, builder: Builder[J]): Unit =
      gf.write(obj.underlying, builder)
end CachedCompileFailure
