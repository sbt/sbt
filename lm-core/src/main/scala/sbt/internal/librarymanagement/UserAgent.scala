/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package internal
package librarymanagement

import sbt.librarymanagement.CrossVersion

/**
 * The User-Agent sbt identifies itself with, sending only major.minor versions.
 * @see https://central.sonatype.org/faq/429-tooling-provider/#identify-your-tool-in-the-user-agent
 */
private[sbt] object UserAgent:
  val property: String = "sbt.http.agent"

  def sbt(sbtVersion: String): String =
    s"sbt/${majorMinor(sbtVersion)} (+https://www.scala-sbt.org/)"

  def default(sbtVersion: String): String =
    sys.props.getOrElse(property, sbt(sbtVersion))

  def majorMinor(version: String): String =
    CrossVersion.partialVersion(version).fold(version)((major, minor) => s"$major.$minor")
end UserAgent
