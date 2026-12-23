/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package internal

import java.net.URI
import Def.ScopedKey
import sbt.internal.util.complete.DefaultParsers.validID
import sbt.internal.util.Types.some
import sbt.internal.util.{ AttributeKey, Relation }
import sbt.librarymanagement.Configuration
import scala.collection.mutable

object KeyIndex:
  def empty: ExtendableKeyIndex = new KeyIndex0(emptyBuildIndex)

  def apply(
      known: Iterable[ScopedKey[?]],
      projects: Map[URI, Set[String]],
      configurations: Map[String, Seq[Configuration]]
  ): ExtendableKeyIndex =
    buildIndex(known, projects, configurations)

  def aggregate(
      known: Set[ScopedKey[?]],
      extra: BuildUtil[?],
      projects: Map[URI, Set[String]],
      configurations: Map[String, Seq[Configuration]]
  ): ExtendableKeyIndex =
    val aggregated =
      Aggregation.reverseAggregate(known.filter(k => validID(k.key.label)), extra)
    buildIndex(aggregated, projects, configurations)

  private def buildIndex(
      known: Iterable[ScopedKey[?]],
      projects: Map[URI, Set[String]],
      configurations: Map[String, Seq[Configuration]]
  ): ExtendableKeyIndex =
    val builds =
      new mutable.HashMap[Option[URI], mutable.HashMap[Option[String], ConfigIndexBuilder]]
    projects.foreach: (uri, ids) =>
      val projMap = new mutable.HashMap[Option[String], ConfigIndexBuilder]
      ids.foreach: id =>
        val configs = configurations.getOrElse(id, Seq())
        val identToName = new mutable.HashMap[String, String]
        val nameToIdent = new mutable.HashMap[String, String]
        configs.foreach: config =>
          identToName.put(config.id, config.name)
          nameToIdent.put(config.name, config.id)
        projMap.put(Option(id), new ConfigIndexBuilder(identToName, nameToIdent))
      builds.put(Option(uri), projMap)

    known.foreach: scoped =>
      if validID(scoped.key.label) then
        val (build, project) = scopeParts(scoped.scope.project.toOption)
        val projMap = builds.getOrElseUpdate(build, new mutable.HashMap)
        val confBuilder = projMap.getOrElseUpdate(
          project,
          new ConfigIndexBuilder(new mutable.HashMap, new mutable.HashMap)
        )
        confBuilder.add(scoped.scope.config.toOption, scoped.scope.task.toOption, scoped.key)

    val builtData = builds.iterator
      .map: (uri, projMap) =>
        val projData = projMap.iterator.map((id, cb) => id -> cb.build()).toMap
        uri -> new ProjectIndex(projData)
      .toMap
    new KeyIndex0(new BuildIndex(builtData))
  end buildIndex

  private def scopeParts(proj: Option[Reference]): (Option[URI], Option[String]) =
    proj match
      case Some(ProjectRef(uri, id)) => (Some(uri), Some(id))
      case Some(BuildRef(uri))       => (Some(uri), None)
      case _                         => (None, None)

  private final class AKeyIndexBuilder:
    private val forward = new mutable.HashMap[Option[AttributeKey[?]], mutable.HashSet[String]]
    private val reverse = new mutable.HashMap[String, mutable.HashSet[Option[AttributeKey[?]]]]

    def add(task: Option[AttributeKey[?]], key: AttributeKey[?]): Unit =
      val label = key.label
      forward.getOrElseUpdate(task, new mutable.HashSet) += label
      reverse.getOrElseUpdate(label, new mutable.HashSet) += task

    def build(): AKeyIndex =
      if forward.isEmpty then emptyAKeyIndex
      else
        val fwd = forward.iterator.map((k, v) => k -> v.toSet).toMap
        val rev = reverse.iterator.map((k, v) => k -> v.toSet).toMap
        new AKeyIndex(Relation.make(fwd, rev))
  end AKeyIndexBuilder

  private final class ConfigIndexBuilder(
      private val configIdentToName: mutable.HashMap[String, String],
      private val configNameToIdent: mutable.HashMap[String, String]
  ):
    private val data = new mutable.HashMap[String, (String, AKeyIndexBuilder)]
    private val noConfigKeys = new AKeyIndexBuilder

    def add(config: Option[ConfigKey], task: Option[AttributeKey[?]], key: AttributeKey[?]): Unit =
      config match
        case Some(c) =>
          val (configIdent, ki) = data.get(c.name) match
            case Some(existing) => existing
            case None           =>
              val ident = Scope.guessConfigIdent(c.name)
              val entry = (ident, new AKeyIndexBuilder)
              data.put(c.name, entry)
              if !configNameToIdent.contains(c.name) then configNameToIdent.put(c.name, ident)
              entry
          configIdentToName.put(configIdent, c.name)
          ki.add(task, key)
        case None =>
          noConfigKeys.add(task, key)

    def build(): ConfigIndex =
      val builtData = data.iterator
        .map:
          case (k, (_, ki)) => k -> ki.build()
        .toMap
      new ConfigIndex(
        builtData,
        configIdentToName.toMap,
        configNameToIdent.toMap,
        noConfigKeys.build()
      )
  end ConfigIndexBuilder

  def combine(indices: Seq[KeyIndex]): KeyIndex = new KeyIndex:
    def buildURIs = concat(_.buildURIs)
    def projects(uri: URI) = concat(_.projects(uri))
    def exists(project: Option[ResolvedReference]): Boolean = indices.exists(_.exists(project))
    def configs(proj: Option[ResolvedReference]) = concat(_.configs(proj))
    private[sbt] def configIdents(proj: Option[ResolvedReference]) = concat(_.configIdents(proj))
    private[sbt] def fromConfigIdent(proj: Option[ResolvedReference])(configIdent: String): String =
      indices.find(idx => idx.exists(proj)) match
        case Some(idx) => idx.fromConfigIdent(proj)(configIdent)
        case _         => Scope.unguessConfigIdent(configIdent)
    private[sbt] def toConfigIdent(proj: Option[ResolvedReference])(configName: String): String =
      indices.find(idx => idx.exists(proj)) match
        case Some(idx) => idx.toConfigIdent(proj)(configName)
        case _         => Scope.guessConfigIdent(configName)
    def tasks(proj: Option[ResolvedReference], conf: Option[String]) = concat(_.tasks(proj, conf))
    def tasks(proj: Option[ResolvedReference], conf: Option[String], key: String) =
      concat(_.tasks(proj, conf, key))
    def keys(proj: Option[ResolvedReference]) = concat(_.keys(proj))
    def keys(proj: Option[ResolvedReference], conf: Option[String]) = concat(_.keys(proj, conf))
    def keys(proj: Option[ResolvedReference], conf: Option[String], task: Option[AttributeKey[?]]) =
      concat(_.keys(proj, conf, task))
    def concat[T](f: KeyIndex => Set[T]): Set[T] =
      indices.foldLeft(Set.empty[T])((s, k) => s ++ f(k))
  private[sbt] def getOr[A, B](m: Map[A, B], key: A, or: B): B = m.getOrElse(key, or)
  private[sbt] def keySet[A, B](m: Map[Option[A], B]): Set[A] = m.keys.flatten.toSet
  private[sbt] val emptyAKeyIndex = new AKeyIndex(Relation.empty)
  private[sbt] val emptyConfigIndex =
    new ConfigIndex(Map.empty, Map.empty, Map.empty, emptyAKeyIndex)
  private[sbt] val emptyProjectIndex = new ProjectIndex(Map.empty)
  private[sbt] val emptyBuildIndex = new BuildIndex(Map.empty)
