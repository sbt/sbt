package sbt
package internal

import dotty.tools.dotc.ast
import dotty.tools.dotc.ast.tpd
import dotty.tools.dotc.CompilationUnit
import dotty.tools.dotc.core.Contexts.{ atPhase, Context }
import dotty.tools.dotc.core.{ Flags, NameKinds, Names, Phases, Symbols, Types, Constants }
import dotty.tools.dotc.core.Periods.Period
import dotty.tools.dotc.reporting.Diagnostic
import dotty.tools.dotc.Driver
import dotty.tools.dotc.Run
import dotty.tools.dotc.util.SourceFile
import dotty.tools.io.{ PlainDirectory, Directory, VirtualDirectory, VirtualFile }
import dotty.tools.io.AbstractFileClassLoader
import java.io.File
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path, Paths, StandardOpenOption }
import java.security.MessageDigest
import scala.jdk.CollectionConverters.*
import scala.quoted.*
import scala.reflect.NameTransformer
import sbt.io.{ Hash, IO }

/**
 * - nonCpOptions - non-classpath options
 * - classpath - classpath used for evaluation
 * - backingDir - directory to save `*.class` files
 * - mkReporter - an optional factory method to create a reporter
 */
class Eval(
    private[internal] val nonCpOptions: Seq[String],
    classpath: Seq[Path],
    backingDir: Option[Path],
    mkReporter: Option[() => EvalReporter]
):
  import Eval.*

  backingDir.foreach { dir =>
    IO.createDirectory(dir.toFile())
  }
  private val outputDir =
    backingDir match
      case Some(dir) => PlainDirectory(Directory(dir.toString))
      case None      => VirtualDirectory("output")
  private val classpathString = (backingDir.toList ++ classpath)
    .map(_.toString)
    .mkString(java.io.File.pathSeparator)

  // Compute a hash of SNAPSHOT jars to invalidate cache when sbt SNAPSHOT version changes.
  // Include modification time to detect republished snapshots with the same version string.
  // This fixes #7713: build.sbt not recompiled when SNAPSHOT sbt breaks binary compatibility.
  private val snapshotClasspathHash: String =
    val snapshotJars = classpath.filter { path =>
      val name = path.getFileName.toString
      name.contains("SNAPSHOT") || name.contains("-bin-")
    }
    if snapshotJars.isEmpty then ""
    else
      val digester = MessageDigest.getInstance("SHA")
      snapshotJars.sorted.foreach { path =>
        val file = path.toFile
        digester.update(bytes(path.toString))
        if file.exists then digester.update(bytes(file.lastModified.toString))
      }
      Hash.toHex(digester.digest())

  final class EvalDriver(reporter: EvalReporter) extends Driver:
    val compileCtx0 = initCtx.fresh
    val options = nonCpOptions ++ Seq("-classpath", classpathString, "dummy.scala")
    val compileCtx1 = setup(options.toArray, compileCtx0) match
      case Some((_, ctx)) => ctx
      case _              => sys.error(s"initialization failed for $options")
    val compileCtx2 = compileCtx1.fresh
      .setPeriod(Period(2, 1)) // RunId 2 is the actually the first one in the compiler
      .setSetting(
        compileCtx1.settings.outputDir,
        outputDir
      )
      .setReporter(reporter)
    val compileCtx = compileCtx2
    val compiler = newCompiler(using compileCtx)
  end EvalDriver

  def eval(expression: String, tpeName: Option[String]): EvalResult =
    eval(expression, noImports, tpeName, "setting", Eval.DefaultStartLine)

  def evalInfer(expression: String): EvalResult =
    eval(expression, noImports, None, "setting", Eval.DefaultStartLine)

  def evalInfer(expression: String, imports: EvalImports): EvalResult =
    eval(expression, imports, None, "setting", Eval.DefaultStartLine)

  def eval(
      expression: String,
      imports: EvalImports,
      tpeName: Option[String],
      srcName: String,
      line: Int
  ): EvalResult =
    val ev = new EvalType[String]:
      override def sourceName: String = srcName
      override def makeSource(moduleName: String): SourceFile =
        val returnType = tpeName match
          case Some(tpe) => s": $tpe"
          case _         => ""
        val header =
          imports.strings.mkString("\n") +
            s"""
               |@scala.annotation.nowarn("name=IllegalIdentifier")
               |object `$moduleName` {
               |  def `$WrapValName`${returnType} = {""".stripMargin
        val contents = s"""$header
                          |$expression
                          |  }
                          |}
                          |""".stripMargin
        val headerLine = header.linesIterator.toList.size
        EvalSourceFile(srcName, headerLine, line - 1, contents)

      override def extract(run: Run, unit: CompilationUnit)(using ctx: Context): String =
        atPhase(Phases.typerPhase.next) {
          (new TypeExtractor).getType(unit.tpdTree)
        }

      override def read(file: Path): String =
        Files.readString(file)

      override def write(value: String, file: Path): Unit =
        Files.write(
          file,
          value.getBytes(StandardCharsets.UTF_8),
          StandardOpenOption.CREATE,
          StandardOpenOption.TRUNCATE_EXISTING
        )

      override def extraHash: String = ""

    val inter = evalCommon[String](expression :: Nil, imports, tpeName, ev)
    val valueFn = (cl: ClassLoader) => getValue[Any](inter.enclosingModule, inter.loader(cl))
    EvalResult(
      tpe = inter.extra,
      getValue = valueFn,
      generated = inter.generated,
    )
  end eval

  def evalDefinitions(
      definitions: Seq[(String, scala.Range)],
      imports: EvalImports,
      srcName: String,
      valTypes: Seq[String],
  ): EvalDefinitions =
    evalDefinitions(definitions, imports, srcName, valTypes, "")

  def evalDefinitions(
      definitions: Seq[(String, scala.Range)],
      imports: EvalImports,
      srcName: String,
      valTypes: Seq[String],
      extraHash: String,
  ): EvalDefinitions =
    // println(s"""evalDefinitions(definitions = $definitions)
    // backingDir = $backingDir,
    // """)
    require(definitions.nonEmpty, "definitions to evaluate cannot be empty.")
    val extraHash0 = extraHash
    val ev = new EvalType[Seq[String]]:
      override def sourceName: String = srcName
      override def makeSource(moduleName: String): SourceFile =
        val header =
          imports.strings.mkString("\n") +
            s"""
               |@scala.annotation.nowarn("name=IllegalIdentifier")
               |object `$moduleName` {""".stripMargin
        val contents =
          s"""$header
             |${definitions.map(_._1).mkString("\n")}
             |}
             |""".stripMargin
        val headerLine = header.linesIterator.toList.size
        EvalSourceFile(srcName, headerLine, 0, contents)

      override def extract(run: Run, unit: CompilationUnit)(using ctx: Context): Seq[String] =
        atPhase(Phases.typerPhase.next) {
          (new ValExtractor(valTypes.toSet)).getVals(unit.tpdTree)
        }(using run.runContext)

      override def read(file: Path): Seq[String] =
        Files.readString(file).linesIterator.toList

      override def write(value: Seq[String], file: Path): Unit =
        Files.write(
          file,
          value.mkString("\n").getBytes(StandardCharsets.UTF_8),
          StandardOpenOption.CREATE,
          StandardOpenOption.TRUNCATE_EXISTING
        )
      override def extraHash: String = extraHash0

    val inter = evalCommon[Seq[String]](definitions.map(_._1), imports, tpeName = Some(""), ev)
    EvalDefinitions(
      inter.loader,
      inter.generated,
      inter.enclosingModule,
      inter.extra.distinct.reverse,
    )

  end evalDefinitions

  private def evalCommon[A](
      content: Seq[String],
      imports: EvalImports,
      tpeName: Option[String],
      ev: EvalType[A],
  ): EvalIntermediate[A] =
    import Eval.*
    // This is a hot path.
    val digester = MessageDigest.getInstance("SHA")
    content.foreach { c =>
      digester.update(bytes(c))
    }
    tpeName.foreach { tpe =>
      digester.update(bytes(tpe))
    }
    digester.update(bytes(ev.extraHash))
    // Include SNAPSHOT classpath hash to invalidate cache when sbt version changes (fixes #7713)
    digester.update(bytes(snapshotClasspathHash))
    // Include imports in hash to invalidate cache when definition module names change (fixes #7424)
    imports.strings.foreach { imp =>
      digester.update(bytes(imp))
    }
    val d = digester.digest()
    val hash = Hash.toHex(d)
    val moduleName = makeModuleName(hash)
    val reporter: EvalReporter = mkReporter match
      case Some(f) => f()
      case None    => EvalReporter.store
    val (extra, loader) =
      try
        backingDir match
          case Some(backing)
              if classExists(backing, moduleName) && cacheExists(backing, moduleName) =>
            val loader = (parent: ClassLoader) =>
              (new URLClassLoader(Array(backing.toUri.toURL), parent): ClassLoader)
            val extra = ev.read(cacheFile(backing, moduleName))
            (extra, loader)
          case _ => compileAndLoad(ev, moduleName, reporter)
      finally reporter.finalReport(ev.sourceName)
    val generatedFiles = getGeneratedFiles(moduleName)
    EvalIntermediate(
      extra = extra,
      loader = loader,
      generated = generatedFiles,
      enclosingModule = moduleName,
    )
  end evalCommon

  // location of the cached type or definition information
  private def cacheFile(base: Path, moduleName: String): Path =
    base.resolve(moduleName + ".cache")

  private def compileAndLoad[A](
      ev: EvalType[A],
      moduleName: String,
      reporter: EvalReporter,
  ): (A, ClassLoader => ClassLoader) =
    val driver: EvalDriver = new EvalDriver(reporter)
    given rootCtx: Context = driver.compileCtx
    val run = driver.compiler.newRun
    val source = ev.makeSource(moduleName)
    run.compileSources(source :: Nil)
    val unit = run.units.head
    val traverser = new tpd.TreeTraverser:
      override def traverse(tree: tpd.Tree)(using Context): Unit =
        tree match
          case x: tpd.TypeDef
              if x.name.mangledString == s"${moduleName}${NameTransformer.MODULE_SUFFIX_STRING}" =>
            x.rhs match
              case template: tpd.Template =>
                template.body.foreach {
                  case defdef: tpd.DefDef if defdef.name.mangledString == WrapValName =>
                    PartialFunction
                      .condOpt(defdef.rhs) {
                        case tpd.Block(
                              (typeDef: tpd.TypeDef) :: Nil,
                              ast.untpd.Literal(Constants.Constant(()))
                            ) =>
                          // class
                          typeDef.sourcePos
                        case tpd.Block(
                              (valDef: tpd.ValDef) :: (typeDef: tpd.TypeDef) :: Nil,
                              ast.untpd.Literal(Constants.Constant(()))
                            ) if valDef.tpt.tpe =:= typeDef.tpe =>
                          // object
                          typeDef.sourcePos
                        case tpd.Block(
                              (typeDef1: tpd.TypeDef) :: (valDef: tpd.ValDef) :: (typeDef2: tpd.TypeDef) :: Nil,
                              ast.untpd.Literal(Constants.Constant(()))
                            )
                            if (valDef.tpt.tpe =:= typeDef2.tpe) && (s"${typeDef1.name.mangledString}${NameTransformer.MODULE_SUFFIX_STRING}" ==
                              typeDef2.name.mangledString) =>
                          // enum, case class
                          typeDef1.sourcePos
                      }
                      .foreach { pos =>
                        reporter.report(
                          Diagnostic.Error(
                            "Defining types in *.sbt file is not supported",
                            pos
                          )
                        )
                      }
                  case _ =>
                }
              case _ =>
          case _: tpd.PackageDef =>
            traverseChildren(tree)
          case _ =>
    traverser.traverse(unit.tpdTree)
    checkError("an error in expression")
    val extra: A = ev.extract(run, unit)
    backingDir.foreach { backing =>
      ev.write(extra, cacheFile(backing, moduleName))
    }
    val loader = (parent: ClassLoader) => AbstractFileClassLoader(outputDir, parent)
    (extra, loader)
  end compileAndLoad

  private final class EvalIntermediate[A](
      val extra: A,
      val loader: ClassLoader => ClassLoader,
      val generated: Seq[Path],
      val enclosingModule: String,
  )

  private def classExists(dir: Path, name: String): Boolean =
    Files.exists(dir.resolve(s"$name.class"))

  private def cacheExists(dir: Path, name: String): Boolean =
    Files.exists(cacheFile(dir, name))

  private def getGeneratedFiles(moduleName: String): Seq[Path] =
    backingDir match
      case Some(dir) =>
        Files
          .list(dir)
          .filter(!Files.isDirectory(_))
          .filter(_.getFileName.toString.contains(moduleName))
          .iterator
          .asScala
          .toList
      case None => Nil

  private def makeModuleName(hash: String): String = "$Wrap" + hash.take(10)

  private def checkError(label: String)(using ctx: Context): Unit =
    if ctx.reporter.hasErrors then
      throw new EvalException(label + ": " + ctx.reporter.allErrors.head.toString)
    else ()
