/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package internal

/**
 * The HTTP User-Agent sbt identifies itself with, as asked by Maven Central / Sonatype.
 *
 * Only major.minor versions are sent, to avoid the User-Agent being used for tracking.
 *
 * @see https://central.sonatype.org/faq/429-tooling-provider/#identify-your-tool-in-the-user-agent
 */
private[sbt] object UserAgent {

  /** Java property overriding the whole User-Agent, the same one the sbt launcher honours. */
  val sbtProperty: String = "sbt.http.agent"

  /** What coursier itself sends, minus any comments. */
  val coursier: String = "Coursier/2.1 (+https://github.com/coursier)"

  /** e.g. `sbt/1.13 (+https://www.scala-sbt.org/)` */
  def sbt(sbtVersion: String): String =
    s"sbt/${majorMinor(sbtVersion)} (+https://www.scala-sbt.org/)"

  /** The User-Agent for requests sbt makes itself, overridden by [[sbtProperty]]. */
  def default(sbtVersion: String): String =
    sys.props.getOrElse(sbtProperty, sbt(sbtVersion))

  private val MajorMinor = """^(\d+)\.(\d+)(?:\D.*)?$""".r

  private[sbt] def majorMinor(version: String): String = version match {
    case MajorMinor(major, minor) => s"$major.$minor"
    case _                        => version
  }
}
