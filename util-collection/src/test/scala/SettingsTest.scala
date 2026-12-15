/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal.util

import hedgehog.*
import hedgehog.runner.*

object SettingsTest extends Properties:
  val settingsUsage = SettingsUsage(SettingsExample())
  val settingsExample: settingsUsage.settingsExample.type = settingsUsage.settingsExample
  import settingsExample.*
  import settingsUsage.{ a, applied, b }

  override def tests: List[Test] = List(
    example("SettingsUsage evaluates to the documented values", testUsage),
    property("a chain of maps evaluates to its length", propChain),
    property("a chain of binds evaluates to its base", propBindChain),
    property("a bind may refer back to a completed setting", propAllowedReference),
    property(
      "a derived setting chain depends on the previous derived and a normal setting",
      propDerivedChain
    ),
    example(
      "derived settings replace the DerivedSetting in the Seq[Setting[?]]",
      testDerivedKeepsPosition
    ),
    property(
      "a DerivedSetting in a global scope is scoped under each project, allowing safe +=",
      propDerivedSettingsScope
    ),
    example(
      "ScopedKey equality and hashCode stay consistent and evaluate excludes local keys",
      testScopedKeyAndLocalExclusion
    ),
    example(
      "compiled caches delegate expansion per scope across derivation and delegation",
      testCompiledCachesDelegates
    ),
  )

  val expectedValues: List[Option[Int]] =
    None :: None :: None :: None :: None :: None :: Some(3) :: None ::
      Some(3) :: Some(9) :: Some(4) :: Some(9) :: Nil

  val ch = AttributeKey[Int]("ch")
  val chk = ScopedKey(Scope(0), ch)

  def testUsage: Result =
    Result.all(
      (for
        i <- 0 to 5
        k <- Seq(a, b)
      yield
        val expected = expectedValues(2 * i + (if k == a then 0 else 1))
        checkKey[Int](ScopedKey(Scope(i), k), expected, applied)
      ).toList
    )

  def chain(i: Int, prev: Initialize[Int]): Initialize[Int] =
    if i <= 0 then prev else chain(i - 1, prev(_ + 1))

  def chainBind(prev: Initialize[Int]): Initialize[Int] =
    flatMap(prev): v =>
      if v <= 0 then prev else chainBind(value(v - 1))

  def propChain: Property =
    for n <- Gen.int(Range.linear(1, 5000)).forAll
    yield singleIntTest(chain(n, value(0)), n)

  def propBindChain: Property =
    for n <- Gen.int(Range.linear(1, 5000)).forAll
    yield singleIntTest(chainBind(value(n)), 0)

  def propAllowedReference: Property =
    for intermediate <- Gen.int(Range.linear(0, 30)).forAll
    yield
      val top = value(intermediate)
      def iterate(init: Initialize[Int]): Initialize[Int] =
        flatMap(init): t =>
          if t <= 0 then top else iterate(value(t - 1))
      checkKey(chk, Some(intermediate), evaluate(setting(chk, iterate(top)) :: Nil))

  def propDerivedChain: Property =
    for nr <- Gen.int(Range.linear(1, 100)).forAll
    yield
      val scopedKeys = (0 until nr).toList.map(i => ScopedKey(Scope(0), AttributeKey[Int](s"k$i")))
      val last = scopedKeys.last
      val derivedSettings: Seq[Setting[Int]] =
        (chk :: scopedKeys)
          .sliding(2)
          .collect:
            case List(scoped0, scoped1) =>
              val nextInit =
                if scoped0 == chk then chk else scoped0.zipWith(chk)((p, _) => p + 1)
              derive(setting(scoped1, nextInit))
          .toSeq
      Result.all(
        List(
          checkKey(last, Some(nr - 1), evaluate(setting(chk, value(0)) +: derivedSettings))
            .log("not derived"),
          checkKey(last, None, evaluate(derivedSettings)).log("should not be derived"),
        )
      )

  def testDerivedKeepsPosition: Result =
    val a: ScopedKey[Int] = ScopedKey(Scope(0), AttributeKey[Int]("a"))
    val b: ScopedKey[Int] = ScopedKey(Scope(0), AttributeKey[Int]("b"))
    val ev1 = evaluate(
      Seq(
        setting(a, value(3)),
        setting(b, value(6)),
        derive(setting(b, a)),
        setting(a, value(5)),
        setting(b, value(8))
      )
    )
    val ev2 = evaluate(
      Seq(
        setting(a, value(3)),
        setting(b, value(6)),
        derive(setting(b, a)),
        setting(a, value(5))
      )
    )
    Result.all(
      List(
        checkKey(a, Some(5), ev1),
        checkKey(b, Some(8), ev1),
        checkKey(a, Some(5), ev2),
        checkKey(b, Some(5), ev2),
      )
    )
  end testDerivedKeepsPosition

  def propDerivedSettingsScope: Property =
    for nrProjects <- Gen.int(Range.linear(1, 100)).forAll
    yield
      val key = AttributeKey[Int]("key")
      val derivedKey = AttributeKey[Int]("derivedKey")
      val projectKeys = (1 to nrProjects).map(proj => ScopedKey(Scope(1, proj), key))
      val projectDerivedKeys = (1 to nrProjects).map(proj => ScopedKey(Scope(1, proj), derivedKey))
      val globalKey = ScopedKey(Scope(0), key)
      val globalDerivedKey = ScopedKey(Scope(0), derivedKey)
      val settings: Seq[Setting[?]] =
        derive(setting(globalDerivedKey, globalKey(_ + 1))) +:
          projectKeys.map(pk => setting(pk, value(0)))
      val ev = evaluate(settings)
      Result.all(
        checkKey(globalDerivedKey, None, ev) ::
          projectDerivedKeys.toList.map(pk => checkKey(pk, Some(1), ev))
      )

  def testScopedKeyAndLocalExclusion: Result =
    val key1 = AttributeKey[Int]("same")
    val key2 = AttributeKey[Int]("same")
    val otherKey = AttributeKey[Int]("other")
    val localKey = AttributeKey.local[Int]
    val sk1 = ScopedKey(Scope(1), key1)
    val sk2 = ScopedKey(Scope(1), key2)
    val skDiffScope = ScopedKey(Scope(2), key1)
    val skDiffKey = ScopedKey(Scope(1), otherKey)
    val skLocal = ScopedKey(Scope(1), localKey)
    val ev = evaluate(
      Seq(
        setting(skLocal, value(41)),
        setting(sk1, skLocal(_ + 1)),
      )
    )
    Result.all(
      List(
        (sk1 ==== sk2).log("equal ScopedKeys"),
        (sk1.hashCode ==== sk2.hashCode).log("equal hashCodes"),
        Result.assert(sk1 != skDiffScope).log("different scope"),
        Result.assert(sk1 != skDiffKey).log("different key"),
        checkKey(sk1, Some(42), ev),
        Result.assert(!ev.contains(skLocal)).log("local key excluded from data"),
        Result.assert(!ev.attributeKeys.contains(localKey)).log("local key excluded from keys"),
        (ev.scopes ==== Set(Scope(1))).log("scopes populated"),
      )
    )
  end testScopedKeyAndLocalExclusion

  def testCompiledCachesDelegates: Result =
    val calls = new java.util.concurrent.ConcurrentHashMap[Scope, Int]()
    val countingDelegates: Scope => Seq[Scope] = s =>
      calls.merge(s, 1, _ + _)
      delegates(s)
    val k1 = AttributeKey[Int]("k1")
    val k2 = AttributeKey[Int]("k2")
    val k3 = AttributeKey[Int]("k3")
    val k4 = AttributeKey[Int]("k4")
    val s0 = Scope(0)
    val s1 = Scope(1, 1)
    val settings: Seq[Setting[?]] = Seq(
      setting(ScopedKey(s0, k1), value(1)),
      derive(setting(ScopedKey(s0, k4), ScopedKey(s0, k2)(_ + 10))),
      setting(ScopedKey(s1, k2), ScopedKey(s1, k1)(_ + 1)),
      setting(ScopedKey(s1, k3), ScopedKey(s1, k1)(_ + 2)),
    )
    val _ = compiled(settings)(using countingDelegates, scopeLocal, showFullKey)
    Result
      .assert(calls.getOrDefault(s1, 0) == 1)
      .log(s"expected 1 call for $s1, got ${calls.get(s1)}")
  end testCompiledCachesDelegates

  def singleIntTest(i: Initialize[Int], expected: Int): Result =
    checkKey(chk, Some(expected), evaluate(setting(chk, i) :: Nil))

  def checkKey[A](key: ScopedKey[A], expected: Option[A], settings: Settings): Result =
    (settings.get(key) ==== expected).log(s"Key: $key")

  def evaluate(settings: Seq[Setting[?]]): Settings =
    makeWithCompiledMap(settings)(using delegates, scopeLocal, showFullKey)._2
end SettingsTest