end Eval

object Eval:
  private[sbt] val DefaultStartLine = 0

  lazy val noImports = EvalImports(Nil)

  def apply(): Eval =
    new Eval(Nil, currentClasspath, None, None)

  def apply(mkReporter: () => EvalReporter): Eval =
    new Eval(Nil, currentClasspath, None, Some(mkReporter))

  def apply(
      backingDir: Path,
      mkReporter: () => EvalReporter,
  ): Eval =
    new Eval(Nil, currentClasspath, Some(backingDir), Some(mkReporter))

  def apply(
      nonCpOptions: Seq[String],
      backingDir: Path,
      mkReporter: () => EvalReporter,
  ): Eval =
    new Eval(nonCpOptions, currentClasspath, Some(backingDir), Some(mkReporter))

  inline def apply[A](expression: String): A = ${ evalImpl[A]('{ expression }) }
  private def thisClassLoader = this.getClass.getClassLoader
  def evalImpl[A: Type](expression: Expr[String])(using qctx: Quotes): Expr[A] =
    import quotes.reflect.*
    val sym = TypeRepr.of[A].typeSymbol
    val fullName = Expr(sym.fullName)
    '{
      Eval().eval($expression, Some($fullName)).getValue(thisClassLoader).asInstanceOf[A]
    }

  def currentClasspath: Seq[Path] =
    val urls = sys.props
      .get("java.class.path")
      .map(_.split(File.pathSeparator))
      .getOrElse(Array.empty[String])
    urls.toVector.map(Paths.get(_))

  def bytes(s: String): Array[Byte] = s.getBytes("UTF-8")

  /** The name of the synthetic val in the synthetic module that an expression is assigned to. */
  private[sbt] final val WrapValName = "$sbtdef"

  // used to map the position offset
  class EvalSourceFile(name: String, headerLine: Int, extraLine: Int, contents: String)
      extends SourceFile(
        new VirtualFile(name, contents.getBytes(StandardCharsets.UTF_8)),
        contents.toArray
      ):
    override def lineToOffset(line: Int): Int =
      super.lineToOffset((line + headerLine - extraLine) max 0)
    override def offsetToLine(offset: Int): Int =
      super.offsetToLine(offset) - headerLine + extraLine
  end EvalSourceFile

  trait EvalType[A]:
    def sourceName: String
    def makeSource(moduleName: String): SourceFile

    /** Extracts additional information after the compilation unit is evaluated. */
    def extract(run: Run, unit: CompilationUnit)(using ctx: Context): A

    /** Deserializes the extra information for unchanged inputs from a cache file. */
    def read(file: Path): A

    /**
     * Serializes the extra information to a cache file, where it can be `read` back if inputs
     * haven't changed.
     */
    def write(value: A, file: Path): Unit

    /** Extra information to include in the hash'd object name to help avoid collisions. */
    def extraHash: String
  end EvalType

  class TypeExtractor extends tpd.TreeTraverser:
    private var result = ""
    def getType(t: tpd.Tree)(using ctx: Context): String =
      result = ""
      this((), t)
      result
    override def traverse(tree: tpd.Tree)(using ctx: Context): Unit =
      tree match
        case tpd.DefDef(name, _, tpt, _) if name.toString == WrapValName =>
          result = tpt.typeOpt.show
        case t: tpd.Template   => this((), t.body)
        case t: tpd.PackageDef => this((), t.stats)
        case t: tpd.TypeDef    => this((), t.rhs)
        case _                 => ()
  end TypeExtractor

  /**
   * Tree traverser that obtains the names of vals in a top-level module whose type is a subtype of
   * one of `types`.
   */
  class ValExtractor(tpes: Set[String]) extends tpd.TreeTraverser:
    private var vals = List[String]()

    def getVals(t: tpd.Tree)(using ctx: Context): List[String] =
      vals = Nil
      traverse(t)
      vals

    def isAcceptableType(tpe: Types.Type)(using ctx: Context): Boolean =
      tpe.baseClasses.exists { sym =>
        tpes.contains(sym.fullName.toString)
      }

    def isTopLevelModule(sym: Symbols.Symbol)(using ctx: Context): Boolean =
      sym.is(Flags.Module) && sym.owner.is(Flags.ModuleClass)

    override def traverse(tree: tpd.Tree)(using ctx: Context): Unit =
      tree match
        case tpd.ValDef(name, tpt, _)
            if isTopLevelModule(tree.symbol.owner) && isAcceptableType(tpt.tpe) =>
          vals ::= name.mangledString
        case tpd.ValDef(name, tpt, _) if name.is(NameKinds.LazyLocalName) =>
          val str = name.mangledString
          val methodName = str.take(str.indexOf(NameTransformer.LAZY_LOCAL_SUFFIX_STRING))
          val decodedName = NameTransformer.decode(methodName)
          val m = tree.symbol.owner.requiredMethod(decodedName)
          if isAcceptableType(m.info) then vals ::= methodName
        case t: tpd.Template   => this((), t.body)
        case t: tpd.PackageDef => this((), t.stats)
        case t: tpd.TypeDef    => this((), t.rhs)
        case _                 => ()
  end ValExtractor

  /**
   * Gets the value of the expression wrapped in module `objectName`, which is accessible via
   * `loader`. The module name should not include the trailing `$`.
   */
  def getValue[A](objectName: String, loader: ClassLoader): A =
    val module = getModule(objectName, loader)
    val accessor = module.getClass.getMethod(WrapValName)
    val value = accessor.invoke(module)
    value.asInstanceOf[A]

  /**
   * Gets the top-level module `moduleName` from the provided class `loader`. The module name should
   * not include the trailing `$`.
   */
  def getModule(moduleName: String, loader: ClassLoader): Any =
    val clazz = Class.forName(moduleName + "$", true, loader)
    clazz.getField("MODULE$").get(null)
end Eval

final class EvalResult(
    val tpe: String,
    val getValue: ClassLoader => Any,
    val generated: Seq[Path],
)

/**
 * The result of evaluating a group of Scala definitions. The definitions are wrapped in an
 * auto-generated, top-level module named `enclosingModule`. `generated` contains the compiled
 * classes and cache files related to the definitions. A new class loader containing the module may
 * be obtained from `loader` by passing the parent class loader providing the classes from the
 * classpath that the definitions were compiled against. The list of vals with the requested types
 * is `valNames`. The values for these may be obtained by providing the parent class loader to
 * `values` as is done with `loader`.
 */
final class EvalDefinitions(
    val loader: ClassLoader => ClassLoader,
    val generated: Seq[Path],
    val enclosingModule: String,
    val valNames: Seq[String]
):
  def values(parent: ClassLoader): Seq[Any] =
    val module = Eval.getModule(enclosingModule, loader(parent))
    for n <- valNames
    yield module.getClass.getMethod(n).invoke(module)
end EvalDefinitions

final class EvalException(msg: String) extends RuntimeException(msg)

final class EvalImports(val strings: Seq[String])
