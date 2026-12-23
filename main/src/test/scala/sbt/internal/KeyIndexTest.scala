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
import _root_.sbt.ScopeAxis.{ Select, Zero }
import _root_.sbt.internal.util.{ AttributeKey, Relation }
import _root_.sbt.librarymanagement.Configuration
import hedgehog.*
import hedgehog.runner.*

object KeyIndexTest extends Properties:
  override def tests: List[Test] = List(
    example("KeyIndex.apply matches incremental additions including colliding idents", testApply),
    example("KeyIndex.aggregate matches incremental addAggregated", testAggregate),
  )

  private val uri = URI.create("file:///tmp/build/")
  private val (p1, p2) = (ProjectRef(uri, "p1"), ProjectRef(uri, "p2"))
  private val projects = Map(uri -> Set("p1", "p2"))
  private val compileConf = Configuration.of("Compile", "compile")
  private val configs = Map(
    "p1" -> Seq(compileConf, Configuration.of("IntegrationTest", "it")),
    "p2" -> Seq(compileConf)
  )

  private def assertSameIndex(actual: KeyIndex, expected: KeyIndex): Result =
    val refs: List[Option[ResolvedReference]] = List(Some(p1), Some(p2), Some(BuildRef(uri)), None)
    val checks = List(
      actual.buildURIs ==== expected.buildURIs,
      actual.projects(uri) ==== expected.projects(uri)
    ) ++
      refs.flatMap: ref =>
        val confs = (actual.configs(ref) ++ expected.configs(ref)).toList
        val idents = (actual.configIdents(ref) ++ expected.configIdents(ref)).toList
        val confChecks = confs.flatMap: c =>
          val tasks = (actual.tasks(ref, Some(c)) ++ expected.tasks(ref, Some(c))).toList
          val ks = (actual.keys(ref, Some(c)) ++ expected.keys(ref, Some(c))).toList
          List(
            actual.keys(ref, Some(c)) ==== expected.keys(ref, Some(c)),
            actual.tasks(ref, Some(c)) ==== expected.tasks(ref, Some(c)),
            actual.toConfigIdent(ref)(c) ==== expected.toConfigIdent(ref)(c),
          ) ++ tasks.map(t =>
            actual.keys(ref, Some(c), Some(t)) ==== expected.keys(ref, Some(c), Some(t))
          ) ++ ks.map(k => actual.tasks(ref, Some(c), k) ==== expected.tasks(ref, Some(c), k))
        List(
          actual.exists(ref) ==== expected.exists(ref),
          actual.configs(ref) ==== expected.configs(ref),
          actual.configIdents(ref) ==== expected.configIdents(ref),
          actual.keys(ref) ==== expected.keys(ref),
          actual.keys(ref, None) ==== expected.keys(ref, None),
        ) ++ confChecks ++
          idents.map(i => actual.fromConfigIdent(ref)(i) ==== expected.fromConfigIdent(ref)(i))
    Result.all(checks)
  end assertSameIndex

  private def testApply: Result =
    val (k1, k2, k3, k4) = (
      AttributeKey[String]("a"),
      AttributeKey[String]("b"),
      AttributeKey[String]("c"),
      AttributeKey[String]("d")
    )
    val (kTask, kInvalid) = (AttributeKey[String]("myTask"), AttributeKey[String]("not valid id"))
    val known = Seq(
      Def.ScopedKey(Scope(Select(p1), Select(ConfigKey("compile")), Zero, Zero), k1),
      Def.ScopedKey(Scope(Select(p1), Select(ConfigKey("it")), Select(kTask), Zero), k2),
      Def.ScopedKey(Scope(Select(p1), Select(ConfigKey("plugin")), Zero, Zero), k1),
      Def.ScopedKey(Scope(Select(p1), Select(ConfigKey("compilerPlugin")), Zero, Zero), k2),
      Def.ScopedKey(Scope(Select(p1), Select(ConfigKey("plugin")), Zero, Zero), k4),
      Def.ScopedKey(Scope(Select(p1), Zero, Zero, Zero), k3),
      Def.ScopedKey(Scope(Select(p1), Select(ConfigKey("compile")), Zero, Zero), kInvalid),
      Def.ScopedKey(Scope(Select(BuildRef(uri)), Zero, Zero, Zero), k3),
      Def.ScopedKey(Scope.Global, k3),
    )
    val built = KeyIndex(known, projects, configs)
    val incremental = known.foldLeft(KeyIndex(Nil, projects, configs))(_.add(_))
    Result.all(
      List(
        assertSameIndex(built, incremental),
        (built.fromConfigIdent(Some(p1))("CompilerPlugin") ==== "plugin").log("last-write-wins"),
        (built.toConfigIdent(Some(p1))("it") ==== "IntegrationTest").log("base ident preserved"),
      )
    )
  end testApply

  private def testAggregate: Result =
    val (k1, k2) = (AttributeKey[String]("a"), AttributeKey[String]("childOnlyKey"))
    val known = Set[Def.ScopedKey[?]](
      Def.ScopedKey(Scope(Select(p1), Select(ConfigKey("compile")), Zero, Zero), k1),
      Def.ScopedKey(Scope(Select(p2), Select(ConfigKey("compile")), Zero, Zero), k2),
    )
    val extra = new BuildUtil[Unit](
      KeyIndex.empty,
      Def.empty(using _ => Nil),
      uri,
      _ => "p1",
      (_, _) => (),
      _ => Seq(ConfigKey("compile")),
      Relation.empty[ProjectRef, ProjectRef] + (p1, p2),
    )
    val built = KeyIndex.aggregate(known, extra, projects, configs)
    val incremental = known.foldLeft(KeyIndex(Nil, projects, configs))(_.addAggregated(_, extra))
    Result.all(
      List(
        assertSameIndex(built, incremental),
        Result
          .assert(built.keys(Some(p1), Some("compile")).contains("childOnlyKey"))
          .log("aggregated"),
      )
    )
  end testAggregate
end KeyIndexTest
