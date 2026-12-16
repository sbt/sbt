/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package internal

object Scala3VersionMismatchSpec extends verify.BasicTestSuite:
  test("explains a newer Scala 3 minor version dependency"):
    val warning = LibraryManagement.scala3VersionMismatchWarning("3.7.4", "3.8.2").getOrElse("")
    assert(warning.contains("this project uses Scala 3.7.4 but a dependency requires Scala 3.8.2"))
    assert(warning.contains("Scala 3 binary compatibility is backward-only across minor versions."))
    assert(warning.startsWith("[sbt-6694] Scala 3 minor-version incompatibility\n\n"))
    assert(
      warning.contains(
        "https://docs.scala-lang.org/overviews/core/binary-compatibility-of-scala-releases.html"
      )
    )
    assert(warning.contains("Upgrade scalaVersion to at least 3.8.2"))
    assert(warning.contains("To fix this, either\n  - Upgrade scalaVersion"))
    assert(
      warning.contains("Run `evicted` to find which dependency brings in the newer Scala library.")
    )
    assert(LibraryManagement.scala3VersionMismatchWarning("3.8.2", "3.8.3").isEmpty)
end Scala3VersionMismatchSpec
