/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package scriptedtest

import java.io.{ FileNotFoundException, IOException }
import java.net.SocketException
import java.nio.file.Files
import java.util.Properties
import java.util.concurrent.ForkJoinPool

import sbt.internal.io.Resources
import sbt.internal.scripted.*
import RemoteSbtCreatorProp.*

import scala.collection.parallel.ForkJoinTaskSupport
import scala.collection.mutable
import scala.util.control.NonFatal

final class ScriptedTests(
    resourceBaseDirectory: File,
    bufferLog: Boolean,
    javaCommand: String,
    launchOpts: Seq[String],
):
  def this(
      resourceBaseDirectory: File,
      bufferLog: Boolean,
      launchOpts: Seq[String],
  ) = this(resourceBaseDirectory, bufferLog, "java", launchOpts)

  import ScriptedTests.TestRunner

  private val testResources = new Resources(resourceBaseDirectory)

  val ScriptFilename = "test"
  val PendingScriptFilename = "pending"

  /** Returns a sequence of test runners that have to be applied in the call site. */
  def singleScriptedTest(
      group: String,
      name: String,
      prescripted: File => Unit,
      log: Logger,
      prop: RemoteSbtCreatorProp
  ): Seq[TestRunner] =

    // Test group and names may be file filters (like '*')
    for
      groupDir <- (resourceBaseDirectory * group).get()
      nme <- (groupDir * name).get()
      if !(nme.isFile)
    yield
      val g = groupDir.getName
      val n = nme.getName
      val label = s"$g / $n"
      () =>
        log.info(s"Running $label")
        val result = testResources.readWriteResourceDirectory(g, n) { testDirectory =>
          val buffer = new BufferedLogger(new FullLogger(log))
          val singleTestRunner = () =>
            val handlers = createScriptedHandlers(testDirectory, buffer, prop)
            val runner = new BatchScriptRunner
            val states = new mutable.HashMap[StatementHandler, StatementHandler#State]()
            commonRunTest(label, testDirectory, prescripted, handlers, runner, states, buffer)
          runOrHandleDisabled(label, testDirectory, singleTestRunner, buffer)
        }
        Seq(result)

  private def createScriptedHandlers(
      testDir: File,
      buffered: Logger,
      prop: RemoteSbtCreatorProp
  ): Map[Char, StatementHandler] =
    val fileHandler = new FileCommands(testDir)
    val opts = ScriptedTests
      .isolatedRepos(testDir)
      .map((key, repo) => s"-D$key=${repo.getAbsolutePath}") ++ launchOpts
    val remoteSbtCreator =
      prop match
        case LauncherBased(launcherJar) =>
          new LauncherBasedRemoteSbtCreator(testDir, launcherJar, buffered, javaCommand, opts)
        case RunFromSourceBased(scalaVersion, sbtVersion, classpath) =>
          new RunFromSourceBasedRemoteSbtCreator(
            testDir,
            buffered,
            javaCommand,
            opts,
            scalaVersion,
            sbtVersion,
            classpath
          )
    val sbtHandler = new SbtHandler(remoteSbtCreator)
    Map('$' -> fileHandler, '>' -> sbtHandler, '#' -> CommentHandler)
  end createScriptedHandlers

  def batchScriptedRunner(
      testGroupAndNames: Seq[(String, String)],
      prescripted: File => Unit,
      sbtInstances: Int,
      prop: RemoteSbtCreatorProp,
      log: Logger,
      keepTempDirectory: Boolean = false, // scruff: ignore(no_default_param)
  ): Seq[TestRunner] =
    batchScriptedRunner(
      testGroupAndNames,
      prescripted,
      sbtInstances,
      prop,
      log,
      keepTempDirectory,
      AllPassFilter,
      NothingFilter,
    )

  /** Returns a sequence of test runners that have to be applied in the call site. */
  def batchScriptedRunner(
      testGroupAndNames: Seq[(String, String)],
      prescripted: File => Unit,
      sbtInstances: Int,
      prop: RemoteSbtCreatorProp,
      log: Logger,
      keepTempDirectory: Boolean,
      includeFilter: java.io.FileFilter,
      excludeFilter: java.io.FileFilter,
  ): Seq[TestRunner] =
    // Test group and names may be file filters (like '*')
    val groupAndNameDirs =
      for
        (group, name) <- testGroupAndNames
        groupDir <- (resourceBaseDirectory * group).get()
        testDir <- (groupDir * name).get()
        if !testDir.isFile
        if includeFilter.accept(testDir) && !excludeFilter.accept(testDir)
      yield (groupDir, testDir)

    type TestInfo = ((String, String), File)

    val labelsAndDirs = groupAndNameDirs.map { (groupDir, nameDir) =>
      val groupName = groupDir.getName
      val testName = nameDir.getName
      val testDirectory = testResources.readOnlyResourceDirectory(groupName, testName)
      (groupName, testName) -> testDirectory
    }

    if labelsAndDirs.isEmpty then List()
    else
      val totalSize = labelsAndDirs.size
      val batchSize = totalSize / sbtInstances match
        case 0 => 1
        case s => s

      def logTests(size: Int, how: String) =
        log.info(
          f"Running $size / $totalSize (${size * 100d / totalSize}%3.2f%%) scripted tests with $how"
        )
      logTests(labelsAndDirs.size, prop.toString)

      if keepTempDirectory && labelsAndDirs.size > 1 then
        sys.error(
          s"scriptedKeepTempDirectory requires exactly one test, but ${labelsAndDirs.size} tests were requested"
        )

      def createTestRunners(tests: Seq[TestInfo]): Seq[TestRunner] =
        tests
          .sortBy(_._1)
          .grouped(batchSize)
          .map { batch => () =>
            if keepTempDirectory then
              val tempDir = IO.createTemporaryDirectory
              log.info(s"Temporary directory for scripted tests: ${tempDir.getAbsolutePath}")
              runBatchedTests(batch, tempDir, prescripted, prop, log, keepTempDirectory)
            else
              IO.withTemporaryDirectory {
                runBatchedTests(batch, _, prescripted, prop, log, keepTempDirectory)
              }
          }
          .toList

      createTestRunners(labelsAndDirs)
    end if
  end batchScriptedRunner

  /**
   * Defines the batch execution of scripted tests.
   *
   * Scripted tests are run one after the other one recycling the handlers, under
   * the assumption that handlers do not produce side effects that can change scripted
   * tests' behaviours.
   *
   * In batch mode, the test runner performs these operations between executions:
   *
   * 1. Delete previous test files in the common test directory.
   * 2. Copy over next test files to the common test directory.
   * 3. Reload the sbt handler.
   *
   * @param groupedTests The labels and directories of the tests to run.
   * @param tempTestDir The common test directory.
   * @param preHook The hook to run before scripted execution.
   * @param log The logger.
   */
  private def runBatchedTests(
      groupedTests: Seq[((String, String), File)],
      tempTestDir: File,
      preHook: File => Unit,
      prop: RemoteSbtCreatorProp,
      log: Logger,
      keepTempDirectory: Boolean
  ): Seq[Option[String]] =

    val runner = new BatchScriptRunner
    val buffer = new BufferedLogger(new FullLogger(log))
    val handlers = createScriptedHandlers(tempTestDir, buffer, prop)
    val states = new BatchScriptRunner.States
    val seqHandlers = handlers.values.toList
    runner.initStates(states, seqHandlers)

    // Delete test contents between runs, but preserve global dirs.
    // Uses manual recursion to avoid following symlinks (sbt/sbt#7331).
    val view = sbt.nio.file.FileTreeView.default
    val base = tempTestDir.getCanonicalFile.toGlob
    val global = base / "global"
    val globalLogging = base / ** / "global-logging"
    def recursiveFilter(glob: Glob): PathFilter = (glob: PathFilter) || glob / **
    val keep: PathFilter = recursiveFilter(global) || recursiveFilter(globalLogging)
    def deleteContents(dir: java.nio.file.Path): Unit =
      view
        .list(Glob(dir, AnyPath), !keep)
        .foreach:
          case (p, attrs) if attrs.isDirectory && !attrs.isSymbolicLink =>
            deleteContents(p)
            try Files.deleteIfExists(p)
            catch
              case _: IOException =>
          case (p, _) =>
            try Files.deleteIfExists(p)
            catch
              case _: IOException =>
                try
                  p.toFile.setWritable(true)
                  Files.deleteIfExists(p)
                catch case _: IOException => ()
    val tempTestPath = tempTestDir.getCanonicalFile.toPath

    def runBatchTests =
      groupedTests.map { case ((group, name), originalDir) =>
        val label = s"$group/$name"
        log.info(s"Running $label")
        val targetGlobal = new File(tempTestDir, "global")
        val reposForce = new File(targetGlobal, "repositories_force")
        if reposForce.exists() then IO.delete(reposForce)
        val repos = new File(targetGlobal, "repositories")
        if repos.exists() then IO.delete(repos)
        ScriptedTests
          .isolatedRepos(tempTestDir)
          .foreach: (_, repo) =>
            if repo.exists() then IO.delete(repo)
        // Copy test's contents and reload the sbt instance to pick them up
        IO.copyDirectory(originalDir, tempTestDir)

        val runTest = () =>
          def sbtHandlerError = sys error "Missing sbt handler. Scripted is misconfigured."
          val sbtHandler = handlers.getOrElse('>', sbtHandlerError)

          val wrapHook = (file: File) =>
            preHook(file)
            // Reload only when a previous sbt instance exists; a new instance already loads the project on boot
            if states(sbtHandler) != None then
              val statement =
                Statement("reload;initialize", Nil, successExpected = true, line = -1)
              try runner.processStatement(sbtHandler, statement, states)
              catch
                case t: Throwable =>
                  val newMsg = "Reload for scripted batch execution failed."
                  throw new TestException(statement, newMsg, t)

          commonRunTest(label, tempTestDir, wrapHook, handlers, runner, states, buffer)

        // Run the test and delete files (except global that holds local scala jars)
        val result = runOrHandleDisabled(label, tempTestDir, runTest, buffer)
        if !keepTempDirectory then deleteContents(tempTestPath)
        result
      }

    try runBatchTests
    finally runner.cleanUpHandlers(seqHandlers, states)
  end runBatchedTests

  private def runOrHandleDisabled(
      label: String,
      testDirectory: File,
      runTest: () => Option[String],
      log: Logger
  ): Option[String] =
    val existsDisabled = new File(testDirectory, "disabled").isFile
    if !existsDisabled then runTest()
    else
      log.info(s"D $label [DISABLED]")
      None

  private val PendingLabel = "[PENDING]"

  private def commonRunTest(
      label: String,
      testDirectory: File,
      preScriptedHook: File => Unit,
      handlers: Map[Char, StatementHandler],
      runner: BatchScriptRunner,
      states: BatchScriptRunner.States,
      log: BufferedLogger
  ): Option[String] =
    if bufferLog then log.record()

    val (file, pending) =
      val normal = (new File(testDirectory, ScriptFilename), false)
      val normalScript = (new File(testDirectory, s"$ScriptFilename.script"), false)
      val pending = (new File(testDirectory, PendingScriptFilename), true)
      val pendingScript = (new File(testDirectory, s"$PendingScriptFilename.script"), true)

      List(pending, pendingScript, normal, normalScript).find(_._1.isFile) match
        case Some(script) => script
        case None         => throw new FileNotFoundException("no test scripts found")

    val pendingMark: String = if pending then PendingLabel else ""

    def testFailed(t: Throwable): Option[String] =
      if pending then log.clear() else log.stop()
      log.error(s"x $label $pendingMark")
      if !NonFatal(t) then throw t // We make sure fatal errors are rethrown
      if t.isInstanceOf[TestException] then
        t.getCause match
          case null | _: SocketException => log.error(s" Cause of test exception: ${t.getMessage}")
          case _                         => if !pending then t.printStackTrace()
      if pending then None else Some(label)

    import scala.util.control.Exception.catching
    catching(classOf[TestException]).withApply(testFailed).andFinally(log.clear()).apply {
      preScriptedHook(testDirectory)
      val parser = new TestScriptParser(handlers)
      val handlersAndStatements = parser.parse(file, stripQuotes = false)
      runner.apply(handlersAndStatements, states)

      // Handle successful tests
      log.info(s"+ $label $pendingMark")
      if pending then
        log.clear()
        log.error(" Pending test passed. Mark as passing to remove this failure.")
        Some(label)
      else
        log.play()
        None
    }
  end commonRunTest
end ScriptedTests

object ScriptedTests extends ScriptedRunner:

  /** Represents the function that runs the scripted tests, both in single or batch mode. */
  type TestRunner = () => Seq[Option[String]]

  /** Publish targets of the forked sbt, under `global/`, which a batch keeps between tests. */
  private def isolatedRepos(testDir: File): List[(String, File)] =
    val global = new File(testDir, "global")
    List("sbt.local_repository" -> "local-repo", "maven.repo.local" -> "m2-repo")
      .map((key, name) => key -> new File(global, name))

  def main(args: Array[String]): Unit =
    val directory = new File(args(0))
    val buffer = args(1).toBoolean
    val sbtVersion = args(2)
    val defScalaVersion = args(3)
    //  val buildScalaVersions = args(4)
    // val bootProperties = new File(args(5))
    val tests = args.drop(6)
    val logger = TestConsoleLogger()
    val cp = System.getProperty("java.class.path", "").split(java.io.File.pathSeparator).map(file)
    runInParallel(
      directory,
      buffer,
      tests,
      logger,
      Array[String](),
      new java.util.ArrayList[File],
      defScalaVersion,
      sbtVersion,
      cp,
      1
    )
  end main
end ScriptedTests

/** Runner for `scripted`. Not be confused with ScriptRunner. */
class ScriptedRunner:

  /**
   * This is the entry point used by sbt-scripted 0.13.18.
   * Removing this method will break sbt plugin cross building.
   * See https://github.com/sbt/sbt/issues/3245
   * See https://github.com/sbt/sbt/blob/v0.13.18/scripted/plugin/src/main/scala/sbt/ScriptedPlugin.scala#L39
   */
  def run(
      resourceBaseDirectory: File,
      bufferLog: Boolean,
      tests: Array[String],
      launcherJar: File,
      launchOpts: Array[String],
  ): Unit =
    val logger = TestConsoleLogger()
    run(
      resourceBaseDirectory,
      bufferLog,
      tests,
      logger,
      javaCommand = "java",
      launchOpts,
      prescripted = new java.util.ArrayList[File],
      LauncherBased(launcherJar),
      1,
      parallelExecution = false,
    )

  /**
   * This is the entry point used by SbtPlugin in sbt 1.2.x, 1.3.x, 1.4.x etc.
   * Removing this method will break scripted and sbt plugin cross building.
   * See https://github.com/sbt/sbt/issues/3245
   * See https://github.com/sbt/sbt/blob/v1.2.8/main/src/main/scala/sbt/ScriptedPlugin.scala#L109-L113
   */
  def run(
      resourceBaseDirectory: File,
      bufferLog: Boolean,
      tests: Array[String],
      launcherJar: File,
      launchOpts: Array[String],
      prescripted: java.util.List[File],
  ): Unit =
    val logger = TestConsoleLogger()
    run(
      resourceBaseDirectory,
      bufferLog,
      tests,
      logger,
      javaCommand = "java",
      launchOpts,
      prescripted,
      LauncherBased(launcherJar),
      Int.MaxValue,
      parallelExecution = false,
    )
  end run

  /**
   * This is the entry point used by SbtPlugin in sbt 2.0.x etc.
   * Removing this method will break scripted and sbt plugin cross building.
   * See https://github.com/sbt/sbt/issues/3245
   */
  def run(
      resourceBaseDirectory: File,
      bufferLog: Boolean,
      tests: Array[String],
      launcherJar: File,
      javaCommand: String,
      launchOpts: Array[String],
      prescripted: java.util.List[File],
  ): Unit =
    val logger = TestConsoleLogger()
    run(
      resourceBaseDirectory,
      bufferLog,
      tests,
      logger,
      javaCommand,
      launchOpts,
      prescripted,
      LauncherBased(launcherJar),
      Int.MaxValue,
      parallelExecution = false,
    )
  end run

  def run(
      resourceBaseDirectory: File,
      bufferLog: Boolean,
      tests: Array[String],
      launcherJar: File,
      javaCommand: String,
      launchOpts: Array[String],
      prescripted: java.util.List[File],
      keepTempDirectory: Boolean,
  ): Unit =
    val logger = TestConsoleLogger()
    run(
      resourceBaseDirectory,
      bufferLog,
      tests,
      logger,
      javaCommand,
      launchOpts,
      prescripted,
      LauncherBased(launcherJar),
      Int.MaxValue,
      parallelExecution = false,
      keepTempDirectory,
    )
  end run

  /** Entry point with configurable include/exclude filters. */
  def run(
      resourceBaseDirectory: File,
      bufferLog: Boolean,
      tests: java.util.List[String],
      launcherJar: File,
      javaCommand: String,
      launchOpts: java.util.List[String],
      prescripted: java.util.List[File],
      keepTempDirectory: Boolean,
      includeFilter: java.io.FileFilter,
      excludeFilter: java.io.FileFilter,
  ): Unit =
    val logger = TestConsoleLogger()
    run(
      resourceBaseDirectory,
      bufferLog,
      tests.toArray(Array.empty[String]),
      logger,
      javaCommand,
      launchOpts.toArray(Array.empty[String]),
      prescripted,
      LauncherBased(launcherJar),
      Int.MaxValue,
      parallelExecution = false,
      keepTempDirectory,
      includeFilter,
      excludeFilter,
    )
  end run

  /**
   * This is the entry point used by SbtPlugin in sbt 1.2.x, 1.3.x, 1.4.x etc.
   * Removing this method will break scripted and sbt plugin cross building.
   * See https://github.com/sbt/sbt/issues/3245
   * See https://github.com/sbt/sbt/blob/v1.2.8/main/src/main/scala/sbt/ScriptedPlugin.scala#L109-L113
   */
  def runInParallel(
      resourceBaseDirectory: File,
      bufferLog: Boolean,
      tests: Array[String],
      launcherJar: File,
      launchOpts: Array[String],
      prescripted: java.util.List[File],
      instance: Int,
  ): Unit =
    val logger = TestConsoleLogger()
    runInParallel(
      resourceBaseDirectory,
      bufferLog,
      tests,
      logger,
      javaCommand = "java",
      launchOpts,
      prescripted,
      LauncherBased(launcherJar),
      instance,
      keepTempDirectory = false,
    )
  end runInParallel

  /**
   * This is the entry point used by SbtPlugin in sbt 2.0.x etc.
   * Removing this method will break scripted and sbt plugin cross building.
   * See https://github.com/sbt/sbt/issues/3245
   */
  def runInParallel(
      resourceBaseDirectory: File,
      bufferLog: Boolean,
      tests: Array[String],
      launcherJar: File,
      javaCommand: String,
      launchOpts: Array[String],
      prescripted: java.util.List[File],
      instance: Int,
  ): Unit =
    val logger = TestConsoleLogger()
    runInParallel(
      resourceBaseDirectory,
      bufferLog,
      tests,
      logger,
      javaCommand,
      launchOpts,
      prescripted,
      LauncherBased(launcherJar),
      instance,
      keepTempDirectory = false,
    )
  end runInParallel

  def runInParallel(
      resourceBaseDirectory: File,
      bufferLog: Boolean,
      tests: Array[String],
      launcherJar: File,
      javaCommand: String,
      launchOpts: Array[String],
      prescripted: java.util.List[File],
      instance: Int,
      keepTempDirectory: Boolean,
  ): Unit =
    val logger = TestConsoleLogger()
    runInParallel(
      resourceBaseDirectory,
      bufferLog,
      tests,
      logger,
      javaCommand,
      launchOpts,
      prescripted,
      LauncherBased(launcherJar),
      instance,
      keepTempDirectory,
    )
  end runInParallel

  /** Entry point with configurable include/exclude filters. */
  def runInParallel(
      resourceBaseDirectory: File,
      bufferLog: Boolean,
      tests: java.util.List[String],
      launcherJar: File,
      javaCommand: String,
      launchOpts: java.util.List[String],
      prescripted: java.util.List[File],
      instance: Int,
      keepTempDirectory: Boolean,
      includeFilter: java.io.FileFilter,
      excludeFilter: java.io.FileFilter,
  ): Unit =
    val logger = TestConsoleLogger()
    runInParallel(
      resourceBaseDirectory,
      bufferLog,
      tests,
      logger,
      javaCommand,
      launchOpts,
      prescripted,
      LauncherBased(launcherJar),
      instance,
      keepTempDirectory,
      includeFilter,
      excludeFilter,
    )
  end runInParallel

  // This is called by project/Scripted.scala
  // Using java.util.List[File] to encode File => Unit
  def runInParallel(
      baseDir: File,
      bufferLog: Boolean,
      tests: Array[String],
      logger: Logger,
      launchOpts: Array[String],
      prescripted: java.util.List[File],
      scalaVersion: String,
      sbtVersion: String,
      classpath: Array[File],
      instances: Int
  ): Unit =
    runInParallel(
      baseDir,
      bufferLog,
      tests,
      logger,
      javaCommand = "java",
      launchOpts,
      prescripted,
      RunFromSourceBased(scalaVersion, sbtVersion, classpath.toSeq),
      instances,
      keepTempDirectory = false,
    )

  private[sbt] def runInParallel(
      baseDir: File,
      bufferLog: Boolean,
      tests: Array[String],
      logger: Logger,
      javaCommand: String,
      launchOpts: Array[String],
      prescripted: java.util.List[File],
      prop: RemoteSbtCreatorProp,
      instances: Int,
      keepTempDirectory: Boolean,
  ): Unit =
    run(
      baseDir,
      bufferLog,
      tests,
      logger,
      javaCommand,
      launchOpts,
      prescripted,
      prop,
      instances,
      parallelExecution = true,
      keepTempDirectory,
      includeFilter = AllPassFilter,
      excludeFilter = NothingFilter,
    )

  private[sbt] def runInParallel(
      baseDir: File,
      bufferLog: Boolean,
      tests: java.util.List[String],
      logger: Logger,
      javaCommand: String,
      launchOpts: java.util.List[String],
      prescripted: java.util.List[File],
      prop: RemoteSbtCreatorProp,
      instances: Int,
      keepTempDirectory: Boolean,
      includeFilter: java.io.FileFilter,
      excludeFilter: java.io.FileFilter,
  ): Unit =
    run(
      baseDir,
      bufferLog,
      tests.toArray(Array.empty[String]),
      logger,
      javaCommand,
      launchOpts.toArray(Array.empty[String]),
      prescripted,
      prop,
      instances,
      parallelExecution = true,
      keepTempDirectory,
      includeFilter,
      excludeFilter,
    )

  private def run(
      baseDir: File,
      bufferLog: Boolean,
      tests: Array[String],
      logger: Logger,
      javaCommand: String,
      launchOpts: Array[String],
      prescripted: java.util.List[File],
      prop: RemoteSbtCreatorProp,
      instances: Int,
      parallelExecution: Boolean,
      keepTempDirectory: Boolean = false, // scruff: ignore(no_default_param)
      includeFilter: java.io.FileFilter = AllPassFilter, // scruff: ignore(no_default_param)
      excludeFilter: java.io.FileFilter = NothingFilter, // scruff: ignore(no_default_param)
  ): Unit =
    val addTestFile = (f: File) =>
      prescripted.add(f); ()
    val runner = new ScriptedTests(baseDir, bufferLog, javaCommand, launchOpts.toIndexedSeq)
    val sbtVersion =
      prop match
        case LauncherBased(launcherJar) =>
          launcherJar.getName.dropWhile(!_.isDigit).dropRight(".jar".length)
        case RunFromSourceBased(_, sbtVersion, _) => sbtVersion
    val accept = isTestCompatible(baseDir, sbtVersion)
    // The scripted tests mapped to the inputs that the user wrote after `scripted`.
    val scriptedTests =
      get(tests.toIndexedSeq, baseDir, accept, logger).map(st => (st.group, st.name))
    // Choosing Int.MaxValue will make the groupSize 1 in batchScriptedRunner
    val groupCount = if parallelExecution then instances else Int.MaxValue
    val scriptedRunners =
      runner.batchScriptedRunner(
        scriptedTests,
        addTestFile,
        groupCount,
        prop,
        logger,
        keepTempDirectory,
        includeFilter,
        excludeFilter,
      )
    // Fail if user provided test patterns but none matched any existing test directories
    if tests.nonEmpty && scriptedRunners.isEmpty then
      sys.error(s"No tests found matching: ${tests.mkString(", ")}")
    if parallelExecution && instances > 1 then
      import scala.collection.parallel.CollectionConverters.*
      val parallelRunners = scriptedRunners.toArray.par
      parallelRunners.tasksupport = new ForkJoinTaskSupport(new ForkJoinPool(instances))
      runAll(parallelRunners)
    else runAll(scriptedRunners)
  end run
  def runInParallel(
      baseDir: File,
      bufferLog: Boolean,
      tests: Array[String],
      launchOpts: Array[String],
      prescripted: java.util.List[File],
      sbtVersion: String,
      scalaVersion: String,
      classpath: Array[File],
      instances: Int
  ): Unit =
    runInParallel(
      baseDir,
      bufferLog,
      tests,
      TestConsoleLogger(),
      launchOpts,
      prescripted,
      sbtVersion,
      scalaVersion,
      classpath,
      instances
    )

  private def reportErrors(errors: Seq[String]): Unit =
    if errors.nonEmpty then sys.error(errors.mkString("Failed tests:\n\t", "\n\t", "\n")) else ()

  def runAll(toRun: Seq[ScriptedTests.TestRunner]): Unit =
    reportErrors(toRun.flatMap(test => test.apply().flatten))

  def runAll(toRun: scala.collection.parallel.ParSeq[ScriptedTests.TestRunner]): Unit =
    reportErrors(toRun.flatMap(test => test.apply().flatten).toList)

  @deprecated("No longer used", "1.1.0")
  def get(tests: Seq[String], baseDirectory: File, log: Logger): Seq[ScriptedTest] =
    get(tests, baseDirectory, _ => true, log)

  def get(
      tests: Seq[String],
      baseDirectory: File,
      accept: ScriptedTest => Boolean,
      log: Logger,
  ): Seq[ScriptedTest] =
    val unsorted =
      if tests.isEmpty then listTests(baseDirectory, accept, log) else parseTests(tests)
    unsorted.sortBy(t => (t.group, t.name))

  @deprecated("No longer used", "1.1.0")
  def listTests(baseDirectory: File, log: Logger): Seq[ScriptedTest] =
    listTests(baseDirectory, _ => true, log)

  def listTests(
      baseDirectory: File,
      accept: ScriptedTest => Boolean,
      log: Logger,
  ): Seq[ScriptedTest] =
    (new ListTests(baseDirectory, accept, log)).listTests

  def parseTests(in: Seq[String]): Seq[ScriptedTest] =
    for testString <- in yield
      val Array(group, name) = testString.split("/").map(_.trim)
      ScriptedTest(group, name)

  private def isTestCompatible(resourceBaseDirectory: File, sbtVersion: String)(
      test: ScriptedTest
  ): Boolean =
    import sbt.internal.librarymanagement.cross.CrossVersionUtil.binarySbtVersion
    val buildProperties = new Properties()
    val testDir = new File(new File(resourceBaseDirectory, test.group), test.name)
    val buildPropertiesFile = new File(new File(testDir, "project"), "build.properties")

    IO.load(buildProperties, buildPropertiesFile)

    Option(buildProperties.getProperty("sbt.version")).map(_.trim) match
      case Some(version) => binarySbtVersion(version) == binarySbtVersion(sbtVersion)
      case None          => true
end ScriptedRunner

final case class ScriptedTest(group: String, name: String):
  override def toString = s"$group/$name"

private[sbt] final class ListTests(
    baseDirectory: File,
    accept: ScriptedTest => Boolean,
    log: Logger,
):

  def filter = DirectoryFilter -- HiddenFileFilter

  def listTests: Seq[ScriptedTest] =
    IO.listFiles(baseDirectory, filter)
      .flatMap { group =>
        val groupName = group.getName
        listTests(group).map(ScriptedTest(groupName, _))
      }
      .toSeq

  private def listTests(group: File): Set[String] =
    val groupName = group.getName
    val allTests = IO.listFiles(group, filter)
    if allTests.isEmpty then
      log.warn(s"No tests in test group $groupName")
      Set.empty
    else
      val (included, skipped) =
        allTests.toList.partition(test => accept(ScriptedTest(groupName, test.getName)))
      if included.isEmpty then log.warn(s"Test group $groupName skipped.")
      else if skipped.nonEmpty then
        log.warn(s"Tests skipped in group $groupName:")
        skipped.foreach(testName => log.warn(s" ${testName.getName}"))
      Set(included.map(_.getName)*)
end ListTests

class PendingTestSuccessException(label: String) extends Exception:
  override def getMessage: String =
    s"The pending test $label succeeded. Mark this test as passing to remove this failure."

private[sbt] object TestConsoleLogger:
  def apply() = new TestConsoleLogger()

// Remove dependencies to log4j to avoid mixup.
private[sbt] class TestConsoleLogger extends AbstractLogger:
  val out = ConsoleOut.systemOut
  def trace(t: => Throwable): Unit =
    out.println(t.toString)
    // out.flush()
  def success(message: => String): Unit =
    out.println(message)
    // out.flush()
  def log(level: Level.Value, message: => String): Unit =
    out.println(s"[$level] $message")
    // out.flush()
  def control(event: sbt.util.ControlEvent.Value, message: => String): Unit = ()
  def getLevel: sbt.util.Level.Value = Level.Info
  def getTrace: Int = Int.MaxValue
  def logAll(events: Seq[sbt.util.LogEvent]): Unit = ()
  def setLevel(newLevel: sbt.util.Level.Value): Unit = ()
  def setSuccessEnabled(flag: Boolean): Unit = ()
  def setTrace(flag: Int): Unit = ()
  def successEnabled: Boolean = true
