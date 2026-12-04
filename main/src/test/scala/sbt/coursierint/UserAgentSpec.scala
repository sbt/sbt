/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.coursierint

import hedgehog.*
import hedgehog.runner.*
import _root_.sbt.internal.Load
import _root_.sbt.internal.librarymanagement.UserAgent as SbtUserAgent
import _root_.sbt.util.Logger

object UserAgentSpec extends Properties:
  private val UserAgent =
    raw"""Coursier/\d+\.\d+ \(\+https://github\.com/coursier\) sbt/2\.0 \(\+https://www\.scala-sbt\.org/\)""".r

  override def tests: List[Test] =
    List(
      property(
        "defaultUserAgent only includes major.minor of sbt",
        versionGen.forAll.map { (major, minor, rest) =>
          val ua = LMCoursier.defaultUserAgent(s"$major.$minor$rest")
          Result.assert(ua.endsWith(s" sbt/$major.$minor (+https://www.scala-sbt.org/)"))
        }
      ),
      example(
        "defaultUserAgent only includes major.minor of Coursier",
        Result.assert(UserAgent.matches(LMCoursier.defaultUserAgent("2.0.0")))
      ),
      property(
        "UserAgent.sbt only includes major.minor of sbt",
        versionGen.forAll.map { (major, minor, rest) =>
          val ua = SbtUserAgent.sbt(s"$major.$minor$rest")
          Result.assert(ua == s"sbt/$major.$minor (+https://www.scala-sbt.org/)")
        }
      ),
      example(
        "the meta-build's compiler bridge resolution sends the coursier User-Agent",
        Result.assert(
          Load.bridgeCoursierConfiguration("2.1.0", Logger.Null).userAgent ==
            Some(LMCoursier.defaultUserAgent("2.1.0"))
        )
      ),
      example(
        "sbt.http.agent overrides the whole User-Agent",
        withSbtHttpAgent("custom/1.0") {
          Result
            .assert(SbtUserAgent.default("2.1.0") == "custom/1.0")
            .and(Result.assert(LMCoursier.defaultUserAgent("2.1.0") == "custom/1.0"))
        }
      ),
    )

  private def withSbtHttpAgent[A](value: String)(f: => A): A =
    val previous = sys.props.get(SbtUserAgent.property)
    sys.props(SbtUserAgent.property) = value
    try f
    finally
      previous match
        case Some(v) => System.setProperty(SbtUserAgent.property, v)
        case None    => System.clearProperty(SbtUserAgent.property)

  private def versionGen: Gen[(Int, Int, String)] =
    for
      major <- Gen.int(Range.linear(0, 100))
      minor <- Gen.int(Range.linear(0, 100))
      patch <- Gen.int(Range.linear(0, 100))
      suffix <- Gen.element1("", "-M2", "-RC1", "-SNAPSHOT", "-bin-20260924")
      rest <- Gen.element1("", s".$patch$suffix")
    yield (major, minor, rest)
end UserAgentSpec
