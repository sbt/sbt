package sbt
package internal
package util
package appmacro

import java.io.File
import java.nio.file.Path as NioPath
import scala.collection.mutable.ListBuffer
import scala.reflect.ClassTag
import scala.quoted.*
import sjsonnew.{ BasicJsonProtocol, HashWriter, JsonFormat }
import sbt.util.{
  ActionCache,
  Applicative,
  BuildWideCacheConfiguration,
  CacheLevelTag,
  Digest,
  Monad,
}
import xsbti.{ VirtualFile, VirtualFileRef }

/**
 * Implementation of a macro that provides a direct syntax for applicative functors and monads. It
 * is intended to be used in conjunction with another macro that conditions the inputs.
 */
trait Cont:
  final val InstanceTCName = "F"

  extension [C <: Quotes & Singleton](conv: Convert[C])
    /**
     * Implementation of a macro that provides a direct syntax for applicative functors. It is
     * intended to be used in conjunction with another macro that conditions the inputs.
     */
    def contMapN[A: Type, F[_], Effect[_]: Type](
        tree: Expr[A],
        applicativeExpr: Expr[Applicative[F]],
        cacheConfigExpr: Option[Expr[BuildWideCacheConfiguration]]
    )(using iftpe: Type[F], eatpe: Type[Effect[A]]): Expr[F[Effect[A]]] =
      contMapN[A, F, Effect](tree, applicativeExpr, cacheConfigExpr, None, conv.idTransform)

    /**
     * Implementation of a macro that provides a direct syntax for applicative functors. It is
     * intended to be used in conjunction with another macro that conditions the inputs.
     */
    def contMapN[A: Type, F[_], Effect[_]: Type](
        tree: Expr[A],
        applicativeExpr: Expr[Applicative[F]],
        taskNameExpr: Option[Expr[String]],
        cacheConfigExpr: Option[Expr[BuildWideCacheConfiguration]],
    )(using iftpe: Type[F], eatpe: Type[Effect[A]]): Expr[F[Effect[A]]] =
      contMapN[A, F, Effect](tree, applicativeExpr, cacheConfigExpr, taskNameExpr, conv.idTransform)

    /**
     * Implementation of a macro that provides a direct syntax for applicative functors. It is
     * intended to be used in conjunction with another macro that conditions the inputs.
     */
    def contMapN[A: Type, F[_], Effect[_]: Type](
        tree: Expr[A],
        applicativeExpr: Expr[Applicative[F]],
        cacheConfigExpr: Option[Expr[BuildWideCacheConfiguration]],
        inner: conv.TermTransform[Effect]
    )(using
        iftpe: Type[F],
        eatpe: Type[Effect[A]],
    ): Expr[F[Effect[A]]] =
      contImpl[A, F, Effect](Left(tree), applicativeExpr, None, cacheConfigExpr, inner)

    /** Same as the other `contMapN` with `inner`, but also takes `taskNameExpr`. */
    def contMapN[A: Type, F[_], Effect[_]: Type](
        tree: Expr[A],
        applicativeExpr: Expr[Applicative[F]],
        cacheConfigExpr: Option[Expr[BuildWideCacheConfiguration]],
        taskNameExpr: Option[Expr[String]],
        inner: conv.TermTransform[Effect]
    )(using
        iftpe: Type[F],
        eatpe: Type[Effect[A]],
    ): Expr[F[Effect[A]]] =
      contImpl[A, F, Effect](Left(tree), applicativeExpr, taskNameExpr, cacheConfigExpr, inner)

    /**
     * Implementation of a macro that provides a direct syntax for applicative functors. It is
     * intended to be used in conjunction with another macro that conditions the inputs.
     */
    def contFlatMap[A: Type, F[_], Effect[_]: Type](
        tree: Expr[F[A]],
        applicativeExpr: Expr[Applicative[F]],
        cacheConfigExpr: Option[Expr[BuildWideCacheConfiguration]],
    )(using
        iftpe: Type[F],
        eatpe: Type[Effect[A]],
    ): Expr[F[Effect[A]]] =
      contFlatMap[A, F, Effect](tree, applicativeExpr, cacheConfigExpr, conv.idTransform)

    /**
     * Implementation of a macro that provides a direct syntax for applicative functors. It is
     * intended to be used in conjunction with another macro that conditions the inputs.
     */
    def contFlatMap[A: Type, F[_], Effect[_]: Type](
        tree: Expr[F[A]],
        applicativeExpr: Expr[Applicative[F]],
        cacheConfigExpr: Option[Expr[BuildWideCacheConfiguration]],
        inner: conv.TermTransform[Effect]
    )(using
        iftpe: Type[F],
        eatpe: Type[Effect[A]],
    ): Expr[F[Effect[A]]] =
      contImpl[A, F, Effect](Right(tree), applicativeExpr, None, cacheConfigExpr, inner)

    def summonAppExpr[F[_]: Type]: Expr[Applicative[F]] =
      import conv.qctx
      import qctx.reflect.*
      given qctx.type = qctx
      Expr
        .summon[Applicative[F]]
        .getOrElse(
          report.errorAndAbort(s"Applicative[F] not found for ${TypeRepr.of[F].typeSymbol}")
        )

    def summonHashWriter[A: Type]: Expr[HashWriter[A]] =
      import conv.qctx
      import qctx.reflect.*
      given qctx.type = qctx
      def msg: String =
        s"given evidence sjsonnew.HashWriter[${TypeRepr.of[A].show}] is not found; " +
          "opt out of caching by annotating the key with @transient, or as " +
          "foo := Def.uncached(...), or provide a given value"
      Expr
        .summon[HashWriter[A]]
        .getOrElse(report.errorAndAbort(msg))

    def summonJsonFormat[A: Type]: Expr[JsonFormat[A]] =
      import conv.qctx
      import qctx.reflect.*
      given qctx.type = qctx
      def msg: String =
        s"given evidence sjsonnew.JsonFormat[${TypeRepr.of[A].show}] is not found; " +
          "opt out of caching by annotating the key with @transient, or as " +
          "foo := Def.uncached(...), or provide a given value"
      Expr
        .summon[JsonFormat[A]]
        .getOrElse(report.errorAndAbort(msg))

    def summonClassTag[A: Type]: Expr[ClassTag[A]] =
      import conv.qctx
      import qctx.reflect.*
      given qctx.type = qctx
      Expr
        .summon[ClassTag[A]]
        .getOrElse(report.errorAndAbort(s"ClassTag[A] not found for ${TypeRepr.of[A].show}"))

    /**
     * Implementation of a macro that provides a direct syntax for applicative functors and monads.
     * It is intended to be used in conjunction with another macro that conditions the inputs.
     *
     * This method processes the Term `t` to find inputs of the form `wrap[A]( input )` This form is
     * typically constructed by another macro that pretends to be able to get a value of type `A`
     * from a value convertible to `F[A]`. This `wrap(input)` form has two main purposes. First, it
     * identifies the inputs that should be transformed. Second, it allows the input trees to be
     * wrapped for later conversion into the appropriate `F[A]` type by `convert`. This wrapping is
     * necessary because applying the first macro must preserve the original type, but it is useful
     * to delay conversion until the outer, second macro is called. The `wrap` method accomplishes
     * this by allowing the original `Term` and `Type` to be hidden behind the raw `A` type. This
     * method will remove the call to `wrap` so that it is not actually called at runtime.
     *
     * Each `input` in each expression of the form `wrap[A]( input )` is transformed by `convert`.
     * This transformation converts the input Term to a Term of type `F[A]`. The original wrapped
     * expression `wrap(input)` is replaced by a reference to a new local `val x: A`, where `x` is a
     * fresh name. These converted inputs are passed to `builder` as well as the list of these
     * synthetic `ValDef`s. The `TupleBuilder` instance constructs a tuple (Tree) from the inputs
     * and defines the right hand side of the vals that unpacks the tuple containing the results of
     * the inputs.
     *
     * The constructed tuple of inputs and the code that unpacks the results of the inputs are then
     * passed to the `i`, which is an implementation of `Instance` that is statically accessible. An
     * Instance defines a applicative functor associated with a specific type constructor and, if it
     * implements MonadInstance as well, a monad. Typically, it will be either a top-level module or
     * a stable member of a top-level module (such as a val or a nested module). The `with
     * Singleton` part of the type verifies some cases at macro compilation time, while the full
     * check for static accessibility is done at macro expansion time. Note: Ideally, the types
     * would verify that `i: MonadInstance` when `t.isRight`. With the various dependent types
     * involved, this is not worth it.
     *
     * The `eitherTree` argument is the argument of the macro that will be transformed as described
     * above. If the macro that calls this method is for a multi-input map (app followed by map),
     * `in` should be the argument wrapped in Left. If this is for multi-input flatMap (app followed
     * by flatMap), this should be the argument wrapped in Right.
     */
    def contImpl[A: Type, F[_], Effect[_]: Type](
        eitherTree: Either[Expr[A], Expr[F[A]]],
        applicativeExpr: Expr[Applicative[F]],
        taskNameExprOpt: Option[Expr[String]],
        cacheConfigExprOpt: Option[Expr[BuildWideCacheConfiguration]],
        inner: conv.TermTransform[Effect]
    )(using
        iftpe: Type[F],
        eatpe: Type[Effect[A]],
    ): Expr[F[Effect[A]]] =
      import conv.*
      import qctx.reflect.*
      given qctx.type = qctx

      val fTypeCon = TypeRepr.of[F]
      val faTpe = fTypeCon.appliedTo(TypeRepr.of[Effect[A]])
      val (expr, treeType) = eitherTree match
        case Left(l)  => (l, TypeRepr.of[Effect[A]])
        case Right(r) => (r, faTpe)
      val fileRepr = TypeRepr.of[File]
      val pathRepr = TypeRepr.of[NioPath]
      def containsFileType[A1: Type]: Boolean =
        def containsFile(tpe: TypeRepr): Boolean =
          if tpe =:= fileRepr || tpe =:= pathRepr then true
          else
            tpe.dealias match
              case AppliedType(_, args) => args.exists(containsFile)
              case _                    => false
        containsFile(TypeRepr.of[A1])

      def tupleElementTypes(tpe: TypeRepr): Option[List[TypeRepr]] =
        val dealiased = tpe.dealias
        if dealiased =:= TypeRepr.of[EmptyTuple] then Some(Nil)
        else
          dealiased match
            case AppliedType(constructor, List(head, tail))
                if constructor.typeSymbol.fullName == "scala.*:" =>
              tupleElementTypes(tail).map(head :: _)
            case _ => None

      def summonTupleHashWriter[A1: Type](tpe: TypeRepr): Option[Expr[HashWriter[A1]]] =
        tupleElementTypes(tpe)
          .filter(_.nonEmpty)
          .map: elements =>
            val writers = elements.map: element =>
              element.asType match
                case '[t] =>
                  val writer = summonHashWriter[t]
                  '{ $writer.asInstanceOf[HashWriter[Any]] }
            val writerList = Expr.ofList(writers)
            '{ TupleHashWriter.apply[A1 & Tuple]($writerList).asInstanceOf[HashWriter[A1]] }

      val inputBuf = ListBuffer[Input]()
      val outputBuf = ListBuffer[Output]()
      lazy val outputAccSym: Symbol =
        Symbol.newVal(
          Symbol.spliceOwner,
          freshName("outputs"),
          TypeRepr.of[ListBuffer[VirtualFile]],
          Flags.EmptyFlags,
          Symbol.noSymbol
        )
      def outputAccRef: Expr[ListBuffer[VirtualFile]] =
        Ref(outputAccSym).asExprOf[ListBuffer[VirtualFile]]

      def unitExpr: Expr[Unit] = '{ () }

      // no inputs, so construct F[A] via Instance.pure or pure+flatten
      def pure(body: Term): Expr[F[Effect[A]]] =
        val tags = CacheLevelTag.all.toList
        def pure0[A1: Type](body: Expr[A1]): Expr[F[A1]] =
          '{
            $applicativeExpr.pure[A1] { () => $body }
          }
        eitherTree match
          case Left(_)  => pure0[Effect[A]](inner(body).asExprOf[Effect[A]])
          case Right(_) =>
            flatten(pure0[F[Effect[A]]](inner(body).asExprOf[F[Effect[A]]]))

      // m should have type F[F[A]]
      // the returned Tree will have type F[A]
      def flatten(m: Expr[F[F[Effect[A]]]]): Expr[F[Effect[A]]] =
        '{
          {
            val i1 = $applicativeExpr.asInstanceOf[Monad[F]]
            i1.flatten[Effect[A]]($m.asInstanceOf[F[F[Effect[A]]]])
          }
        }

      def genMap(body: Term, input: Input): Expr[F[Effect[A]]] =
        def genMap0[A1: Type](body: Expr[A1]): Expr[F[A1]] =
          input.tpe.asType match
            case '[a] =>
              val tpe =
                MethodType(List(input.name))(_ => List(TypeRepr.of[a]), _ => TypeRepr.of[A1])
              val lambda = Lambda(
                owner = Symbol.spliceOwner,
                tpe = tpe,
                rhsFn = (sym, params) =>
                  val param = params.head.asInstanceOf[Term]
                  // Called when transforming the tree to add an input.
                  //  For `qual` of type F[A], and a `selection` qual.value,
                  //  the call is addType(Type A, Tree qual)
                  // The result is a Tree representing a reference to
                  //  the bound value of the input.
                  val substitute = [x] =>
                    (name: String, tpe: Type[x], qual: Term, replace: Term) =>
                      given t: Type[x] = tpe
                      convert[x](name, qual).transform { _ => typed[x](Ref(param.symbol)) }
                  val modifiedBody =
                    transformWrappers(body.asTerm.changeOwner(sym), substitute, sym).asExprOf[A1]
                  cacheConfigExprOpt match
                    case Some(cacheConfigExpr) =>
                      val modifiedCacheConfigExpr =
                        transformWrappers(cacheConfigExpr.asTerm.changeOwner(sym), substitute, sym)
                          .asExprOf[BuildWideCacheConfiguration]
                      val modifiedTaskNameExpr = taskNameExprOpt
                        .map(taskNameExpr =>
                          transformWrappers(taskNameExpr.asTerm.changeOwner(sym), substitute, sym)
                            .asExprOf[String]
                        )
                        .getOrElse('{ "" })
                      val tags = CacheLevelTag.all.toList
                      callActionCache(
                        outputBuf.toList,
                        modifiedCacheConfigExpr,
                        modifiedTaskNameExpr,
                        tags
                      )(
                        body = modifiedBody,
                        input = unitExpr,
                      ).asTerm
                        .changeOwner(sym)
                    case None => modifiedBody.asTerm
                  end match
              ).asExprOf[a => A1]
              val expr = input.term.asExprOf[F[a]]
              typed[F[A1]](
                '{
                  $applicativeExpr.map[a, A1]($expr.asInstanceOf[F[a]])($lambda)
                }.asTerm
              ).asExprOf[F[A1]]
        eitherTree match
          case Left(_) =>
            genMap0[Effect[A]](inner(body).asExprOf[Effect[A]])
          case Right(_) =>
            flatten(genMap0[F[Effect[A]]](inner(body).asExprOf[F[Effect[A]]]))
      end genMap

      def genMapN(body: Term, inputs: List[Input]): Expr[F[Effect[A]]] =
        def genMapN0[A1: Type](body: Expr[A1]): Expr[F[A1]] =
          val br = makeTuple(inputs)
          val lambdaTpe =
            MethodType(List("$p0"))(_ => List(br.inputTupleTypeRepr), _ => TypeRepr.of[A1])
          br.inputTupleTypeRepr.asType match
            case '[inputTypeTpe] =>
              val lambda = Lambda(
                owner = Symbol.spliceOwner,
                tpe = lambdaTpe,
                rhsFn = (sym, params) =>
                  val p0 = params.head.asInstanceOf[Term]
                  // Called when transforming the tree to add an input.
                  //  For `qual` of type F[A], and a `selection` qual.value,
                  //  the call is addType(Type A, Tree qual)
                  // The result is a Tree representing a reference to
                  //  the bound value of the input.
                  val substitute = [x] =>
                    (name: String, tpe: Type[x], qual: Term, oldTree: Term) =>
                      given Type[x] = tpe
                      convert[x](name, qual) transform { (replacement: Term) =>
                        val idxEq = inputs.indexWhere(input => input.qual == qual)
                        // use show to compare trees for Def.task comparison
                        val idx =
                          if idxEq < 0 then inputs.indexWhere(input => input.qual.show == qual.show)
                          else idxEq
                        if idx < 0 then
                          sys.error(
                            s"qual (${qual}) not found in ${inputs.map(_.qual)}"
                          )
                        applyTuple(p0, br.inputTupleTypeRepr, idx)
                      }
                  val modifiedBody =
                    transformWrappers(body.asTerm.changeOwner(sym), substitute, sym).asExprOf[A1]
                  cacheConfigExprOpt match
                    case Some(cacheConfigExpr) =>
                      val modifiedCacheConfigExpr =
                        transformWrappers(cacheConfigExpr.asTerm.changeOwner(sym), substitute, sym)
                          .asExprOf[BuildWideCacheConfiguration]
                      val modifiedTaskNameExpr = taskNameExprOpt
                        .map(taskNameExpr =>
                          transformWrappers(taskNameExpr.asTerm.changeOwner(sym), substitute, sym)
                            .asExprOf[String]
                        )
                        .getOrElse('{ "" })
                      inputs.foreach: input =>
                        if !input.isCacheInput then
                          if !Cont.transientAllowSet(input.sym.name) && !input.isWarnSuppressed then
                            report.warning(
                              s"transient key ${input.sym.name} is excluded from the cache input"
                            )
                      if inputs.exists(_.isCacheInput) then
                        val tags = inputs
                          .withFilter(_.isCacheInput)
                          .map(input => CacheLevelTag.storedLevels(input.tags))
                          .reduce(_ & _)
                          .toList
                        require(
                          tags.nonEmpty,
                          s"""cacheLevelTag union must be non-empty: ${inputs.mkString("\n")}"""
                        )
                        br.cacheInputTupleTypeRepr.asType match
                          case '[cacheInputTpe] =>
                            callActionCache(
                              outputBuf.toList,
                              modifiedCacheConfigExpr,
                              modifiedTaskNameExpr,
                              tags
                            )(
                              body = modifiedBody,
                              input = br.cacheInputExpr(p0).asExprOf[cacheInputTpe],
                            ).asTerm.changeOwner(sym)
                      else
                        val tags = CacheLevelTag.all.toList
                        callActionCache(
                          outputBuf.toList,
                          modifiedCacheConfigExpr,
                          modifiedTaskNameExpr,
                          tags
                        )(
                          body = modifiedBody,
                          input = unitExpr,
                        ).asTerm.changeOwner(sym)
                      end if
                    case None =>
                      modifiedBody.asTerm
                  end match
              )
              val tupleMapRepr = TypeRepr
                .of[Tuple.Map]
                .appliedTo(List(br.inputTupleTypeRepr, TypeRepr.of[F]))
              tupleMapRepr.asType match
                case '[tupleMap] =>
                  '{
                    $applicativeExpr.mapN(
                      ${ br.tupleExpr.asInstanceOf[Expr[Tuple.Map[inputTypeTpe & Tuple, F]]] }
                    )(
                      ${ lambda.asExprOf[inputTypeTpe & Tuple => A1] }
                    )
                  }
          end match
        end genMapN0
        eitherTree match
          case Left(_) =>
            genMapN0[Effect[A]](inner(body).asExprOf[Effect[A]])
          case Right(_) =>
            flatten(genMapN0[F[Effect[A]]](inner(body).asExprOf[F[Effect[A]]]))
      end genMapN

      // call `ActionCache.cache`
      def callActionCache[A1: Type, A2: Type](
          outputs: List[Output],
          cacheConfigExpr: Expr[BuildWideCacheConfiguration],
          taskNameExpr: Expr[String],
          tags: List[CacheLevelTag],
      )(body: Expr[A1], input: Expr[A2]): Expr[A1] =
        if containsFileType[A1] then
          report.errorAndAbort(
            s"""java.io.File and Path are not valid output types for a cached task.
               |Consider using one of the following alternatives:
               |  - xsbti.HashedVirtualFileRef
               |  - xsbti.VirtualFileRef
               |  - xsbti.VirtualFile
               |If caching is not needed, annotate the key with @transient, or wrap the task in Def.uncached.
               |See https://www.scala-sbt.org/2.x/docs/en/concepts/caching.html#caching-files""".stripMargin
          )
        else
          val codeContentHash =
            try Expr[Long](body.show.##)
            catch
              case e: Throwable =>
                Expr[Long](Printer.TreeStructure.show(body.asTerm).##)
          val extraHash = Expr[Long](0L)
          val aJsonFormat = summonJsonFormat[A1]
          val aClassTag = summonClassTag[A1]
          val inputHashWriter =
            if TypeRepr.of[A2] =:= TypeRepr.of[Unit] then
              '{
                import BasicJsonProtocol.*
                summon[HashWriter[Unit]]
              }.asExprOf[HashWriter[A2]]
            else summonTupleHashWriter[A2](TypeRepr.of[A2]).getOrElse(summonHashWriter[A2])
          val tagsExpr = '{ List(${ Varargs(tags.map(Expr[CacheLevelTag](_))) }*) }
          val block = letOutput(outputs, cacheConfigExpr)(body)
          '{
            given HashWriter[A2] = $inputHashWriter
            given JsonFormat[A1] = $aJsonFormat
            given ClassTag[A1] = $aClassTag
            ActionCache
              .cache(
                taskName = $taskNameExpr,
                $input,
                codeContentHash = Digest.dummy($codeContentHash),
                extraHash = Digest.dummy($extraHash),
                tags = $tagsExpr,
                config = $cacheConfigExpr,
              )({ _ =>
                $block
              })
          }

      // This will generate following code for Def.declareOutput(...):
      //   val $outputs = ListBuffer.empty[VirtualFile]
      //   ActionCache.InternalActionResult({
      //     body...
      //     ActionCache.registerOutput(out, $outputs) // Def.declareOutput(out)
      //     result
      //   }, $outputs.toList)
      def letOutput[A1: Type](
          outputs: List[Output],
          cacheConfigExpr: Expr[BuildWideCacheConfiguration],
      )(body: Expr[A1]): Expr[ActionCache.InternalActionResult[A1]] =
        if outputs.isEmpty then
          '{
            ActionCache.InternalActionResult(
              value = $body,
              outputs = Nil,
            )
          }
        else
          Block(
            ValDef(outputAccSym, Some('{ ListBuffer.empty[VirtualFile] }.asTerm)) :: Nil,
            '{
              ActionCache.InternalActionResult(
                value = $body,
                outputs = $outputAccRef.toList,
              )
            }.asTerm
          ).asExprOf[ActionCache.InternalActionResult[A1]]

      val WrapOutputName = "wrapOutput_\u2603\u2603"
      val WrapOutputDirectoryName = "wrapOutputDirectory_\u2603\u2603"
      var nowarnQuals: Set[Term] = Set.empty
      // Called when transforming the tree to add an input.
      //  For `qual` of type F[A], and a `selection` qual.value.
      lazy val record: [a] => (String, Type[a], Term, Term) => Converted = [a] =>
        (name: String, tpe: Type[a], qual: Term, oldTree: Term) =>
          given t: Type[a] = tpe
          convert[a](name, qual) transform { (replacement: Term) =>
            name match
              case WrapOutputName =>
                val output = Output(
                  tpe = TypeRepr.of[a],
                  term = qual,
                  outputType = OutputType.File,
                )
                outputBuf += output
                if cacheConfigExprOpt.isDefined then
                  '{
                    ActionCache.registerOutput(
                      ${ output.term.asExprOf[VirtualFile] },
                      $outputAccRef,
                    )
                  }.asTerm
                else
                  report.warning(
                    "Def.declareOutput has no caching effect in an uncached task.",
                    qual.underlyingArgument.pos,
                  )
                  transformWrappers(qual, record, Symbol.spliceOwner)
                end if
              case WrapOutputDirectoryName =>
                val output = Output(
                  // even though the term is VirtualFileRef, we want the output to make VirtualFile,
                  // which contains hash.
                  tpe = TypeRepr.of[VirtualFile],
                  term = qual,
                  outputType = OutputType.Directory,
                )
                outputBuf += output
                cacheConfigExprOpt match
                  case Some(cacheConfigExpr) =>
                    '{
                      ActionCache.registerOutput(
                        ActionCache.packageDirectory(
                          dir = ${ output.term.asExprOf[VirtualFileRef] },
                          config = $cacheConfigExpr,
                        ),
                        $outputAccRef,
                      )
                    }.asTerm
                  case None => oldTree
              case _ =>
                inputBuf += Input(
                  TypeRepr.of[a],
                  qual,
                  replacement,
                  freshName("q"),
                  isWarnSuppressed = nowarnQuals.contains(qual),
                )
                oldTree
          }
      val exprWithConfig0 =
        cacheConfigExprOpt.map(config => '{ $config; $expr }).getOrElse(expr)
      val exprWithConfig =
        taskNameExprOpt.map(taskName => '{ $taskName; $exprWithConfig0 }).getOrElse(exprWithConfig0)
      nowarnQuals = collectNowarnQuals(exprWithConfig.asTerm)
      val body = transformWrappers(exprWithConfig.asTerm, record, Symbol.spliceOwner)
      val r = inputBuf.toList match
        case Nil      => pure(body)
        case x :: Nil => genMap(body, x)
        case xs       => genMapN(body, xs)
      if hasVprintMacroSetting then
        if hasPrintTreeMacroSetting then Console.err.println(Printer.TreeStructure.show(r.asTerm))
        else Console.err.println(r.show)
      r
    end contImpl
  end extension
end Cont

private[sbt] object Cont:
  val transientAllowSet: Set[String] = Set(
    "bspTargetIdentifier",
    "bspCompileTask",
    "cacheConfiguration",
    "resolvedScopedStr",
    "csrLogger",
    "compileAnalysisFile",
    "compileIncSetup",
    "compileInputs",
    "classDirectory",
    "definedTests",
    "earlyOutputPing",
    "fileConverter",
    "managedResources",
    "managedSources",
    "logManager",
    "sLog",
    "streams",
    "testResultLogger",
    "unmanagedSources",
  )
end Cont
