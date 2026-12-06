/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal

import hedgehog.*
import hedgehog.runner.*

import _root_.sbt.Classpaths
import _root_.sbt.librarymanagement.{ MavenRepository, Resolver }

object MissingResolversTest extends Properties:
  private val central = Resolver.DefaultMavenRepository
  private val sbtSnapshots = Classpaths.sbtMavenSnapshots
  private val google =
    MavenRepository("google", "https://maven-central.storage-download.googleapis.com/maven2/")
  private val authenticated =
    MavenRepository("sbt-authenticated", "https://private.example.com/maven2/")

  override def tests: List[Test] = List(
    example(
      "Maven Central under another name covers sbt's",
      check(
        Seq(central),
        Seq(
          Resolver.defaultLocal,
          MavenRepository("maven-central", "https://repo1.maven.org/maven2")
        ),
        Nil
      )
    ),
    example(
      "sbt's snapshot repository listed by the build is covered",
      check(Seq(sbtSnapshots), Seq(central, MavenRepository("snapshots", sbtSnapshots.root)), Nil)
    ),
    example(
      "sbt's snapshot repository not listed by the build is missing",
      check(Seq(sbtSnapshots), Seq(Resolver.defaultLocal, central), Seq(sbtSnapshots))
    ),
    example(
      "other roots don't cover Maven Central",
      check(Seq(central), Seq(google), Seq(central))
    ),
    example(
      "other resolvers aren't covered by another name, which credentials may go by",
      check(
        Seq(authenticated),
        Seq(MavenRepository("build-anonymous", "https://private.example.com/maven2")),
        Seq(authenticated)
      )
    ),
    example("other resolvers are covered by themselves", check(Seq(google), Seq(google), Nil)),
    example(
      "Ivy resolvers are covered by themselves only",
      check(
        Seq(Classpaths.sbtPluginReleases, Classpaths.typesafeReleases),
        Seq(Classpaths.sbtPluginReleases, Resolver.typesafeIvyRepo("releases")),
        Seq(Classpaths.typesafeReleases)
      )
    ),
  )

  private def check(
      resolvers: Seq[Resolver],
      existing: Seq[Resolver],
      expected: Seq[Resolver]
  ): Result =
    val actual = Compiler.missingResolvers(resolvers, existing)
    Result.assert(actual == expected).log(actual.toString)
end MissingResolversTest