end KeyIndex

import KeyIndex.*

trait KeyIndex:
  // TODO, optimize
  def isEmpty(proj: Option[ResolvedReference], conf: Option[String]): Boolean =
    keys(proj, conf).isEmpty
  def isEmpty(
      proj: Option[ResolvedReference],
      conf: Option[String],
      task: Option[AttributeKey[?]]
  ): Boolean = keys(proj, conf, task).isEmpty

  def buildURIs: Set[URI]
  def projects(uri: URI): Set[String]
  def exists(project: Option[ResolvedReference]): Boolean
  def configs(proj: Option[ResolvedReference]): Set[String]
  def tasks(proj: Option[ResolvedReference], conf: Option[String]): Set[AttributeKey[?]]
  def tasks(
      proj: Option[ResolvedReference],
      conf: Option[String],
      key: String
  ): Set[AttributeKey[?]]
  def keys(proj: Option[ResolvedReference]): Set[String]
  def keys(proj: Option[ResolvedReference], conf: Option[String]): Set[String]
  def keys(
      proj: Option[ResolvedReference],
      conf: Option[String],
      task: Option[AttributeKey[?]]
  ): Set[String]
  private[sbt] def configIdents(project: Option[ResolvedReference]): Set[String]
  private[sbt] def fromConfigIdent(proj: Option[ResolvedReference])(configIdent: String): String
  private[sbt] def toConfigIdent(proj: Option[ResolvedReference])(configName: String): String
