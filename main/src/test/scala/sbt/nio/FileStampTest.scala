/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.nio

import java.io.IOException
import java.nio.file.{ Files, FileSystems }
import java.nio.file.attribute.PosixFilePermissions
import hedgehog.*
import hedgehog.runner.*
import _root_.sbt.io.IO
import _root_.sbt.nio.file.FileAttributes

object FileStampTest extends Properties:
  override def tests: List[Test] = List(
    example("missing file returns None", testMissingFile),
    example("directory returns None", testDirectory),
    example("unreadable file throws IOException", testUnreadableFile),
  )

  private def posix = FileSystems.getDefault.supportedFileAttributeViews.contains("posix")

  def testMissingFile: Result =
    IO.withTemporaryDirectory { tmp =>
      FileStamp.hash(tmp.toPath.resolve("missing.scala")) ==== None
    }

  def testDirectory: Result =
    IO.withTemporaryDirectory { tmp =>
      FileStamp.hash(tmp.toPath) ==== None
    }

  def testUnreadableFile: Result =
    if !posix then Result.success
    else
      IO.withTemporaryDirectory { tmp =>
        val file = Files.writeString(tmp.toPath.resolve("Unreadable.scala"), "object A\n")
        val readable = PosixFilePermissions.fromString("rw-r--r--")
        val unreadable = PosixFilePermissions.fromString("---------")
        Files.setPosixFilePermissions(file, unreadable)
        try
          if Files.isReadable(file) then Result.success
          else
            val hashFailed =
              try
                FileStamp.hash(file)
                false
              catch case _: IOException => true
            val cacheFailed =
              try
                new FileStamp.Cache().getOrElseUpdate(file, FileStamper.Hash)
                false
              catch case _: IOException => true
            val attrs = FileAttributes(file).toTry.get
            val errorStamp = FileStamp(file, attrs) match
              case Some(_: FileStamp.Error) => true
              case _                        => false
            Result.all(
              List(
                Result.assert(hashFailed).log("FileStamp.hash should throw IOException"),
                Result.assert(cacheFailed).log("FileStamp.Cache should throw IOException"),
                Result.assert(errorStamp).log("FileStamp(path, attrs) should return Error"),
              )
            )
        finally Files.setPosixFilePermissions(file, readable)
        end try
      }
end FileStampTest
