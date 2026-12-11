/*
 * sbt
 * Copyright 2024, Scala Center
 * Copyright 2015 - 2023, Alexandre Archambault
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package lmcoursier.internal

import coursier.core.Authentication
import coursier.maven.SbtMavenRepository
import sbt.librarymanagement.{ MavenRepository, Resolver }
import sbt.util.Logger
import verify.*

// Maven Central and Google's mirrors of it only host releases, and Maven Central's snapshot
// repository only snapshots. Recognized by root, so that renamed resolvers count too.
object ResolversSpec extends BasicTestSuite:

  private def repository(
      resolver: Resolver,
      authentication: Option[Authentication]
  ): SbtMavenRepository =
    Resolvers.repository(resolver, Map.empty, Logger.Null, authentication, Nil) match
      case Some(repo: SbtMavenRepository) => repo
      case other => sys.error(s"Expected an SbtMavenRepository, got $other")

  private def hosts(resolver: Resolver): (Boolean, Boolean) =
    val repo = repository(resolver, None)
    (repo.releases, repo.snapshots)

  test("Maven Central and Google's mirrors of it only host releases") {
    val resolvers = Seq(
      Resolver.DefaultMavenRepository,
      Resolver.googleMavenCentral,
      Resolver.googleMavenCentralEu,
      Resolver.googleMavenCentralAsia,
      // as declared in a repositories file, under other names and without a trailing slash
      MavenRepository("maven-central", "https://repo1.maven.org/maven2"),
      MavenRepository(
        "google-central",
        "https://maven-central.storage-download.googleapis.com/maven2"
      )
    )
    for resolver <- resolvers do assert(hosts(resolver) == ((true, false)))
  }

  test("Maven Central's snapshot repository only hosts snapshots") {
    assert(hosts(Resolver.sonatypeCentralSnapshots) == ((false, true)))
    assert(
      hosts(
        MavenRepository("snapshots", "https://central.sonatype.com/repository/maven-snapshots/")
      ) == ((false, true))
    )
  }

  test("other repositories host both") {
    val resolvers = Seq(
      MavenRepository("proxy", "https://nexus.example.com/repository/maven-public/"),
      MavenRepository("apache-snapshots", "https://repository.apache.org/snapshots/"),
      MavenRepository("other-central", "https://repo1.maven.org/maven2-other/")
    )
    for resolver <- resolvers do assert(hosts(resolver) == ((true, true)))
  }

  test("authentication is kept") {
    val authentication = Authentication("user", "pass")
    val repo = repository(Resolver.DefaultMavenRepository, Some(authentication))
    assert(repo.authentication == Some(authentication))
    assert(!repo.snapshots)
    assert(repo.root == "https://repo1.maven.org/maven2")
  }

end ResolversSpec
