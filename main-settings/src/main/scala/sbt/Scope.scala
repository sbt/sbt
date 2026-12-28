/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt

import java.net.URI
import java.util.concurrent.ConcurrentHashMap

import sbt.internal.util.{ AttributeKey, AttributeMap, Dag }
import sbt.internal.util.Util.*
import sbt.ScopeAxis.{ Select, This, Zero }

import sbt.io.IO
import scala.util.hashing.MurmurHash3

final case class Scope private (
    project: ScopeAxis[Reference],
    config: ScopeAxis[ConfigKey],
    task: ScopeAxis[AttributeKey[?]],
    extra: ScopeAxis[AttributeMap]
):
  // Since we use a uniqueness cache we can pre-compute the hashCode for free
  // It is always going to be used at least once
  override val hashCode: Int =
    var h = MurmurHash3.productSeed
    h = MurmurHash3.mix(h, if project == null then 0 else project.hashCode)
    h = MurmurHash3.mix(h, if config == null then 0 else config.hashCode)
    h = MurmurHash3.mix(h, if task == null then 0 else task.hashCode)
    h = MurmurHash3.mix(h, if extra == null then 0 else extra.hashCode)
    MurmurHash3.finalizeHash(h, 4)

  override def equals(other: Any): Boolean =
    (this eq other.asInstanceOf[AnyRef]) || (other match
      case that: Scope =>
        this.hashCode == that.hashCode &&
        this.project == that.project &&
        this.config == that.config &&
        this.task == that.task &&
        this.extra == that.extra
      case _ => false)

  def rescope(project: Reference): Scope = copy(project = Select(project))
  def rescope(config: ConfigKey): Scope = copy(config = Select(config))
  def rescope(task: AttributeKey[?]): Scope = copy(task = Select(task))

  final def /[K](key: Scoped.ScopingSetting[K]): K = scope(key)
  def scope[K](key: Scoped.ScopingSetting[K]): K = key.rescope(this)

  def copy(
      project: ScopeAxis[Reference] = this.project, // scruff: ignore(no_default_param)
      config: ScopeAxis[ConfigKey] = this.config, // scruff: ignore(no_default_param)
      task: ScopeAxis[AttributeKey[?]] = this.task, // scruff: ignore(no_default_param)
      extra: ScopeAxis[AttributeMap] = this.extra // scruff: ignore(no_default_param)
  ): Scope =
    if (project eq this.project) && (config eq this.config) && (task eq this.task) && (extra eq this.extra)
    then this
    else Scope(project, config, task, extra)

  override def toString: String = this match
    case Scope(Zero, Zero, Zero, Zero) => "Global"
    case Scope(_, _, _, This)          => s"$project / $config / $task"
    case _                             => s"Scope($project, $config, $task, $extra)"
end Scope

