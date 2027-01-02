/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package plugins

import java.net.URI
import sbt.internal.util.complete.Parser
import DependencyTreeSettings.{
  Arg,
  ArgsParser,
  Fmt,
  FmtParser,
  ArtifactPattern,
  createArtifactPatternParser,
  withoutCrossSuffix
}
import sbt.internal.graph.ModuleGraph
import sbt.internal.graph.GraphModuleId
import sbt.internal.graph.Module

object DependencyTreeTest extends verify.BasicTestSuite:
  test("Parse args") {
    assert(parseArgs(List("help")) == List(Arg.Help))
    assert(parseArgs(List("--help")) == List(Arg.Help))
    assert(parseArgs(List("--quiet")) == List(Arg.Quiet))
    assert(parseArgs(List("--append")) == List(Arg.Append))
    assert(parseArgs(List("tree")) == List(Arg.Format(Fmt.Tree)))
    assert(parseArgs(List("--out", "/tmp/deps.txt")) == List(Arg.Out("/tmp/deps.txt")))
    assert(parseArgs(List("--browse")) == List(Arg.Browse))
  }

  test("Parse format") {
    assert(parseFormat("tree") == Fmt.Tree)
    assert(parseFormat("list") == Fmt.List)
    assert(parseFormat("stats") == Fmt.Stats)
    assert(parseFormat("json") == Fmt.Json)
    assert(parseFormat("html") == Fmt.Html)
    assert(parseFormat("graph") == Fmt.Graph)
  }

  test("ArtifactPatternParser with normal modules") {
    val graph = ModuleGraph(
      Seq(
        node("org1", "name1", "1.0"),
        node("org1", "name1", "2.0")
      ),
      Nil
    )
    val parser = createArtifactPatternParser(graph)

    // Test matching
    assert(
      Parser.parse(" org1 name1 1.0", parser) == Right(
        ArtifactPattern("org1", "name1", Some("1.0"))
      )
    )
    assert(
      Parser.parse(" org1 name1 2.0", parser) == Right(
        ArtifactPattern("org1", "name1", Some("2.0"))
      )
    )
    assert(Parser.parse(" org1 name1", parser) == Right(ArtifactPattern("org1", "name1", None)))
  }

  test("ArtifactPatternParser with completely empty graph") {
    val graph = ModuleGraph.empty
    val parser = createArtifactPatternParser(graph)

    // Should fallback to generic parser
    assert(
      Parser.parse(" org1 name1 1.0", parser) == Right(
        ArtifactPattern("org1", "name1", Some("1.0"))
      )
    )
  }

  test("ArtifactPatternParser should not throw RuntimeException on empty version") {
    val graph = ModuleGraph(
      Seq(
        node("org1", "name1", "")
      ),
      Nil
    )
    // This previously threw RuntimeException: String literal cannot be empty
    val parser = createArtifactPatternParser(graph)

    // Should parse org and name, version is None
    assert(Parser.parse(" org1 name1", parser) == Right(ArtifactPattern("org1", "name1", None)))
  }

  test("ArtifactPatternParser mixed valid and empty versions") {
    val graph = ModuleGraph(
      Seq(
        node("org1", "name1", ""),
        node("org1", "name1", "1.0")
      ),
      Nil
    )
    val parser = createArtifactPatternParser(graph)

    // Valid version should be selectable
    assert(
      Parser.parse(" org1 name1 1.0", parser) == Right(
        ArtifactPattern("org1", "name1", Some("1.0"))
      )
    )

    // No version should be selectable
    assert(Parser.parse(" org1 name1", parser) == Right(ArtifactPattern("org1", "name1", None)))
  }

  test("ArtifactPatternParser accepts names without the Scala version suffix") {
    val graph = ModuleGraph(Seq(node("org1", "name1_2.13", "1.0")), Nil)
    val parser = createArtifactPatternParser(graph)
    assert(Parser.parse(" org1 name1", parser) == Right(ArtifactPattern("org1", "name1", None)))
    assert(
      Parser.parse(" org1 name1 1.0", parser) == Right(
        ArtifactPattern("org1", "name1", Some("1.0"))
      )
    )
    assert(
      Parser.parse(" org1 name1_2.13", parser) == Right(
        ArtifactPattern("org1", "name1_2.13", None)
      )
    )
  }

  test("withoutCrossSuffix removes the Scala and platform suffix") {
    assert(withoutCrossSuffix("cats-core_2.13") == "cats-core")
    assert(withoutCrossSuffix("cats-core_3") == "cats-core")
    assert(withoutCrossSuffix("cats-core_sjs1_2.13") == "cats-core")
    assert(withoutCrossSuffix("cats-core_native0.5_3") == "cats-core")
    assert(withoutCrossSuffix("commons-io") == "commons-io")
  }

  test("openBrowser returns false when desktop API is unsupported") {
    val opened = DependencyTreeSettings.openBrowser(
      new URI("file:///tmp/deps.html"),
      sbt.util.Logger.Null,
      isDesktopSupported = false
    )
    assert(!opened)
  }

  test("openBrowser returns false when getting desktop throws") {
    val opened = DependencyTreeSettings.openBrowser(
      new URI("file:///tmp/deps.html"),
      sbt.util.Logger.Null,
      isDesktopSupported = true,
      getDesktop = throw new UnsupportedOperationException("Failed to open Wayland display")
    )
    assert(!opened)
  }

  def parseArgs(args: List[String]): Seq[Arg] =
    Parser.parse(" " + args.mkString(" "), ArgsParser) match
      case Right(args) => args
      case Left(err)   => sys.error(err)

  def parseFormat(fmt: String): Fmt =
    Parser.parse(fmt, FmtParser) match
      case Right(x)  => x
      case Left(err) => sys.error(err)

  def node(org: String, name: String, version: String): Module =
    Module(GraphModuleId(org, name, version), None, "", None, None, None)

end DependencyTreeTest
