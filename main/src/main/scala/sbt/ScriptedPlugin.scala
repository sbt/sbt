/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt

import java.io.File

import sbt.Def.*
import sbt.Keys.*
import sbt.nio.Keys.*
import sbt.ProjectExtra.*
import sbt.ScopeFilter.Make.*
import sbt.SlashSyntax0.*
import sbt.internal.inc.ModuleUtilities
import sbt.internal.inc.classpath.ClasspathUtil
import sbt.internal.librarymanagement.cross.CrossVersionUtil
import sbt.internal.util.complete.{ DefaultParsers, Parser }
import sbt.io.*
import sbt.io.syntax.*
import sbt.librarymanagement.*
import sbt.librarymanagement.syntax.*
import sbt.nio.file.{ Glob, RecursiveGlob }
import scala.jdk.CollectionConverters.*

object ScriptedPlugin extends AutoPlugin:

  object autoImport:
    val ScriptedConf = Configurations.config("scripted-sbt").hide
    val ScriptedLaunchConf = Configurations.config("scripted-sbt-launch").hide

    val scriptedSbt = settingKey[String]("sbt version that is used when running scripted tests")
    val sbtLauncher = taskKey[File]("")
    val sbtTestDirectory = settingKey[File]("")
    val scriptedBufferLog = settingKey[Boolean]("")
    val scriptedClasspath = taskKey[PathFinder]("")
    val scriptedTests = taskKey[AnyRef]("")
    val scriptedBatchExecution =
      settingKey[Boolean]("Enables or disables batch execution for scripted.")
    val scriptedParallelInstances = settingKey[Int](
      "Configures the number of scripted instances for parallel testing, only used in batch mode."
    )
    val scriptedRun = taskKey[ScriptedRun]("")
    val scriptedLaunchOpts =
      settingKey[Seq[String]]("options to pass to jvm launching scripted tasks")
    val scriptedKeepTempDirectory =
      settingKey[Boolean](
        "If true, keeps the temporary directory after scripted tests complete for debugging."
      )
    val scriptedDependencies = taskKey[Unit]("")
    val scripted = inputKey[Unit]("")
  end autoImport
  import autoImport.*

  override lazy val globalSettings: Seq[Setting[?]] = Seq(
    scriptedBufferLog := true,
    scriptedLaunchOpts := Seq(),
    scriptedKeepTempDirectory := false,
  )

  override lazy val projectSettings: Seq[Setting[?]] = Seq(
    ivyConfigurations ++= Seq(ScriptedConf, ScriptedLaunchConf),
    scripted / includeFilter := AllPassFilter,
    scripted / excludeFilter := NothingFilter,
    scriptedSbt := (pluginCrossBuild / sbtVersion).value,
    sbtLauncher := Def.uncached(
      getJars(ScriptedLaunchConf)
        .map(_.get().head)
        .value
    ),
    sbtTestDirectory := sourceDirectory.value / "sbt-test",
    libraryDependencies ++= Seq(
      "org.scala-sbt" %% "scripted-sbt" % scriptedSbt.value % ScriptedConf,
      "org.scala-sbt" % "sbt-launch" % scriptedSbt.value % ScriptedLaunchConf
    ),
    scriptedClasspath := Def.uncached(getJars(ScriptedConf).value),
    scriptedTests := Def.uncached(scriptedTestsTask.value),
    scriptedParallelInstances := 1,
    scriptedBatchExecution := {
      val binVersion = CrossVersionUtil.binarySbtVersion(scriptedSbt.value)
      val versionParts =
        binVersion.split("\\.").flatMap(p => p.takeWhile(_.isDigit).toIntOption).take(2)
      versionParts match
        case Array(major, minor) => major > 1 || (major == 1 && minor >= 4)
        case _                   => false
    },
    scriptedRun := Def.uncached(scriptedRunTask.value),
    scriptedDependencies := Def.uncached {
      def use[A](@deprecated("unused", "") x: A*): Unit = () // avoid unused warnings
      val analysis = (Test / Keys.compile).value
      val pub = scriptedPublishTask.value
      use(analysis, pub)
    },
    scripted := scriptedTask.evaluated,
    scripted / watchTriggers += Glob(sbtTestDirectory.value, RecursiveGlob)
  )

  private def isolatesPublishing: Initialize[Boolean] =
    Def.setting(scriptedSbt.value == sbtVersion.value)

  private def scriptedPublishTask: Initialize[Task[Seq[Unit]]] =
    val deps = ScopeFilter(projects = inDependencies(ThisProject))
    Def.taskIf:
      if isolatesPublishing.value then scriptedPublishLocal.all(deps).value
      else publishLocal.all(deps).value

  private[sbt] def scriptedTestsTask: Initialize[Task[AnyRef]] =
    Def.task {
      val cp = scriptedClasspath.value.get().map(_.toPath)
      val loader = ClasspathUtil.toLoader(cp, scalaInstance.value.loader)
      try ModuleUtilities.getObject("sbt.scriptedtest.ScriptedTests", loader)
      catch
        case _: ClassNotFoundException =>
          ModuleUtilities.getObject("sbt.test.ScriptedTests", loader)
    }

  private[sbt] def scriptedRunTask: Initialize[Task[ScriptedRun]] = Def.task {
    ScriptedRun.of(scriptedTests.value, scriptedBatchExecution.value)
  }

  private[sbt] final case class ScriptedTestPage(page: Int, total: Int)

  private[sbt] def scriptedParser(scriptedBase: File): Parser[Seq[String]] =
    import DefaultParsers.*

    val scriptedFiles: NameFilter =
      ("test": NameFilter) | "test.script" | "pending" | "pending.script"
    val pairs = (scriptedBase * AllPassFilter * AllPassFilter * scriptedFiles).get() map {
      (f: File) =>
        val p = f.getParentFile
        (p.getParentFile.getName, p.getName)
    }
    val pairMap = pairs.groupBy(_._1).view.mapValues(_.map(_._2).toSet)

    val id = charClass(c => !c.isWhitespace && c != '/', "not whitespace and not '/'").+.string
    val groupP = token(id.examples(pairMap.keySet.toSet)) <~ token('/')

    // A parser for page definitions
    val pageNumber = (NatBasic & not('0', "zero page number")).flatMap { i =>
      if i <= pairs.size then Parser.success(i)
      else Parser.failure(s"$i exceeds the number of tests (${pairs.size})")
    }
    val pageP: Parser[ScriptedTestPage] = ("*" ~> pageNumber ~ ("of" ~> pageNumber)) flatMap {
      case (page, total) if page <= total => success(ScriptedTestPage(page, total))
      case (page, total)                  => failure(s"Page $page was greater than $total")
    }

    // Grabs the filenames from a given test group in the current page definition.
    def pagedFilenames(group: String, page: ScriptedTestPage): Seq[String] =
      val files = pairMap.get(group).toSeq.flatten.sortBy(_.toLowerCase)
      val pageSize = files.size / page.total
      // The last page may loose some values, so we explicitly keep them
      val dropped = files.drop(pageSize * (page.page - 1))
      if page.page == page.total then dropped
      else dropped.take(pageSize)

    def nameP(group: String) =
      token("*".id | id.examples(pairMap.getOrElse(group, Set.empty[String])))

    val PagedIds: Parser[Seq[String]] =
      for
        group <- groupP
        page <- pageP
        files = pagedFilenames(group, page)
      // TODO -  Fail the parser if we don't have enough files for the given page size
      // if !files.isEmpty
      yield files map (f => s"$group/$f")

    val testID = (for group <- groupP; name <- nameP(group) yield (group, name))
    val testIdAsGroup = matched(testID).map(test => Seq(test))

    // (token(Space) ~> matched(testID)).*
    (token(Space) ~> (PagedIds | testIdAsGroup)).*.map(_.flatten)
  end scriptedParser

  private[sbt] def scriptedTask: Initialize[InputTask[Unit]] =
    Def.inputTask {
      val args = scriptedParser(sbtTestDirectory.value).parsed
      Def.unit(scriptedDependencies.value)
      val repoOpt =
        if isolatesPublishing.value then
          List(s"-Dsbt.scripted.repository=${scriptedRepository.value.getAbsolutePath}")
        else Nil
      scriptedRun.value.run(
        sbtTestDirectory.value,
        scriptedBufferLog.value,
        args.toList.asJava,
        sbtLauncher.value,
        Fork.javaCommand((scripted / javaHome).value, "java").getAbsolutePath,
        (repoOpt ++ scriptedLaunchOpts.value).asJava,
        new java.util.ArrayList[File](),
        scriptedParallelInstances.value,
        scriptedKeepTempDirectory.value,
        (scripted / includeFilter).value,
        (scripted / excludeFilter).value,
      )
    }

  private def getJars(config: Configuration): Initialize[Task[PathFinder]] = Def.task {
    val converter = Keys.fileConverter.value
    PathFinder(
      Classpaths
        .managedJars(config, classpathTypes.value, Keys.update.value, converter)
        .map(_.data)
        .map(converter.toPath)
        .map(_.toFile())
    )
  }
end ScriptedPlugin
