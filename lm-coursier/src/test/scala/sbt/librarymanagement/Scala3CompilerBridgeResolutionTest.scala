/*
 * sbt
 * Copyright 2024, Scala Center
 * Copyright 2015 - 2023, Alexandre Archambault
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.librarymanagement

import java.io.File
import java.nio.file.Files
import java.util.jar.JarOutputStream
import lmcoursier.{ CoursierConfiguration, CoursierDependencyResolution }
import org.scalatest.funsuite.AnyFunSuite
import sbt.io.IO
import sbt.util.Logger
import scala.util.Using

final class Scala3CompilerBridgeResolutionTest extends AnyFunSuite:
  test("resolve a Scala 3 compiler bridge published only in the Ivy compile configuration"):
    IO.withTemporaryDirectory: dir =>
      val scalaVersion = "3.8.3"
      val repository = new File(dir, "repo")
      val publication = new File(repository, s"org.example/scala3-sbt-bridge/$scalaVersion")
      val jar = new File(publication, "jars/scala3-sbt-bridge.jar")
      IO.createDirectory(jar.getParentFile)
      Using.resource(new JarOutputStream(Files.newOutputStream(jar.toPath)))(_ => ())
      IO.write(
        new File(publication, "ivys/ivy.xml"),
        s"""<ivy-module version="2.0">
           |  <info organisation="org.example" module="scala3-sbt-bridge" revision="$scalaVersion"/>
           |  <configurations><conf name="compile"/><conf name="optional"/></configurations>
           |  <publications><artifact name="scala3-sbt-bridge" type="jar" ext="jar" conf="compile"/></publications>
           |</ivy-module>""".stripMargin,
      )
      val resolver = Resolver.file("bridge-test", repository)(using Resolver.ivyStylePatterns)
      val engine = CoursierDependencyResolution(
        CoursierConfiguration()
          .withResolvers(Vector(resolver))
          .withCache(Some(new File(dir, "cache")))
          .withAutoScalaLibrary(false)
      )
      val module = engine.moduleDescriptor(
        ModuleDescriptorConfiguration(ModuleID("test", "consumer", "1.0"), ModuleInfo("consumer"))
          .withConfigurations(Vector(Configurations.Compile, Configurations.ZincTool))
          .withDependencies(
            ScalaArtifacts.compilerBridgeDependencies("org.example", scalaVersion).toVector
          )
      )
      val report = engine
        .update(module, UpdateConfiguration(), UnresolvedWarningConfiguration(), Logger.Null)
        .fold(w => throw w.resolveException, identity)
      val jars = report
        .configuration(Configurations.ZincTool.toConfigRef)
        .toVector
        .flatMap(_.modules.flatMap(_.artifacts.map(_._2.getCanonicalFile)))
      assert(jars == Vector(jar.getCanonicalFile))
end Scala3CompilerBridgeResolutionTest