object Scope:
  // We use a global uniqueness cache to avoid duplicating Scope.
  // At the time of writing, it divides the number of long-living instances by 15
  // reducing the pressure on the heap, and speed up the loading.
  private val uniquenessCache = new ConcurrentHashMap[Scope, Scope]

  def apply(
      project: ScopeAxis[Reference],
      config: ScopeAxis[ConfigKey],
      task: ScopeAxis[AttributeKey[?]],
      extra: ScopeAxis[AttributeMap]
  ): Scope =
    val scope = new Scope(project, config, task, extra)
    val existing = uniquenessCache.get(scope)
    if existing != null then existing
    else
      val prev = uniquenessCache.putIfAbsent(scope, scope)
      if prev == null then scope else prev

  val ThisScope: Scope = new Scope(This, This, This, This)
  val Global: Scope = new Scope(Zero, Zero, Zero, Zero)
  val ThisBuildScope: Scope = Scope(Select(ThisBuild), This, This, This)
  val GlobalScope: Scope = Global

  private[sbt] final val inIsDeprecated =
    "`in` is deprecated; migrate to slash syntax - https://www.scala-sbt.org/1.x/docs/Migrating-from-sbt-013x.html#slash"

  def resolveScope(thisScope: Scope, current: URI, rootProject: URI => String): Scope => Scope =
    resolveProject(current, rootProject) compose replaceThis(thisScope) compose subThisProject

  def resolveBuildScope(thisScope: Scope, current: URI): Scope => Scope =
    buildResolve(current) compose replaceThis(thisScope) compose subThisProject

  def replaceThis(thisScope: Scope): Scope => Scope =
    (scope: Scope) =>
      Scope(
        subThis(thisScope.project, scope.project),
        subThis(thisScope.config, scope.config),
        subThis(thisScope.task, scope.task),
        subThis(thisScope.extra, scope.extra)
      )

  def subThis[T](sub: ScopeAxis[T], into: ScopeAxis[T]): ScopeAxis[T] =
    if into == This then sub else into

  /**
   * `Select(ThisProject)` cannot be resolved by [[resolveProject]] (it doesn't know what to replace it with), so we
   * perform this transformation so that [[replaceThis]] picks it up.
   */
  def subThisProject: Scope => Scope = {
    case s @ Scope(Select(ThisProject), _, _, _) => s.copy(project = This)
    case s                                       => s
  }

  def fillTaskAxis(scope: Scope, key: AttributeKey[?]): Scope =
    scope.task match
      case _: Select[?] => scope
      case _            => scope.copy(task = Select(key))

  def mapReference(f: Reference => Reference): Scope => Scope = {
    case Scope(Select(ref), a, b, c) => Scope(Select(f(ref)), a, b, c)
    case x                           => x
  }
  def resolveProject(uri: URI, rootProject: URI => String): Scope => Scope =
    mapReference(ref => resolveReference(uri, rootProject, ref))
  def buildResolve(uri: URI): Scope => Scope =
    mapReference(ref => resolveBuildOnly(uri, ref))

  def resolveBuildOnly(current: URI, ref: Reference): Reference =
    ref match
      case br: BuildReference   => resolveBuild(current, br)
      case pr: ProjectReference => resolveProjectBuild(current, pr)
  def resolveBuild(current: URI, ref: BuildReference): BuildReference =
    ref match
      case ThisBuild     => BuildRef(current)
      case BuildRef(uri) => BuildRef(resolveBuild(current, uri))
  def resolveProjectBuild(current: URI, ref: ProjectReference): ProjectReference =
    ref match
      case LocalRootProject    => RootProject(current)
      case LocalProject(id)    => ProjectRef(current, id)
      case RootProject(uri)    => RootProject(resolveBuild(current, uri))
      case ProjectRef(uri, id) => ProjectRef(resolveBuild(current, uri), id)
      case ThisProject         => ThisProject // haven't exactly "resolved" anything..
      case LocalAggregate      => LocalAggregate
  def resolveBuild(current: URI, uri: URI): URI =
    if !uri.isAbsolute && current.isOpaque && uri.getSchemeSpecificPart == "." then
      current // this handles the shortcut of referring to the current build using "."
    else IO.directoryURI(current.resolve(uri))

  def resolveReference(
      current: URI,
      rootProject: URI => String,
      ref: Reference
  ): ResolvedReference =
    ref match
      case br: BuildReference   => resolveBuildRef(current, br)
      case pr: ProjectReference => resolveProjectRef(current, rootProject, pr)

  def resolveProjectRef(
      current: URI,
      rootProject: URI => String,
      ref: ProjectReference
  ): ProjectRef =
    ref match
      case LocalRootProject    => ProjectRef(current, rootProject(current))
      case LocalProject(id)    => ProjectRef(current, id)
      case RootProject(uri)    => val u = resolveBuild(current, uri); ProjectRef(u, rootProject(u))
      case ProjectRef(uri, id) => ProjectRef(resolveBuild(current, uri), id)
      case ThisProject         => sys.error("Cannot resolve ThisProject w/o the current project")
      case LocalAggregate      => sys.error("Cannot resolve LocalAggregate")
  def resolveBuildRef(current: URI, ref: BuildReference): BuildRef =
    ref match
      case ThisBuild     => BuildRef(current)
      case BuildRef(uri) => BuildRef(resolveBuild(current, uri))

  def display(config: ConfigKey): String = guessConfigIdent(config.name) + " /"

  def display(config: ConfigKey, configNameToIdent: String => String): String =
    configNameToIdent(config.name) + " /"

  private[sbt] val configIdents: Map[String, String] =
    Map(
      "scala-tool" -> "ScalaTool",
      "plugin" -> "CompilerPlugin"
    )
  private[sbt] val configIdentsInverse: Map[String, String] =
    configIdents map { _.swap }

  private[sbt] def guessConfigIdent(conf: String): String =
    configIdents.applyOrElse(conf, (x: String) => x.capitalize)

  private[sbt] def unguessConfigIdent(conf: String): String =
    configIdentsInverse.applyOrElse(conf, (x: String) => x.take(1).toLowerCase + x.drop(1))

  def displayConfigKey012Style(config: ConfigKey): String = config.name + ":"

  def display(scope: Scope, sep: String): String =
    displayMasked(scope, sep, showProject, ScopeMask())

  def display(scope: Scope, sep: String, showProject: Reference => String): String =
    displayMasked(scope, sep, showProject, ScopeMask())

  def display(
      scope: Scope,
      sep: String,
      showProject: Reference => String,
      configNameToIdent: String => String
  ): String =
    displayMasked(scope, sep, showProject, ScopeMask(), showZeroConfig = false, configNameToIdent)

  private[sbt] def displayPedantic(scope: Scope, sep: String): String =
    displayMasked(scope, sep, showProject, ScopeMask(), true)

  def displayMasked(scope: Scope, sep: String, mask: ScopeMask): String =
    displayMasked(scope, sep, showProject, mask)

  def displayMasked(scope: Scope, sep: String, mask: ScopeMask, showZeroConfig: Boolean): String =
    displayMasked(scope, sep, showProject, mask, showZeroConfig)

  def displayMasked(
      scope: Scope,
      sep: String,
      showProject: Reference => String,
      mask: ScopeMask
  ): String =
    displayMasked(scope, sep, showProject, mask, false)

  /**
   * Allows the user to override the result of `Scope.display` or `Scope.displayMasked` for a
   * particular scope. This can be used to enhance super shell and/or error reporting for tasks
   * that use mangled names. For example, one might have:
   * {{{
   *   val mangledKey = TaskKey[Unit]("foo_slash_bar")
   *   val attributeMap = AttributeMap.empty.put(Scope.customShowString("foo/bar"))
   *   val sanitizedKey = mangledKey.copy(scope = mangledKey.copy(extra = Select(attributeMap)))
   *   sanitizedKey := { ... }
   * }}}
   *
   * Now whenever the `foo_slash_bar` task specified by sanitizedKey is evaluated, it will display
   * "foo/bar" in super shell progress and in the error message if an error is thrown.
   */
  val customShowString = AttributeKey[String]("scope-custom-show-string")

  /**
   * unified slash style introduced in sbt 1.1.0.
   * By default, sbt will no longer display the Zero-config,
   * so `name` will render as `name` as opposed to `{uri}proj/Zero/name`.
   * Technically speaking an unspecified configuration axis defaults to
   * the scope delegation (first configuration defining the key, then Zero).
   */
  def displayMasked(
      scope: Scope,
      sep: String,
      showProject: Reference => String,
      mask: ScopeMask,
      showZeroConfig: Boolean
  ): String =
    displayMasked(scope, sep, showProject, mask, showZeroConfig, guessConfigIdent)

  def displayMasked(
      scope: Scope,
      sep: String,
      showProject: Reference => String,
      mask: ScopeMask,
      showZeroConfig: Boolean,
      configNameToIdent: String => String
  ): String =
    import scope.{ project, config, task, extra }
    extra.toOption
      .flatMap(_.get(customShowString))
      .getOrElse:
        val zeroConfig = if showZeroConfig then "Zero /" else ""
        val configPrefix = config.foldStrict(c => display(c, configNameToIdent), zeroConfig, "./")
        val taskPrefix = task.foldStrict(_.label + " /", "", "./")
        val extras = extra.foldStrict(_.entries.map(_.toString).toList, nil, nil)
        val postfix = if extras.isEmpty then "" else extras.mkString("(", ", ", ")")
        if scope == GlobalScope then "Global / " + sep + postfix
        else
          mask.concatShow(
            appendSpace(projectPrefix(project, showProject)),
            appendSpace(configPrefix),
            appendSpace(taskPrefix),
            sep,
            postfix
          )
  end displayMasked

  private[sbt] def appendSpace(s: String): String =
    if s == "" then ""
    else s + " "

  def equal(a: Scope, b: Scope, mask: ScopeMask): Boolean =
    (!mask.project || a.project == b.project) &&
      (!mask.config || a.config == b.config) &&
      (!mask.task || a.task == b.task) &&
      (!mask.extra || a.extra == b.extra)

  def projectPrefix(
      project: ScopeAxis[Reference],
      show: Reference => String = showProject // scruff: ignore(no_default_param)
  ): String =
    project.foldStrict(show, "Zero /", "./")

  def projectPrefix012Style(
      project: ScopeAxis[Reference],
      show: Reference => String = showProject // scruff: ignore(no_default_param)
  ): String =
    project.foldStrict(show, "*/", "./")

  def showProject = (ref: Reference) => Reference.display(ref) + " /"

  def showProject012Style = (ref: Reference) => Reference.display(ref) + "/"

  /** Extract the slash prefix, which would be used to invalidate tasks. */
  private[sbt] def projectScopePrefix(scope: Scope): String =
    scope.project match
      case Select(ref) =>
        scope.config match
          case Select(c) => s"${showProject(ref)} ${display(c)}"
          case _         => showProject(ref)
      case _ => ""

  // *Inherit functions should be immediate delegates and not include argument itself.  Transitivity will be provided by this method
  def delegates[Proj](
      refs: Seq[(ProjectRef, Proj)],
      configurations: Proj => Seq[ConfigKey],
      resolve: Reference => ResolvedReference,
      rootProject: URI => String,
      projectInherit: ProjectRef => Seq[ProjectRef],
      configInherit: (ResolvedReference, ConfigKey) => Seq[ConfigKey],
      taskInherit: AttributeKey[?] => Seq[AttributeKey[?]],
  ): Scope => Seq[Scope] =
    val index = delegates(refs, configurations, projectInherit, configInherit)
    scope => indexedDelegates(resolve, index, rootProject, taskInherit)(scope)

  private def indexedDelegates(
      resolve: Reference => ResolvedReference,
      index: DelegateIndex,
      rootProject: URI => String,
      taskInherit: AttributeKey[?] => Seq[AttributeKey[?]],
  )(rawScope: Scope): Seq[Scope] =
    val scope = Scope.replaceThis(GlobalScope)(rawScope)

    // This is a hot method that gets called many times
    def expandDelegateScopes(
        resolvedProj: ResolvedReference
    )(pLin: Seq[ScopeAxis[ResolvedReference]]): Vector[Scope] =
      val tLin = scope.task match
        case t @ Select(_) => linearize(t)(taskInherit)
        case _             => withZeroAxis(scope.task)
      // val eLin = withZeroAxis(scope.extra)
      // The following while loops handroll the nested for-expression + flatMap
      // projAxes flatMap nonProjectScopes(resolvedProj)
      //   ...
      //   for (c <- cLin; t <- tLin; e <- eLin) yield Scope(px, c, t, e)
      val res = Vector.newBuilder[Scope]
      val pIt = pLin.iterator
      while pIt.hasNext do
        val px = pIt.next()
        val p = px.toOption getOrElse resolvedProj
        val configProj = p match
          case pr: ProjectRef => pr
          case br: BuildRef   => ProjectRef(br.build, rootProject(br.build))
        val cLin = scope.config match
          case Select(conf) => index.config(configProj, conf)
          case _            => withZeroAxis(scope.config)
        val cLinIt = cLin.iterator
        while cLinIt.hasNext do
          val c = cLinIt.next()
          val tLinIt = tLin.iterator
          while tLinIt.hasNext do
            val t = tLinIt.next()
            if scope.extra.isSelect then
              res += Scope(px, c, t, scope.extra)
              ()
            res += Scope(px, c, t, Zero)
      res.result()
    end expandDelegateScopes

    scope.project match
      case Zero | This  => globalProjectDelegates(scope)
      case Select(proj) =>
        val resolvedProj = resolve(proj)
        val projAxes: Seq[ScopeAxis[ResolvedReference]] =
          resolvedProj match
            case pr: ProjectRef => index.project(pr)
            case br: BuildRef   =>
              List(Select(br): ScopeAxis[ResolvedReference], Zero: ScopeAxis[ResolvedReference])
        expandDelegateScopes(resolvedProj)(projAxes)
  end indexedDelegates

  private val zeroL = List(Zero)
  private val globalL = List(GlobalScope)

  def withZeroAxis[T](base: ScopeAxis[T]): Seq[ScopeAxis[T]] =
    if base.isSelect then base :: zeroL else zeroL

  def withGlobalScope(base: Scope): Seq[Scope] =
    if base == GlobalScope then globalL else base :: globalL

  def withRawBuilds(ps: Seq[ScopeAxis[ProjectRef]]): Seq[ScopeAxis[ResolvedReference]] =
    ps ++ ps.flatMap(rawBuild).distinct :+ Zero

  def rawBuild(ps: ScopeAxis[ProjectRef]): Seq[ScopeAxis[BuildRef]] = ps match
    case Select(ref) => Select(BuildRef(ref.build)) :: Nil
    case _           => Nil

  def delegates[Proj](
      refs: Seq[(ProjectRef, Proj)],
      configurations: Proj => Seq[ConfigKey],
      projectInherit: ProjectRef => Seq[ProjectRef],
      configInherit: (ResolvedReference, ConfigKey) => Seq[ConfigKey]
  ): DelegateIndex =
    val pDelegates = refs
      .map: (ref, project) =>
        (ref, delegateIndex(ref, configurations(project))(projectInherit, configInherit))
      .toMap
    new DelegateIndex0(pDelegates)
  private def delegateIndex(ref: ProjectRef, confs: Seq[ConfigKey])(
      projectInherit: ProjectRef => Seq[ProjectRef],
      configInherit: (ResolvedReference, ConfigKey) => Seq[ConfigKey]
  ): ProjectDelegates =
    val refDelegates = withRawBuilds(linearize(Select(ref), false)(projectInherit))
    val configs = confs map { c =>
      axisDelegates(configInherit, ref, c)
    }
    new ProjectDelegates(ref, refDelegates, configs.toMap)
  def axisDelegates[T](
      direct: (ResolvedReference, T) => Seq[T],
      ref: ResolvedReference,
      init: T
  ): (T, Seq[ScopeAxis[T]]) =
    (init, linearize(Select(init))(direct(ref, _)))

  // scruff: ignore(no_default_param)
  def linearize[T](axis: ScopeAxis[T], appendZero: Boolean = true)(
      inherit: T => Seq[T]
  ): Seq[ScopeAxis[T]] =
    axis match
      case Select(x)   => topologicalSort[T](x, appendZero)(inherit)
      case Zero | This => if appendZero then zeroL else Nil

  def topologicalSort[T](node: T, appendZero: Boolean)(
      dependencies: T => Seq[T]
  ): Seq[ScopeAxis[T]] =
    val o = Dag.topologicalSortUnchecked(node)(dependencies).map(x => Select(x): ScopeAxis[T])
    if appendZero then o ::: zeroL else o
  def globalProjectDelegates(scope: Scope): Seq[Scope] =
    if scope == GlobalScope then globalL
    else
      for
        c <- withZeroAxis(scope.config)
        t <- withZeroAxis(scope.task)
        e <- withZeroAxis(scope.extra)
      yield Scope(Zero, c, t, e)

  /**
   * Temporary data structure to capture first two axis using slash syntax.
   * In theory, we might be able to express this as type parameters of Scope,
   * like Scope[Select[ThisBuild.type], Select[ConfigKey], This, This] but then
   * scope becomes more complicated to deal with.
   */
  opaque type RefThenConfig = (ScopeAxis[Reference], ScopeAxis[ConfigKey])

  object RefThenConfig:
    def apply(project: ScopeAxis[Reference], config: ScopeAxis[ConfigKey]): RefThenConfig =
      (project, config)
    def apply(project: ScopeAxis[Reference], config: ConfigKey): RefThenConfig =
      (project, Select(config))

    extension (in: RefThenConfig)
      def project: ScopeAxis[Reference] = in._1
      def config: ScopeAxis[ConfigKey] = in._2
  end RefThenConfig
end Scope
