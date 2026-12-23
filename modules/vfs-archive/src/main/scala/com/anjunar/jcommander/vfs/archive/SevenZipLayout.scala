package com.anjunar.jcommander.vfs.archive

import java.io.{ByteArrayInputStream, IOException}
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.channels.FileChannel
import java.nio.file.{Path, StandardOpenOption}
import scala.collection.mutable
import scala.util.Using
import scala.util.control.NonFatal

import org.tukaani.xz.LZMAInputStream

/** Which entries of a 7z archive lie in which block, and which blocks are encrypted. Commons Compress
  * tells that only after it has started to unpack an entry.
  *
  * @param blockOf for each entry its block, or -1 if it has no content
  */
private[archive] final case class SevenZipLayout(blocks: Vector[SevenZipLayout.Block], blockOf: Vector[Int]):
  def isEncrypted(entry: Int): Boolean = blockOf.lift(entry).flatMap(blocks.lift).exists(_.encrypted)

  /** The entry a block starts with. */
  def firstOf(block: Int): Int = blockOf.indexOf(block)

private[archive] object SevenZipLayout:
  /** @param packed whether it is compressed, not only encrypted or filtered */
  final case class Block(encrypted: Boolean, packed: Boolean)

  private final case class Coder(id: Seq[Int], properties: Array[Byte])
  private final case class Folder(coders: Vector[Coder], outputs: Int)
  private final class Streams:
    var packPosition = 0L
    var packSizes    = Vector.empty[Long]
    var folders      = Vector.empty[Folder]
    var unpackSizes  = Vector.empty[Vector[Long]]
    var files        = Vector.empty[Int]

  private val SignatureLength = 32
  private val MaxHeader       = 512L * 1024 * 1024
  private val Copy            = Seq(0x00)
  private val Lzma            = Seq(0x03, 0x01, 0x01)
  private val Aes             = Seq(0x06, 0xf1, 0x07, 0x01)

  private def isFilter(id: Seq[Int]): Boolean = id.head == 0x04 || id.head == 0x0a || id == Seq(0x03) || id.startsWith(Seq(0x03, 0x03))

  /** Reads the header of `file`, or nothing if it is encrypted itself, damaged or packed in an unusual way. */
  def read(file: Path): Option[SevenZipLayout] =
    try
      Using.resource(FileChannel.open(file, StandardOpenOption.READ)) { channel =>
        val start = bytes(channel, 0, SignatureLength)
        val header = bytes(channel, SignatureLength + start.getLong(12), start.getLong(20))
        unpacked(channel, header).map(parse)
      }
    catch case NonFatal(_) => None

  private def bytes(channel: FileChannel, position: Long, length: Long): ByteBuffer =
    if position < 0 || length < 0 || length > MaxHeader || position + length > channel.size then throw new IOException("bad 7z header")
    val buffer = ByteBuffer.allocate(length.toInt).order(ByteOrder.LITTLE_ENDIAN)
    while buffer.hasRemaining && channel.read(buffer, position + buffer.position()) >= 0 do ()
    buffer.flip()

  /** The header itself is mostly packed with LZMA. */
  @annotation.tailrec
  private def unpacked(channel: FileChannel, header: ByteBuffer): Option[ByteBuffer] =
    header.get(0) match
      case 0x01 => Some(header)
      case 0x17 =>
        header.get()
        val streams = readStreams(header)
        streams.folders.headOption.map(_.coders) match
          case Some(Vector(coder)) if coder.id == Lzma =>
            val size = streams.unpackSizes.head.head
            if size < 0 || size > MaxHeader then throw new IOException("bad 7z header")
            val packed     = bytes(channel, SignatureLength + streams.packPosition, streams.packSizes.head)
            val dictionary = ByteBuffer.wrap(coder.properties).order(ByteOrder.LITTLE_ENDIAN).getInt(1)
            val in         = new LZMAInputStream(new ByteArrayInputStream(packed.array), size, coder.properties(0), dictionary)
            unpacked(channel, ByteBuffer.wrap(in.readNBytes(size.toInt)).order(ByteOrder.LITTLE_ENDIAN))
          case _ => None
      case _ => None

  private def parse(in: ByteBuffer): SevenZipLayout =
    in.get()
    var id      = in.get().toInt
    var streams = new Streams
    if id == 0x02 then
      while in.get() != 0 do skip(in, number(in))
      id = in.get()
    if id == 0x03 then
      readStreams(in)
      id = in.get()
    if id == 0x04 then
      streams = readStreams(in)
      id = in.get()
    val withContent = if id == 0x05 then readFiles(in) else Vector.empty
    val blocks = streams.folders.map { folder =>
      val ids = folder.coders.map(_.id)
      Block(encrypted = ids.contains(Aes), packed = ids.exists(i => i != Aes && i != Copy && !isFilter(i)))
    }
    // The entries with content take up the blocks in order.
    val order = streams.files.iterator.zipWithIndex.flatMap((count, block) => Iterator.fill(count)(block))
    SevenZipLayout(blocks, withContent.map(content => if content then order.next() else -1))

  /** For each file whether it has content. */
  private def readFiles(in: ByteBuffer): Vector[Boolean] =
    val count  = size(in)
    var result = Vector.fill(count)(true)
    var kind   = in.get().toInt
    while kind != 0 do
      val length = number(in)
      if kind == 0x0e then result = bits(in, count).map(!_)
      else skip(in, length)
      kind = in.get()
    result

  private def readStreams(in: ByteBuffer): Streams =
    val result = new Streams
    val known  = mutable.HashSet.empty[Int]
    var id     = in.get().toInt
    if id == 0x06 then
      result.packPosition = number(in)
      val count = size(in)
      id = in.get()
      while id != 0 do
        if id == 0x09 then result.packSizes = Vector.fill(count)(number(in))
        else if id == 0x0a then digests(in, count)
        else throw new IOException("bad 7z header")
        id = in.get()
      id = in.get()
    if id == 0x07 then
      expect(in, 0x0b)
      val count = size(in)
      expect(in, 0)
      result.folders = Vector.fill(count)(readFolder(in))
      expect(in, 0x0c)
      result.unpackSizes = result.folders.map(folder => Vector.fill(folder.outputs)(number(in)))
      id = in.get()
      if id == 0x0a then
        known ++= digests(in, count)
        id = in.get()
      if id != 0 then throw new IOException("bad 7z header")
      id = in.get()
    result.files = Vector.fill(result.folders.size)(1)
    if id == 0x08 then
      id = in.get()
      if id == 0x0d then
        result.files = result.folders.map(_ => size(in))
        id = in.get()
      if id == 0x09 then
        result.files.foreach(files => (1 until files).foreach(_ => number(in)))
        id = in.get()
      if id == 0x0a then
        digests(in, result.files.zipWithIndex.map((files, i) => if files == 1 && known(i) then 0 else files).sum)
        id = in.get()
      if id != 0 then throw new IOException("bad 7z header")
      id = in.get()
    if id != 0 then throw new IOException("bad 7z header")
    result

  private def readFolder(in: ByteBuffer): Folder =
    var inputs  = 0
    var outputs = 0
    val coders = Vector.fill(size(in)) {
      val flags = in.get()
      val id    = Vector.fill(flags & 0x0f)(in.get() & 0xff)
      if (flags & 0x10) != 0 then
        inputs += size(in)
        outputs += size(in)
      else
        inputs += 1
        outputs += 1
      val properties = new Array[Byte](if (flags & 0x20) != 0 then size(in) else 0)
      in.get(properties)
      Coder(id, properties)
    }
    val pairs = outputs - 1
    (0 until 2 * pairs).foreach(_ => number(in))
    val packed = inputs - pairs
    if packed > 1 then (0 until packed).foreach(_ => number(in))
    Folder(coders, outputs)

  /** Skips checksums; the result are the indexes that have one. */
  private def digests(in: ByteBuffer, count: Int): Seq[Int] =
    val defined = if in.get() != 0 then Vector.fill(count)(true) else bits(in, count)
    val indexes = defined.indices.filter(defined)
    skip(in, 4L * indexes.size)
    indexes

  private def bits(in: ByteBuffer, count: Int): Vector[Boolean] =
    val packed = new Array[Byte]((count + 7) / 8)
    in.get(packed)
    Vector.tabulate(count)(i => (packed(i / 8) & (0x80 >>> (i % 8))) != 0)

  private def expect(in: ByteBuffer, value: Int): Unit =
    if in.get() != value then throw new IOException("bad 7z header")

  private def skip(in: ByteBuffer, length: Long): Unit =
    if length < 0 || length > in.remaining then throw new IOException("bad 7z header")
    in.position(in.position() + length.toInt)

  /** A number of things that take at least one bit each. */
  private def size(in: ByteBuffer): Int =
    val value = number(in)
    if value < 0 || value > 8L * in.capacity then throw new IOException("bad 7z header")
    value.toInt

  /** The leading ones of the first byte tell how many bytes follow; its other bits are the highest ones. */
  private def number(in: ByteBuffer): Long =
    val first = in.get() & 0xff
    val extra = Integer.numberOfLeadingZeros(~(first << 24))
    val low   = (0 until extra).foldLeft(0L)((value, i) => value | (in.get() & 0xffL) << (8 * i))
    if extra >= 7 then low else low | (first & (0x7fL >>> extra)) << (8 * extra)
