/* Ported from rars (https://github.com/bitplane/rars), rar50/write/headers.rs and rar50/write/engine.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.io.{BufferedOutputStream, ByteArrayOutputStream, IOException, InputStream}
import java.nio.ByteBuffer
import java.nio.channels.{Channels, FileChannel}
import java.nio.charset.StandardCharsets
import java.nio.file.{Path, StandardOpenOption}
import java.time.Instant
import java.util.zip.CRC32

/** Writes a RAR 5 archive: new entries, and those of an archive that is to be changed.
  *
  * Entries are written in the order of the calls. The archive is complete after [[finish]]; without it,
  * the file is of no use. Not for use from several threads at the same time.
  */
final class RarWriter private (channel: FileChannel, original: Option[RarArchive], solidDictionary: Option[Int]) extends AutoCloseable:
  import Headers50.*
  import RarWriter.*

  private val out     = new BufferedOutputStream(Channels.newOutputStream(channel), 64 * 1024)
  private lazy val pack = new Pack50

  /** Whether the packer has a history that a solid entry can go on with. */
  private var history = false

  out.write(Signature)
  locally {
    val body = new Header(Main)
    body.vint(if solidDictionary.isDefined then MainSolid else 0)
    out.write(body.bytes(original.flatMap(_.layout).fold(Vector.empty)(_.mainExtras), None))
  }
  original.foreach(archive => archive.layout.foreach(_.comments.foreach(copyBytes(archive, _, () => ()))))

  /** Adds a directory. Its name has `/` between the parts and none at the end. */
  def addDirectory(name: String, modified: Option[Instant]): Unit =
    val header = FileHeader50(FileDirectory, 0, if Windows then 0x10 else 0x41ed, None, None, 0, Host, encode(name), Vector.empty)
    out.write(render(dated(header, modified), None))

  /** Adds a file and packs its content, or stores it if packing does not make it smaller.
    *
    * @param size           how much `open` is going to deliver
    * @param open           may be called twice
    * @param checkCancelled called often; may throw to stop
    */
  def addFile(name: String, modified: Option[Instant], size: Long, open: () => InputStream, checkCancelled: () => Unit = () => ()): Unit =
    val header = FileHeader50(FileCrc, size, if Windows then 0x20 else 0x81a4, None, Some(0), 0, Host, encode(name), Vector.empty)
    packFile(dated(header, modified), size, open, checkCancelled)

  /** Adds an entry of the archive that is being changed, with all that belongs to it. Its data is taken
    * over as it is, unless the archive is solid.
    *
    * @param unpack opens the content of the entry; only used for solid archives
    */
  def copy(entry: RarEntry, name: String, modified: Option[Instant], unpack: () => InputStream, checkCancelled: () => Unit = () => ()): Unit =
    val (archive, block) = originalOf(entry)
    val header           = renamed(block.header, entry, name, modified)
    val data             = entry.records.head.data
    if solidDictionary.isEmpty || data.length == 0 then
      out.write(render(header, Option.when(data.length > 0)(data.length)))
      copyBytes(archive, data, checkCancelled)
    else packFile(header, header.size, unpack, checkCancelled)
    block.children.foreach(copyBytes(archive, _, checkCancelled))

  /** Adds another name for an entry that was already copied to this archive as `target`. */
  def link(entry: RarEntry, target: String, name: String, modified: Option[Instant]): Unit =
    val (archive, block) = originalOf(entry)
    val hard = archive.entries.exists(_.link.exists { case RarLink.Hard(of) => of == entry.name; case _ => false })
    val body = new Bytes
    body.vint(if hard then 4 else 5)
    body.vint(0)
    val bytes = encode(target)
    body.vint(bytes.length)
    body.write(bytes)
    val header = renamed(block.header, entry, name, modified).without(ExtraEncryption, ExtraHash)
    out.write(
      render(
        header.copy(flags = header.flags & ~FileCrc, crc = None, compression = 0, extras = header.extras :+ Extra50(ExtraLink, body.toByteArray)),
        None
      )
    )

  /** Completes the archive and closes it. */
  def finish(): Unit =
    out.write(EndHeader)
    out.flush()
    channel.close()

  /** Closes the file, complete or not. */
  override def close(): Unit = channel.close()

  private def originalOf(entry: RarEntry): (RarArchive, FileBlock50) =
    original.flatMap(archive => archive.layout.map(archive -> _.files(entry.index))) match
      case Some((archive, block)) if archive.entries(entry.index) eq entry => (archive, block)
      case _ => throw new IllegalArgumentException(s"$entry is not of the archive that is being changed")

  private def renamed(header: FileHeader50, entry: RarEntry, name: String, modified: Option[Instant]): FileHeader50 =
    val named = if name == entry.name then header else header.copy(name = encode(name)).without(ExtraVersion)
    if modified == entry.modified then named else dated(named, modified)

  private def packFile(header: FileHeader50, size: Long, open: () => InputStream, checkCancelled: () => Unit): Unit =
    // The header is written again once the packed size is known, so that has to fit into the same space.
    val space      = vintLength(size + size / 8 + 1024)
    val headerAt   = position()
    val dictionary = solidDictionary.getOrElse(Pack50.dictionaryFor(size))
    val power      = Integer.numberOfTrailingZeros(dictionary / Pack50.MinDictionary)
    val solid      = solidDictionary.isDefined && history

    def write(compression: Long)(body: InputStream => Unit): Long =
      val draft = render(header.copy(compression = compression), Some(0), space)
      out.write(draft)
      val dataAt = position()
      val in     = new CheckedInput(open(), checkCancelled)
      try body(in)
      finally in.close()
      val end = position()
      if in.count != size then throw new IOException(s"${new String(header.name, StandardCharsets.UTF_8)} changed while it was read")
      val crc   = header.crc.map(_ => in.crc.getValue.toInt)
      val bytes = render(header.copy(compression = compression, crc = crc), Some(end - dataAt), space)
      val buffer = ByteBuffer.wrap(bytes)
      while buffer.hasRemaining do channel.write(buffer, headerAt + buffer.position())
      end - dataAt

    def store(): Unit = write(0)(_.transferTo(out))

    if size == 0 then store()
    else
      val packed = write((if solid then 0x40 else 0) | Method << 7 | power << 10)(pack.pack(_, dictionary, solid, out, checkCancelled))
      if solidDictionary.isDefined then history = true
      else if packed >= size then
        // The history of a solid archive must hold what was packed, so there it stays as it is.
        channel.truncate(headerAt)
        channel.position(headerAt)
        store()

  /** The place in the file where the next byte goes. */
  private def position(): Long =
    out.flush()
    channel.position()

  private def copyBytes(archive: RarArchive, part: Fragment, checkCancelled: () => Unit): Unit =
    archive.withBytes(part) { in =>
      val buffer = new Array[Byte](64 * 1024)
      var left   = part.length
      while left > 0 do
        checkCancelled()
        val n = in.read(buffer, 0, math.min(buffer.length.toLong, left).toInt)
        if n < 0 then throw RarException.endOfData()
        out.write(buffer, 0, n)
        left -= n
    }

