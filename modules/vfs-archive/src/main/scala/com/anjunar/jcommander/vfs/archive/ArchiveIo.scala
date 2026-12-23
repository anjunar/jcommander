package com.anjunar.jcommander.vfs.archive

import java.io.{IOException, InputStream, OutputStream}
import java.nio.ByteBuffer
import java.nio.channels.{ClosedByInterruptException, FileChannel}
import java.nio.file.*
import java.util.concurrent.{ArrayBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.AtomicReference
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.{Cancel, VfsError, VfsException}
import com.anjunar.jcommander.spi.{RandomReadChannel, ReadChannel}

/** I/O helpers shared by provider and backends: error translation (§12.4), channels over streams
  * and file extents, and a pipe for libraries that only extract into an `OutputStream`.
  */
object ArchiveIo:

  val BufferSize: Int = 64 * 1024

  /** Translates technical failures into the domain error ADT. */
  def mapErrors[A](target: String)(body: => A): A =
    try body
    catch
      case e: VfsException                => throw e
      case _: ClosedByInterruptException  => throw VfsException(VfsError.Cancelled)
      case _: NoSuchFileException         => throw VfsException(VfsError.NotFound(target))
      case _: AccessDeniedException       => throw VfsException(VfsError.AccessDenied(target))
      case _: FileAlreadyExistsException  => throw VfsException(VfsError.AlreadyExists(target))
      case e: IOException                 => throw VfsException(VfsError.IoFailure(detail(target, e)), e)
      case e: OutOfMemoryError            => throw VfsException(VfsError.IoFailure(detail(target, e)), e)
      case NonFatal(e)                    => throw VfsException(VfsError.IoFailure(detail(target, e)), e)

  def detail(target: String, e: Throwable): String =
    val msg = Option(e.getMessage).filter(_.nonEmpty).getOrElse(e.getClass.getSimpleName)
    if target.isEmpty then msg else s"$target: $msg"

  /** Up to `max` first bytes of a file. */
  def readHead(file: Path, max: Int = 512): Array[Byte] =
    val ch = FileChannel.open(file, StandardOpenOption.READ)
    try
      val buf = ByteBuffer.allocate(max)
      var eof = false
      while !eof && buf.hasRemaining do
        if ch.read(buf) < 0 then eof = true
      java.util.Arrays.copyOf(buf.array(), buf.position())
    finally ch.close()

  /** Copies a stream completely, checking for cancellation per buffer. */
  def copy(in: InputStream, out: OutputStream)(using Cancel): Long =
    val buf   = new Array[Byte](BufferSize)
    var total = 0L
    var n     = in.read(buf)
    while n >= 0 do
      summon[Cancel].check()
      if n > 0 then
        out.write(buf, 0, n)
        total += n
      n = in.read(buf)
    total

  /** How much of packed data has to be unpacked to be sure that it was decrypted with the right password. */
  val ProbeSize: Long = 256 * 1024

  /** Reads at most about `limit` bytes to see whether the data is intact, and returns how many it were. */
  def probe(in: InputStream, limit: Long)(using Cancel): Long =
    val buf   = new Array[Byte](BufferSize)
    var total = 0L
    var n     = 0
    while n >= 0 && total < limit do
      summon[Cancel].check()
      n = in.read(buf)
      if n > 0 then total += n
    total

  /** `ReadChannel` over an `InputStream`; `onClose` runs once after the stream is closed. */
  final class StreamReadChannel(in: InputStream, target: String, onClose: () => Unit = () => ()) extends ReadChannel:
    private var closed = false

    override def read(dst: ByteBuffer)(using Cancel): Int =
      summon[Cancel].check()
      if closed then throw VfsException(VfsError.IoFailure(s"$target: channel closed"))
      if !dst.hasRemaining then 0
      else
        mapErrors(target) {
          if dst.hasArray then
            val n = in.read(dst.array(), dst.arrayOffset() + dst.position(), dst.remaining())
            if n > 0 then dst.position(dst.position() + n)
            if n == 0 then readOne(dst) else n
          else
            val tmp = new Array[Byte](math.min(dst.remaining(), BufferSize))
            val n   = in.read(tmp)
            if n > 0 then dst.put(tmp, 0, n)
            if n == 0 then readOne(dst) else n
        }

    // Some decompressors may return 0 for a non-empty request; fall back to a blocking single byte.
    private def readOne(dst: ByteBuffer): Int =
      val b = in.read()
      if b < 0 then -1
      else
        dst.put(b.toByte)
        1

    override def close(): Unit =
      if !closed then
        closed = true
        try in.close()
        catch case NonFatal(_) => ()
        finally onClose()

  /** A file region made of `(offset, length)` extents, read with positioned (thread-safe) reads. */
  final case class Extents(parts: Vector[(Long, Long)]):
    val size: Long = parts.iterator.map(_._2).sum

    /** Reads up to `dst.remaining()` bytes at `position` of the logical region. */
    def read(ch: FileChannel, position: Long, dst: ByteBuffer): Int =
      if position >= size then -1
      else if !dst.hasRemaining then 0
      else
        var logical = 0L
        var idx     = 0
        while idx < parts.length && logical + parts(idx)._2 <= position do
          logical += parts(idx)._2
          idx += 1
        val (start, length) = parts(idx)
        val within          = position - logical
        val want            = math.min(dst.remaining().toLong, length - within).toInt
        val slice           = dst.slice().limit(want)
        val n               = ch.read(slice, start + within)
        if n < 0 then throw new IOException("Unexpected end of archive")
        dst.position(dst.position() + n)
        n

  object Extents:
    def single(offset: Long, length: Long): Extents = Extents(Vector(offset -> length))

  /** Sequential stream over extents of a shared `FileChannel`. */
  final class ExtentInputStream(ch: FileChannel, extents: Extents) extends InputStream:
    private var position = 0L

    override def read(): Int =
      val one = new Array[Byte](1)
      if read(one, 0, 1) < 0 then -1 else one(0) & 0xff

    override def read(b: Array[Byte], off: Int, len: Int): Int =
      if len == 0 then 0
      else
        val n = extents.read(ch, position, ByteBuffer.wrap(b, off, len))
        if n > 0 then position += n
        n

  /** Positioned reads over extents of a shared `FileChannel`. */
  final class ExtentRandomChannel(ch: FileChannel, extents: Extents, target: String) extends RandomReadChannel:
    override def size: Long = extents.size

    override def read(position: Long, dst: ByteBuffer)(using Cancel): Int =
      summon[Cancel].check()
      mapErrors(target)(extents.read(ch, position, dst))

    override def close(): Unit = ()

  /** Positioned reads on a whole local file (spooled entries). */
  final class FileRandomChannel(file: Path, target: String) extends RandomReadChannel:
    private val ch = mapErrors(target)(FileChannel.open(file, StandardOpenOption.READ))

    override def size: Long = mapErrors(target)(ch.size())

    override def read(position: Long, dst: ByteBuffer)(using Cancel): Int =
      summon[Cancel].check()
      mapErrors(target)(ch.read(dst, position))

    override def close(): Unit =
      try ch.close()
      catch case NonFatal(_) => ()

  /** Runs `produce` on a virtual thread and exposes what it writes as an `InputStream`. Closing the
    * stream early makes further writes fail, which aborts the producer. A producer failure is
    * rethrown to the reader at the end of the data.
    */
  def pipe(name: String)(produce: OutputStream => Unit): InputStream =
    val queue        = new ArrayBlockingQueue[Array[Byte]](16)
    val failure      = new AtomicReference[Throwable | Null](null)
    val readerClosed = new java.util.concurrent.atomic.AtomicBoolean(false)
    val Eof          = new Array[Byte](0)

    def offer(chunk: Array[Byte]): Unit =
      while !queue.offer(chunk, 100, TimeUnit.MILLISECONDS) do
        if readerClosed.get() then throw new IOException("Reader closed")

    val sink = new OutputStream:
      override def write(b: Int): Unit = write(Array(b.toByte), 0, 1)
      override def write(b: Array[Byte], off: Int, len: Int): Unit =
        if readerClosed.get() then throw new IOException("Reader closed")
        if len > 0 then offer(java.util.Arrays.copyOfRange(b, off, off + len))

    Thread.ofVirtual().name(s"jcommander-archive-$name").start { () =>
      try produce(sink)
      catch case e: Throwable => failure.set(e)
      finally
        try offer(Eof)
        catch case _: Throwable => ()
    }

    new InputStream:
      private var current: Array[Byte] = new Array[Byte](0)
      private var pos                  = 0
      private var done                 = false

      private def fill(): Boolean =
        while !done && pos >= current.length do
          val next = queue.take()
          if next eq Eof then
            done = true
            failure.get() match
              case null                  => ()
              case e: VfsException       => throw e
              case e: IOException        => throw e
              case e                     => throw new IOException(e.getMessage, e)
          else
            current = next
            pos = 0
        !done || pos < current.length

      override def read(): Int =
        if !fill() then -1
        else
          val b = current(pos) & 0xff
          pos += 1
          b

      override def read(b: Array[Byte], off: Int, len: Int): Int =
        if len == 0 then 0
        else if !fill() then -1
        else
          val n = math.min(len, current.length - pos)
          System.arraycopy(current, pos, b, off, n)
          pos += n
          n

      override def close(): Unit =
        readerClosed.set(true)
        queue.clear()

  /** An `OutputStream` that discards everything (skipping solid-archive predecessors). */
  object Discard extends OutputStream:
    override def write(b: Int): Unit = ()
    override def write(b: Array[Byte], off: Int, len: Int): Unit = ()

  /** Deletes a file tree, ignoring failures. */
  def deleteTree(root: Path): Unit =
    try
      if Files.exists(root) then
        val stream = Files.walk(root)
        try stream.sorted(java.util.Comparator.reverseOrder()).forEach(p => try Files.deleteIfExists(p) catch case NonFatal(_) => ())
        finally stream.close()
    catch case NonFatal(_) => ()
