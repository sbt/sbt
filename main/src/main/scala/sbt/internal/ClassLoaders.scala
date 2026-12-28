/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt
package internal

import java.io.File
import java.net.{ URL, URLClassLoader }
import java.nio.file.Path
import java.util.zip.ZipFile
import sbt.ClassLoaderLayeringStrategy.*
import sbt.Keys.*
import sbt.internal.classpath.ClassLoaderCache
import sbt.internal.inc.ScalaInstance
import sbt.internal.inc.classpath.ClasspathUtil
import sbt.internal.util.Attributed
import sbt.internal.util.Attributed.data
import sbt.io.IO
import sbt.librarymanagement.ScalaArtifacts
import sbt.nio.FileStamp
import sbt.nio.FileStamp.LastModified
import sbt.nio.Keys.*
import sbt.util.Logger
import xsbti.ArtifactInfo
import xsbti.HashedVirtualFileRef

import scala.collection.concurrent.TrieMap
import scala.util.{ Try, Using }

private[sbt] object ClassLoaders:

  extension (files: Seq[File]) def urls: Array[URL] = files.toArray.map(_.toURI.toURL)
  private val interfaceLoader = classOf[sbt.testing.Framework].getClassLoader
  private val definesFramework = TrieMap.empty[(File, Long, Seq[String]), Boolean]
  private val frameworkLoaders = TrieMap.empty[Seq[(File, Long)], ClassLoader]

  private def definesAny(jar: File, classFiles: Seq[String]): Boolean =
    definesFramework.getOrElseUpdate(
      (jar, IO.getModifiedTimeOrZero(jar), classFiles),
      Try(Using.resource(ZipFile(jar))(z => classFiles.exists(z.getEntry(_) != null)))
        .getOrElse(false)
    )

  /*
   * Get the class loader for a test task. The configuration could be Test.
   */
  private[sbt] def testTask: Def.Initialize[Task[ClassLoader]] = Def.taskIf {
    if fork.value then forkedTestTask.value else inProcessTestTask.value
  }

  /*
   * With fork, the sbt JVM only instantiates the test frameworks and their runners. Projects whose
   * frameworks come from the same managed jars load them from one parent loader, built from the
   * managed classpath of the first such project and kept for as long as sbt runs.
   */
  private def forkedTestTask: Def.Initialize[Task[ClassLoader]] = Def.task {
    val classFiles =
      testFrameworks.value.flatMap(_.implClassNames).map(_.replace('.', '/') + ".class")
    val converter = fileConverter.value
    val jars = data(managedClasspath.value).map(converter.toPath(_).toFile)
    val cp = data(fullClasspath.value).map(converter.toPath(_).toFile)
    val scalaLibrary = scalaInstance.value.libraryJars.toSeq
    val frameworkJars = jars.filter(definesAny(_, classFiles)).sortBy(_.getPath)
    val parent =
      if frameworkJars.isEmpty then interfaceLoader
      else
        frameworkLoaders.getOrElseUpdate(
          frameworkJars.map(f => f -> IO.getModifiedTimeOrZero(f)),
          URLClassLoader((scalaLibrary ++ jars).distinct.urls, interfaceLoader)
        )
    URLClassLoader((scalaLibrary ++ cp).distinct.urls, parent)
  }

  private def inProcessTestTask: Def.Initialize[Task[ClassLoader]] = Def.task {
    val si = scalaInstance.value
    val useScalaLibraryLayer = autoScalaLibrary.value
    val converter = fileConverter.value
    val cp = fullClasspath.value
      .map(_.data)
      .map(converter.toPath)
      .map(_.toFile)
    val dependencyStamps = modifiedTimes((dependencyClasspathFiles / outputFileStamps).value).toMap
    def getLm(f: File): Long = dependencyStamps.getOrElse(f, IO.getModifiedTimeOrZero(f))
    val rawCP = cp.map(f => f -> getLm(f))
    val fullCP =
      if !useScalaLibraryLayer then rawCP
      else if si.isManagedVersion then rawCP
      else si.libraryJars.map(j => j -> IO.getModifiedTimeOrZero(j)).toSeq ++ rawCP
    val exclude: Set[File] = dependencyJars(exportedProducts).value
      .map(converter.toPath)
      .map(_.toFile)
      .toSet ++ (if useScalaLibraryLayer then si.libraryJars.toSeq else Seq.empty)
    val strategy =
      if useScalaLibraryLayer then classLoaderLayeringStrategy.value
      else ClassLoaderLayeringStrategy.Flat
    val logger = state.value.globalLogging.full
    val close = closeClassLoaders.value
    val allowZombies = allowZombieClassLoaders.value
    buildLayers(
      strategy = strategy,
      si = si,
      fullCP = fullCP,
      allDependenciesSet = dependencyJars(dependencyClasspath).value
        .map(converter.toPath)
        .map(_.toFile)
        .filterNot(exclude)
        .toSet,
      cache = extendedClassLoaderCache.value,
      resources = ClasspathUtil.createClasspathResources(fullCP.map(_._1.toPath), si),
      tmp = IO.createUniqueDirectory(taskTemporaryDirectory.value),
      scope = resolvedScoped.value.scope,
      logger = logger,
      close = close,
      allowZombies = allowZombies,
    )
  }

  private[sbt] def runner: Def.Initialize[Task[ScalaRun]] =
    Def.taskIf {
      if fork.value then
        val s = streams.value
        val options = javaOptions.value
        s.log.debug(s"javaOptions: $options")
        val opts = forkOptions.value
        new ForkRun(opts)
      else
        val converter = fileConverter.value
        val resolvedScope = resolvedScoped.value.scope
        val instance = scalaInstance.value
        val s = streams.value
        val opts = forkOptions.value
        val options = javaOptions.value
        val exclude = dependencyJars(exportedProducts).value
          .map(converter.toPath)
          .map(_.toFile)
          .toSet ++ instance.libraryJars
        val allDeps = dependencyJars(dependencyClasspath).value
          .map(converter.toPath)
          .map(_.toFile)
          .filterNot(exclude)
        val logger = state.value.globalLogging.full
        val allowZombies = allowZombieClassLoaders.value
        val close = closeClassLoaders.value
        val newLoader =
          (cp: Seq[Path]) =>
            val mappings = cp.map(_.toFile()).map(f => f.getName -> f).toMap
            val transformedDependencies = allDeps.map(f => mappings.getOrElse(f.getName, f))
            buildLayers(
              strategy = classLoaderLayeringStrategy.value: @sbtUnchecked,
              si = instance,
              fullCP = cp.map(_.toFile()).map(f => f -> IO.getModifiedTimeOrZero(f)),
              allDependenciesSet = transformedDependencies.toSet,
              cache = extendedClassLoaderCache.value: @sbtUnchecked,
              resources = ClasspathUtil.createClasspathResources(cp, instance),
              tmp = taskTemporaryDirectory.value: @sbtUnchecked,
              scope = resolvedScope,
              logger = logger,
              close = close,
              allowZombies = allowZombies,
            )
        new Run(newLoader, trapExit.value)
    }

  private def extendedClassLoaderCache: Def.Initialize[Task[ClassLoaderCache]] = Def.task {
    val errorMessage = "Tried to extract classloader cache for uninitialized state."
    state.value
      .get(BasicKeys.extendedClassLoaderCache)
      .getOrElse(throw new IllegalStateException(errorMessage))
  }
  /*
   * Create a layered classloader. There are up to four layers:
   * 1) the scala instance class loader (may actually be two layers if scala-reflect is used)
   * 2) the resource layer
   * 3) the dependency jars
   * 4) the rest of the classpath
   * The first three layers may be optionally cached to reduce memory usage and improve
   * start up latency. Because there may be mutually incompatible libraries in the runtime
   * and test dependencies, it's important to be able to configure which layers are used.
   */
  private def buildLayers(
      strategy: ClassLoaderLayeringStrategy,
      si: ScalaInstance,
      fullCP: Seq[(File, Long)],
      allDependenciesSet: Set[File],
      cache: ClassLoaderCache,
      resources: Map[String, String],
      tmp: File,
      scope: Scope,
      logger: Logger,
      close: Boolean,
      allowZombies: Boolean
  ): ClassLoader =
    val cpFiles = fullCP.map(_._1)
    strategy match
      case Flat | Raw =>
        new FlatLoader(cpFiles.urls, interfaceLoader, tmp, close, allowZombies, logger)
      case _ =>
        val layerDependencies = strategy match
          case _: AllLibraryJars => true
          case _                 => false
        val cpFiles = fullCP.map(_._1)
        val scalaLibraryLayer =
          val jars =
            if ScalaArtifacts.isScala3(si.version) || Classpaths.isScala213(si.version) then
              cpFiles
                .filter(f =>
                  val name = f.getName
                  name == s"${ArtifactInfo.ScalaLibraryID}.jar" ||
                  name.startsWith(s"${ArtifactInfo.ScalaLibraryID}-") ||
                  si.libraryJars.exists(_.getName == name)
                )
                .toArray
            else si.libraryJars
          cache.apply(
            jars.map(j => j -> IO.getModifiedTimeOrZero(j)).toList,
            interfaceLoader,
            () => new ScalaLibraryClassLoader(jars.map(_.toURI.toURL), interfaceLoader)
          )

        val allDependencies = cpFiles.filter(allDependenciesSet)
        def isReflectJar(f: File): Boolean =
          f.getName == "scala-reflect.jar" || f.getName.startsWith("scala-reflect-")
        val scalaReflectJar = allDependencies.collectFirst {
          case f if isReflectJar(f) => si.allJars.find(isReflectJar)
        }.flatten
        val scalaReflectLayer = scalaReflectJar
          .map { file =>
            cache.apply(
              file -> IO.getModifiedTimeOrZero(file) :: Nil,
              scalaLibraryLayer,
              () => new ScalaReflectClassLoader(file.toURI.toURL, scalaLibraryLayer)
            )
          }
          .getOrElse(scalaLibraryLayer)

        // layer 2 (optional if in the test config and the runtime layer is not shared)
        val dependencyLayer: ClassLoader =
          if layerDependencies && allDependencies.nonEmpty then
            cache(
              allDependencies.toList.map(f => f -> IO.getModifiedTimeOrZero(f)),
              scalaReflectLayer,
              () =>
                new ReverseLookupClassLoaderHolder(
                  classpath = allDependencies,
                  parent = scalaReflectLayer,
                  closeThis = close,
                  allowZombies = allowZombies,
                  logger = logger,
                )
            )
          else scalaReflectLayer

        val scalaJarNames = (si.libraryJars ++ scalaReflectJar).map(_.getName).toSet
        // layer 3
        val filteredSet =
          if layerDependencies then allDependencies.toSet ++ si.libraryJars ++ scalaReflectJar
          else Set(si.libraryJars ++ scalaReflectJar*)
        val dynamicClasspath = cpFiles.filterNot(f => filteredSet(f) || scalaJarNames(f.getName))
        dependencyLayer match
          case dl: ReverseLookupClassLoaderHolder =>
            dl.checkout(cpFiles, tmp)
          case cl =>
            cl.getParent match
              case dl: ReverseLookupClassLoaderHolder => dl.checkout(cpFiles, tmp)
              case _                                  =>
                new LayeredClassLoader(dynamicClasspath.urls, cl, tmp, close, allowZombies, logger)
    end match
  end buildLayers

  private def dependencyJars(
      key: sbt.TaskKey[Seq[Attributed[HashedVirtualFileRef]]]
  ): Def.Initialize[Task[Seq[HashedVirtualFileRef]]] =
    Def.task(data(key.value).filter(_.id.endsWith(".jar")))

  private def modifiedTimes(stamps: Seq[(Path, FileStamp)]): Seq[(File, Long)] = stamps.map {
    case (p, LastModified(lm)) => p.toFile -> lm
    case (p, _)                =>
      val f = p.toFile
      f -> IO.getModifiedTimeOrZero(f)
  }
end ClassLoaders