end KeyIndex
trait ExtendableKeyIndex extends KeyIndex:
  def add(scoped: ScopedKey[?]): ExtendableKeyIndex
  def addAggregated(scoped: ScopedKey[?], extra: BuildUtil[?]): ExtendableKeyIndex
// task axis <-> key
private[sbt] final class AKeyIndex(val data: Relation[Option[AttributeKey[?]], String]):
  def add(task: Option[AttributeKey[?]], key: AttributeKey[?]): AKeyIndex =
    new AKeyIndex(data + (task, key.label))
  def keys(task: Option[AttributeKey[?]]): Set[String] = data.forward(task)
  def allKeys: Set[String] = data._2s
  def tasks: Set[AttributeKey[?]] = data._1s.flatten
  def tasks(key: String): Set[AttributeKey[?]] = data.reverse(key).flatten

private[sbt] case class IdentifiableConfig(name: String, ident: Option[String])

/*
 * data contains the mapping between a configuration name and its keys.
 * configIdentToName contains the mapping between a configuration ident and its name
 * configNameToIdent contains the reverse mapping from name to ident for display purposes
 * noConfigKeys contains the keys without a configuration.
 */
private[sbt] final class ConfigIndex(
    val data: Map[String, AKeyIndex],
    val configIdentToName: Map[String, String],
    val configNameToIdent: Map[String, String],
    val noConfigKeys: AKeyIndex
):
  def add(
      config: Option[IdentifiableConfig],
      task: Option[AttributeKey[?]],
      key: AttributeKey[?]
  ): ConfigIndex =
    config match
      case Some(c) => addKeyWithConfig(c, task, key)
      case None    => addKeyWithoutConfig(task, key)

  def addKeyWithConfig(
      config: IdentifiableConfig,
      task: Option[AttributeKey[?]],
      key: AttributeKey[?]
  ): ConfigIndex =
    val keyIndex = data.getOrElse(config.name, emptyAKeyIndex)
    val configIdent = config.ident.getOrElse(Scope.guessConfigIdent(config.name))
    // Only add to configNameToIdent if not already present to preserve correct mappings from base()
    val updatedNameToIdent =
      if configNameToIdent.contains(config.name) then configNameToIdent
      else configNameToIdent.updated(config.name, configIdent)
    new ConfigIndex(
      data.updated(config.name, keyIndex.add(task, key)),
      configIdentToName.updated(configIdent, config.name),
      updatedNameToIdent,
      noConfigKeys
    )

  def addKeyWithoutConfig(task: Option[AttributeKey[?]], key: AttributeKey[?]): ConfigIndex =
    new ConfigIndex(data, configIdentToName, configNameToIdent, noConfigKeys.add(task, key))

  def keyIndex(conf: Option[String]): AKeyIndex = conf match
    case Some(c) => data.get(c).getOrElse(emptyAKeyIndex)
    case None    => noConfigKeys

  def configs: Set[String] = data.keySet
  private[sbt] lazy val idents: Set[String] = configIdentToName.keySet

  // Looks up the display identifier for a configuration name.
  // Falls back to guessing if the name is not in the index.
  private[sbt] def toConfigIdent(name: String): String =
    configNameToIdent.getOrElse(name, Scope.guessConfigIdent(name))

  // Looks up the configuration name from an identifier.
  // Falls back to guessing if the identifier is not in the index.
  private[sbt] def fromConfigIdent(ident: String): String =
    configIdentToName.getOrElse(ident, Scope.unguessConfigIdent(ident))
end ConfigIndex
private[sbt] object ConfigIndex

private[sbt] final class ProjectIndex(val data: Map[Option[String], ConfigIndex]):
  def add(
      id: Option[String],
      config: Option[IdentifiableConfig],
      task: Option[AttributeKey[?]],
      key: AttributeKey[?]
  ): ProjectIndex =
    new ProjectIndex(data updated (id, confIndex(id).add(config, task, key)))
  def confIndex(id: Option[String]): ConfigIndex = getOr(data, id, emptyConfigIndex)
  def projects: Set[String] = keySet(data)