object RarWriter:
  private val Signature = "Rar!\u001a\u0007\u0001\u0000".getBytes(StandardCharsets.ISO_8859_1)

  /** What RAR calls "normal". It is only a hint; the decoder does the same for all. */
  private val Method = 3

  private val Windows = java.io.File.separatorChar == '\\'
  private val Host    = if Windows then 0L else 1L

  private lazy val EndHeader =
    val body = new Header(Headers50.End, flags = 4)
    body.vint(0)
    body.bytes(Vector.empty, None)

  /** Starts a new archive. The file must not exist.
    *
    * @param solidSize the size of all the content, if the archive is to be solid: its entries are packed
    *                  as one, which makes it smaller, but slow to change
    */
  def create(path: Path, solidSize: Option[Long] = None): RarWriter =
    new RarWriter(open(path), None, solidSize.map(Pack50.dictionaryFor(_)))

  /** Starts a new version of `archive` in another file, which must not exist. A comment and other data
    * of the archive as a whole are taken over, its entries only as they are passed to `copy`.
    *
    * @param size of all the content that the new version is going to have, for the dictionary of a solid
    *             archive
    */
  def rewrite(path: Path, archive: RarArchive, size: Long): RarWriter =
    if !archive.canRewrite then throw RarException.unsupported("This RAR archive cannot be changed")
    val dictionaries = archive.entries.iterator.map(_.codec).collect { case Codec.V50(_, dictionary) => dictionary }
    val solid = Option.when(archive.isSolid)(
      Pack50.dictionaryFor(size, dictionaries.maxOption.fold(Pack50.UsualDictionary.toLong)(math.max(_, Pack50.UsualDictionary)))
    )
    new RarWriter(open(path), Some(archive), solid)

  private def open(path: Path): FileChannel =
    FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)

  private def encode(name: String): Array[Byte] = name.getBytes(StandardCharsets.UTF_8)

  /** `header` with another time. */
  private def dated(header: FileHeader50, modified: Option[Instant]): FileHeader50 =
    val plain = header.copy(flags = header.flags & ~Headers50.FileTime, time = None).without(Headers50.ExtraTime)
    modified.filter(time => time.getEpochSecond >= 0 && time.getEpochSecond <= 0xffffffffL) match
      case None => plain
      case Some(time) if time.getNano == 0 =>
        plain.copy(flags = plain.flags | Headers50.FileTime, time = Some(time.getEpochSecond.toInt))
      case Some(time) =>
        val body = new Bytes
        body.vint(0x13) // Unix time, of the last change, with nanoseconds
        body.i32(time.getEpochSecond.toInt)
        body.i32(time.getNano)
        plain.copy(extras = plain.extras :+ Extra50(Headers50.ExtraTime, body.toByteArray))

  /** @param space how many bytes the size of the data takes at least */
  private def render(header: FileHeader50, dataSize: Option[Long], space: Int = 1): Array[Byte] =
    val body = new Header(Headers50.File)
    body.vint(header.flags)
    body.vint(header.size)
    body.vint(header.attributes)
    header.time.foreach(body.i32)
    header.crc.foreach(body.i32)
    body.vint(header.compression)
    body.vint(header.host)
    body.vint(header.name.length)
    body.write(header.name)
    body.bytes(header.extras, dataSize, space)

  private def vintLength(value: Long): Int = math.max(1, (70 - java.lang.Long.numberOfLeadingZeros(value)) / 7)

  private class Bytes extends ByteArrayOutputStream:
    /** A number, filled up with empty bytes to `length`. */
    def vint(value: Long, length: Int = 1): Unit =
      var rest  = value
      var count = 1
      while (rest & ~0x7fL) != 0 || count < length do
        write((rest & 0x7f).toInt | 0x80)
        rest >>>= 7
        count += 1
      write(rest.toInt)

    def i32(value: Int): Unit =
      var shift = 0
      while shift < 32 do
        write(value >>> shift)
        shift += 8

  /** Collects the fields of a block of this kind. */
  private final class Header(kind: Long, flags: Long = 0) extends Bytes:
    def bytes(extras: Vector[Extra50], dataSize: Option[Long], space: Int = 1): Array[Byte] =
      val extra = new Bytes
      extras.foreach { record =>
        extra.vint(record.data.length + vintLength(record.kind))
        extra.vint(record.kind)
        extra.write(record.data)
      }
      val rest = new Bytes
      rest.vint(kind)
      rest.vint(flags | (if extra.size > 0 then Headers50.BlockExtra else 0) | (if dataSize.isDefined then Headers50.BlockData else 0))
      if extra.size > 0 then rest.vint(extra.size)
      dataSize.foreach(rest.vint(_, space))
      writeTo(rest)
      extra.writeTo(rest)
      val sized = new Bytes
      sized.vint(rest.size)
      rest.writeTo(sized)
      val crc = new CRC32
      crc.update(sized.toByteArray)
      val whole = new Bytes
      whole.i32(crc.getValue.toInt)
      sized.writeTo(whole)
      whole.toByteArray

  /** Counts what is read and computes its checksum. */
  private final class CheckedInput(in: InputStream, checkCancelled: () => Unit) extends InputStream:
    val crc         = new CRC32
    var count: Long = 0

    override def read(): Int =
      val one = new Array[Byte](1)
      if read(one, 0, 1) < 0 then -1 else one(0) & 0xff

    override def read(bytes: Array[Byte], from: Int, length: Int): Int =
      checkCancelled()
      val n = in.read(bytes, from, length)
      if n > 0 then
        crc.update(bytes, from, n)
        count += n
      n

    override def close(): Unit = in.close()
