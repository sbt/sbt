/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package coursierint

import org.scalatest.flatspec.AnyFlatSpec
import sbt.internal.UserAgent

class UserAgentSpec extends AnyFlatSpec {
  private def withProps[A](props: (String, Option[String])*)(f: => A): A = {
    val previous = props.map { case (k, _) => k -> sys.props.get(k) }
    def set(kvs: Seq[(String, Option[String])]): Unit = kvs.foreach {
      case (k, Some(v)) => System.setProperty(k, v)
      case (k, None)    => System.clearProperty(k)
    }
    set(props)
    try f
    finally set(previous)
  }

  "LMCoursier.defaultUserAgent" should "include coursier and the major.minor sbt version" in {
    withProps("sbt.http.agent" -> None, "coursier.http.agent" -> None) {
      for (v <- Seq("1.13", "1.13.0", "1.13.2-RC1", "1.13.0-SNAPSHOT", "1.13.1-bin-20261202"))
        assert(
          LMCoursier.defaultUserAgent(v) ==
            "Coursier/2.1 (+https://github.com/coursier) sbt/1.13 (+https://www.scala-sbt.org/)"
        )
    }
  }

  it should "be overridden by sbt.http.agent" in {
    withProps("sbt.http.agent" -> Some("custom/1.0")) {
      assert(LMCoursier.defaultUserAgent("1.13.0") == "custom/1.0")
    }
  }

  it should "use coursier.http.agent for the coursier part" in {
    withProps("sbt.http.agent" -> None, "coursier.http.agent" -> Some("cs/9")) {
      assert(
        LMCoursier.defaultUserAgent("1.13.0") == "cs/9 sbt/1.13 (+https://www.scala-sbt.org/)"
      )
    }
  }

  "LMCoursier.setUpUserAgent" should "set the shaded coursier property" in {
    val key = LMCoursier.shadedCoursierUserAgentProperty
    withProps(key -> None, "sbt.http.agent" -> None, "coursier.http.agent" -> None) {
      LMCoursier.setUpUserAgent("1.13.0")
      assert(sys.props.get(key).contains(LMCoursier.defaultUserAgent("1.13.0")))
    }
  }

  it should "not override a value set by the user" in {
    val key = LMCoursier.shadedCoursierUserAgentProperty
    withProps(key -> Some("mine/1.0")) {
      LMCoursier.setUpUserAgent("1.13.0")
      assert(sys.props.get(key).contains("mine/1.0"))
    }
  }

  "UserAgent.default" should "identify sbt with its major.minor version" in {
    withProps("sbt.http.agent" -> None) {
      assert(UserAgent.default("1.13.0") == "sbt/1.13 (+https://www.scala-sbt.org/)")
      assert(UserAgent.default("weird") == "sbt/weird (+https://www.scala-sbt.org/)")
    }
  }
}
