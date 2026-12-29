/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal.util

import java.io.{ FilterInputStream, FilterOutputStream, InputStream, OutputStream, PrintWriter }
import java.nio.ByteBuffer
import java.nio.charset.{ CharacterCodingException, Charset, CharsetDecoder }
import java.util.{ Arrays, EnumSet }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicReference }
import org.jline.utils.InfoCmp.Capability
import org.jline.utils.{ ClosedException, NonBlockingReader }
import org.jline.terminal.{ Attributes, Size, Terminal as JTerminal }
import org.jline.terminal.Attributes.{ InputFlag, LocalFlag }
import org.jline.terminal.Terminal.SignalHandler
import org.jline.terminal.impl.{ AbstractTerminal, DumbTerminal }
import org.jline.terminal.spi.{ SystemStream, TerminalProvider }
import sbt.internal.util.Terminal.hasConsole
import scala.jdk.CollectionConverters.*
import java.util.concurrent.LinkedBlockingQueue

private[sbt] object JLine3:
  private[util] val initialAttributes = new AtomicReference[Attributes]
  private[util] def system: org.jline.terminal.Terminal =
    val term =
      org.jline.terminal.TerminalBuilder
        .builder()
        .system(hasConsole)
        .paused(true)
        .build()
    initialAttributes.get match
      case null => initialAttributes.set(term.getAttributes)
      case _    =>
    term
  private[sbt] def apply(term: Terminal): JTerminal =
    if System.getProperty("jline.terminal", "") == "none" then
      new DumbTerminal(unclosable(term.inputStream), unclosable(term.outputStream))
    else wrapTerminal(term)

  /** Since JLine 3.30, closing a DumbTerminal closes its streams, which belong to sbt. */
  private def unclosable(in: InputStream): InputStream = new FilterInputStream(in):
    override def close(): Unit = ()
  private def unclosable(out: OutputStream): OutputStream = new FilterOutputStream(out):
    override def write(b: Array[Byte], off: Int, len: Int): Unit = this.out.write(b, off, len)
    override def close(): Unit = flush()

  private[util] def decodeInput(decoder: CharsetDecoder, inputStream: InputStream): Int =
    new InputDecoder(decoder, inputStream).read()

  /** The stream is by-name because a proxy terminal can switch its input between reads. */
  private class InputDecoder(decoder: CharsetDecoder, inputStream: => InputStream):
    private val bytes = new Array[Byte](4)
    private var size = 0

    def read(): Int =
      var result = -2
      while size < bytes.length && result == -2 do
        inputStream.read() match
          case -1   => result = -1
          case byte =>
            bytes(size) = byte.toByte
            size += 1
            try
              val chars = decoder.decode(ByteBuffer.wrap(bytes, 0, size))
              val points = chars.codePoints().iterator
              if points.hasNext then result = points.next()
            catch case _: CharacterCodingException => ()
      size = 0
      result
  end InputDecoder

  /**
   * Builds the sbt adapter directly; package visibility lets unit tests bypass the
   * environment-dependent provider choice in apply.
   */
  private[util] def wrapTerminal(term: Terminal): JTerminal =
    new AbstractTerminal(
      term.name,
      "nocapabilities",
      Charset.forName("UTF-8"),
      SignalHandler.SIG_DFL
    ):
      val wrapperClosed = new AtomicBoolean(false)
      private val readLock = new Object
      private val stateLock = new Object
      private var reading: Thread = null
      private var readerClosed = false

      // Serialize reads without holding the short ownership lock while waiting for input.
      private def withRead[A](f: => A): A = readLock.synchronized {
        stateLock.synchronized {
          if readerClosed then throw new ClosedException
          reading = Thread.currentThread()
        }
        try f
        finally
          stateLock.synchronized {
            reading = null
            // closeReader interrupted this read; do not leak that into the caller's next work.
            if readerClosed then Util.ignoreResult(Thread.interrupted())
          }
      }

      private def closeReader(): Unit = stateLock.synchronized {
        readerClosed = true
        Option(reading).foreach(_.interrupt())
      }

      setOnClose { () =>
        doClose()
        reader.close()
        wrapperClosed.set(true)
      }

      // returns 'null' if the terminal was created with no provider
      override def getProvider(): TerminalProvider = null
      // returns 'null' if the terminal is not bound to a system stream.
      override def getSystemStream(): SystemStream = null
      override val input: InputStream = new InputStream:
        override def read: Int = withRead {
          val res = term.inputStream match
            case w: Terminal.WriteableInputStream =>
              val result = new LinkedBlockingQueue[Integer]
              try
                w.read(result)
                result.poll match
                  case null => throw new ClosedException
                  case i    => i.toInt
              catch
                case _: InterruptedException =>
                  throw new ClosedException
            case _ => throw new ClosedException
          res match
            case 3 /* ctrl+c */ => throw new ClosedException
            case r              => r
        }
      override val output: OutputStream = new OutputStream:
        override def write(b: Int): Unit = write(Array[Byte](b.toByte))
        override def write(b: Array[Byte]): Unit = if !wrapperClosed.get then
          term.withPrintStream { ps =>
            ps.write(b)
            term.prompt match
              case a: Prompt.AskUser => a.write(b)
              case _                 =>
          }
        override def write(b: Array[Byte], offset: Int, len: Int) =
          write(Arrays.copyOfRange(b, offset, offset + len))
        override def flush(): Unit = term.withPrintStream(_.flush())

      override val reader = new NonBlockingReader:
        private val buffer = new LinkedBlockingQueue[Integer]
        private val decoder = new InputDecoder(encoding.newDecoder, term.inputStream)

        override def close(): Unit = closeReader()

        override def read(timeout: Long, peek: Boolean): Int = withRead {
          // Keep the decoded value across interruption; unbounded add's true result is unused.
          if buffer.isEmpty && !peek then Util.ignoreResult(buffer.add(decoder.read()))
          (if peek then buffer.peek else buffer.take) match
            case null => -2
            case i    => i.toInt
        }

        override def peek(timeout: Long): Int = buffer.peek() match
          case null => -1
          case i    => i.toInt

        override def readBuffered(buf: Array[Char], off: Int, len: Int, timeout: Long): Int =
          read(timeout, false) match
            case -1 => -1
            case i  =>
              buf(0) = i.toChar
              1

      override val writer: PrintWriter = new PrintWriter(output, true)
      /*
       * For now assume that the terminal capabilities for client and server
       * are the same.
       */
      override def getStringCapability(cap: Capability): String =
        term.getStringCapability(cap.toString) match
          case null if cap == Capability.key_dc && Util.isWindows  => "\\E[3~"
          case null if cap == Capability.key_end && Util.isWindows => "\\E[4~"
          case null if cap == Capability.key_ic && Util.isWindows  => "\\E[2~"
          case c                                                   => c
      override def getNumericCapability(cap: Capability): Integer =
        if cap == Capability.max_colors && !term.isColorEnabled then 1
        else term.getNumericCapability(cap.toString)
      override def getBooleanCapability(cap: Capability): Boolean =
        term.getBooleanCapability(cap.toString)
      def getAttributes(): Attributes = attributesFromMap(term.getAttributes)
      def getSize(): Size = new Size(term.getWidth, term.getHeight)
      def setAttributes(
          a: Attributes
      ): Unit = {} // don't allow the jline line reader to change attributes
      def setSize(size: Size): Unit = term.setSize(size.getColumns, size.getRows)

      override def enterRawMode(): Attributes =
        // don't actually modify the term, that is handled by LineReader
        attributesFromMap(term.getAttributes)
  // We need to set the ENABLE_PROCESS_INPUT flag for ctrl+c to be treated as a signal in windows
  // https://docs.microsoft.com/en-us/windows/console/setconsolemode
  private val ENABLE_PROCESS_INPUT = 1
  private[util] def setEnableProcessInput(): Unit = if Util.isWindows then
    WindowsSupport.setConsoleMode(WindowsSupport.getConsoleMode | ENABLE_PROCESS_INPUT)
  private[util] def enterRawMode(term: JTerminal): Unit =
    val prevAttr = initialAttributes.get
    val newAttr = new Attributes(prevAttr)
    // These flags are copied from the jline3 enterRawMode but the jline implementation
    // also puts the input stream in non blocking mode, which we do not want.
    newAttr.setLocalFlags(EnumSet.of(LocalFlag.ICANON, LocalFlag.IEXTEN, LocalFlag.ECHO), false)
    newAttr.setInputFlags(EnumSet.of(InputFlag.IXON, InputFlag.ICRNL, InputFlag.INLCR), false)
    term.setAttributes(newAttr)
    setEnableProcessInput()
  private[util] def exitRawMode(term: JTerminal): Unit =
    val initAttr = initialAttributes.get
    val newAttr = new Attributes(initAttr)
    newAttr.setLocalFlags(EnumSet.of(LocalFlag.ICANON, LocalFlag.ECHO), true)
    term.setAttributes(newAttr)
    setEnableProcessInput()
  private[util] def toMap(jattributes: Attributes): Map[String, String] =
    val result = new java.util.LinkedHashMap[String, String]
    result.put(
      "iflag",
      jattributes.getInputFlags.iterator.asScala.map(_.name.toLowerCase).mkString(" ")
    )
    result.put(
      "oflag",
      jattributes.getOutputFlags.iterator.asScala.map(_.name.toLowerCase).mkString(" ")
    )
    result.put(
      "cflag",
      jattributes.getControlFlags.iterator.asScala.map(_.name.toLowerCase).mkString(" ")
    )
    result.put(
      "lflag",
      jattributes.getLocalFlags.iterator.asScala.map(_.name.toLowerCase).mkString(" ")
    )
    result.put(
      "cchars",
      jattributes.getControlChars.entrySet.iterator.asScala
        .map { e =>
          s"${e.getKey.name.toLowerCase},${e.getValue}"
        }
        .mkString(" ")
    )
    result.asScala.toMap
  end toMap
  private val iflagMap: Map[String, InputFlag] =
    InputFlag.values.map(f => f.name.toLowerCase -> f).toMap
  private val oflagMap: Map[String, Attributes.OutputFlag] =
    Attributes.OutputFlag.values.map(f => f.name.toLowerCase -> f).toMap
  private val cflagMap: Map[String, Attributes.ControlFlag] =
    Attributes.ControlFlag.values.map(f => f.name.toLowerCase -> f).toMap
  private val lflagMap: Map[String, LocalFlag] =
    LocalFlag.values.map(f => f.name.toLowerCase -> f).toMap
  private val charMap: Map[String, Attributes.ControlChar] =
    Attributes.ControlChar.values().map(f => f.name.toLowerCase -> f).toMap
  private[sbt] def setMode(term: Terminal, canonical: Boolean, echo: Boolean): Unit =
    val prev = attributesFromMap(term.getAttributes)
    val newAttrs = new Attributes(prev)
    newAttrs.setLocalFlag(LocalFlag.ICANON, canonical)
    newAttrs.setLocalFlag(LocalFlag.ECHO, echo)
    term.setAttributes(toMap(newAttrs))
  private[util] def attributesFromMap(map: Map[String, String]): Attributes =
    val attributes = new Attributes
    map.get("iflag").foreach { flags =>
      flags.split(" ").foreach(f => iflagMap.get(f).foreach(attributes.setInputFlag(_, true)))
    }
    map.get("oflag").foreach { flags =>
      flags.split(" ").foreach(f => oflagMap.get(f).foreach(attributes.setOutputFlag(_, true)))
    }
    map.get("cflag").foreach { flags =>
      flags.split(" ").foreach(f => cflagMap.get(f).foreach(attributes.setControlFlag(_, true)))
    }
    map.get("lflag").foreach { flags =>
      flags.split(" ").foreach(f => lflagMap.get(f).foreach(attributes.setLocalFlag(_, true)))
    }
    map.get("cchars").foreach { chars =>
      chars.split(" ").foreach { keyValue =>
        keyValue.split(",") match
          case Array(k, v) =>
            v.toIntOption.foreach(i => charMap.get(k).foreach(c => attributes.setControlChar(c, i)))
          case _ =>
      }
    }
    attributes
  end attributesFromMap
  private[sbt] def isEchoEnabled(map: Map[String, String]): Boolean =
    attributesFromMap(map).getLocalFlag(LocalFlag.ECHO)
end JLine3