private[sbt] final class BuildIndex(val data: Map[Option[URI], ProjectIndex]):
  def add(
      build: Option[URI],
      project: Option[String],
      config: Option[IdentifiableConfig],
      task: Option[AttributeKey[?]],
      key: AttributeKey[?]
  ): BuildIndex =
    new BuildIndex(data updated (build, projectIndex(build).add(project, config, task, key)))
  def projectIndex(build: Option[URI]): ProjectIndex = getOr(data, build, emptyProjectIndex)
  def builds: Set[URI] = keySet(data)
private[sbt] final class KeyIndex0(val data: BuildIndex) extends ExtendableKeyIndex:
  def buildURIs: Set[URI] = data.builds
  def projects(uri: URI): Set[String] = data.projectIndex(Some(uri)).projects
  def exists(proj: Option[ResolvedReference]): Boolean =
    val (build, project) = parts(proj)
    data.data.get(build).flatMap(_.data.get(project)).isDefined
  def configs(project: Option[ResolvedReference]): Set[String] = confIndex(project).configs

  private[sbt] def configIdents(project: Option[ResolvedReference]): Set[String] =
    confIndex(project).idents

  private[sbt] def fromConfigIdent(proj: Option[ResolvedReference])(configIdent: String): String =
    confIndex(proj).fromConfigIdent(configIdent)

  private[sbt] def toConfigIdent(proj: Option[ResolvedReference])(configName: String): String =
    confIndex(proj).toConfigIdent(configName)

  def tasks(proj: Option[ResolvedReference], conf: Option[String]): Set[AttributeKey[?]] =
    keyIndex(proj, conf).tasks
  def tasks(
      proj: Option[ResolvedReference],
      conf: Option[String],
      key: String
  ): Set[AttributeKey[?]] = keyIndex(proj, conf).tasks(key)
  def keys(proj: Option[ResolvedReference]): Set[String] =
    optConfigs(proj).foldLeft(Set.empty[String]) { (s, c) =>
      s ++ keys(proj, c)
    }
  def keys(proj: Option[ResolvedReference], conf: Option[String]): Set[String] =
    keyIndex(proj, conf).allKeys
  def keys(
      proj: Option[ResolvedReference],
      conf: Option[String],
      task: Option[AttributeKey[?]]
  ): Set[String] = keyIndex(proj, conf).keys(task)

  def keyIndex(proj: Option[ResolvedReference], conf: Option[String]): AKeyIndex =
    confIndex(proj).keyIndex(conf)
  def confIndex(proj: Option[ResolvedReference]): ConfigIndex =
    val (build, project) = parts(proj)
    data.projectIndex(build).confIndex(project)
  def parts(proj: Option[Reference]): (Option[URI], Option[String]) =
    proj match
      case Some(ProjectRef(uri, id)) => (Some(uri), Some(id))
      case Some(BuildRef(uri))       => (Some(uri), None)
      case _                         => (None, None)
  private def optConfigs(project: Option[ResolvedReference]): Seq[Option[String]] =
    None +: (configs(project).toSeq.map(some[String]))

  def addAggregated(scoped: ScopedKey[?], extra: BuildUtil[?]): ExtendableKeyIndex =
    if validID(scoped.key.label) then
      val aggregateProjects = Aggregation.reverseAggregate(Set(scoped), extra)
      aggregateProjects.foldLeft(this: ExtendableKeyIndex)(_.add(_))
    else this

  def add(scoped: ScopedKey[?]): ExtendableKeyIndex =
    if validID(scoped.key.label) then add0(scoped) else this
  private def add0(scoped: ScopedKey[?]): ExtendableKeyIndex =
    val (build, project) = parts(scoped.scope.project.toOption)
    add1(build, project, scoped.scope.config, scoped.scope.task, scoped.key)
  private def add1(
      uri: Option[URI],
      id: Option[String],
      config: ScopeAxis[ConfigKey],
      task: ScopeAxis[AttributeKey[?]],
      key: AttributeKey[?]
  ): ExtendableKeyIndex =
    val keyConfig = config.toOption.map(c => IdentifiableConfig(c.name, None))
    new KeyIndex0(data.add(uri, id, keyConfig, task.toOption, key))
end KeyIndex0
