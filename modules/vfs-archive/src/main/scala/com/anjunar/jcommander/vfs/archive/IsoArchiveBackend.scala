package com.anjunar.jcommander.vfs.archive

import java.io.{IOException, InputStream}
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_16BE}
import java.nio.file.{Path, StandardOpenOption}
import java.time.{Instant, OffsetDateTime, ZoneOffset}
import scala.collection.mutable
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.{Cancel, EntryKind, VfsError, VfsException}
import com.anjunar.jcommander.spi.RandomReadChannel
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** ISO 9660 read access with a small own reader: primary volume descriptor and directory records,
  * Joliet names when a Joliet supplementary descriptor is present. Rock Ridge and UDF-only images
  * are not interpreted (Rock Ridge images still list with their ISO names). Every file is a set of
  * extents, so all entries offer positioned reads.
  */
@ApplicationScoped
class IsoArchiveBackend extends ArchiveBackend:
  override val id: String              = "iso"
  override val priority: Int           = 50
  override val extensions: Seq[String] = Seq("iso")

  // The ISO signature sits at byte 32769, beyond the 512-byte head: the extension decides.
  override def accepts(name: String, head: Array[Byte]): Boolean =
    ArchiveSignatures.extensionOf(name, extensions).isDefined

  override def matchesSignature(head: Array[Byte]): Boolean = false

  override def open(file: Path)(using Cancel): ArchiveHandle =
    summon[Cancel].check()
    val channel = FileChannel.open(file, StandardOpenOption.READ)
    try new IsoHandle(channel, IsoReader.read(channel))
    catch
      case e: Throwable =>
        channel.close()
        throw e

  private final class IsoHandle(channel: FileChannel, records: Vector[IsoReader.IsoRecord]) extends ArchiveHandle:
    override def items(using Cancel): Iterator[ArchiveItem] =
      records.iterator.zipWithIndex.map { (r, idx) =>
        summon[Cancel].check()
        ArchiveItem(
          id = idx,
          name = if r.directory then r.path + "/" else r.path,
          kind = if r.directory then EntryKind.Directory else EntryKind.File,
          size = if r.directory then None else Some(r.extents.size),
          modified = r.modified,
          hidden = r.hidden
        )
      }

    private def record(item: ArchiveItem): IsoReader.IsoRecord =
      records.lift(item.id).getOrElse(throw VfsException(VfsError.NotFound(item.name)))

    override def open(item: ArchiveItem)(using Cancel): InputStream =
      new ArchiveIo.ExtentInputStream(channel, record(item).extents)

    override def openRandom(item: ArchiveItem)(using Cancel): Option[RandomReadChannel] =
      Some(new ArchiveIo.ExtentRandomChannel(channel, record(item).extents, item.name))

    override def randomAccess: Boolean = true

    override def close(): Unit = channel.close()

/** Minimal ISO 9660 / Joliet directory reader. */
private[archive] object IsoReader:
  final case class IsoRecord(path: String, directory: Boolean, extents: ArchiveIo.Extents, modified: Option[Instant], hidden: Boolean)

  private val FirstDescriptor = 16
  private val MaxDescriptors  = 64
  private val MaxDepth        = 64
  private val MaxRecords      = 4_000_000
  private val MaxDirectory    = 64L * 1024 * 1024

  private final case class Root(extent: Long, length: Long, blockSize: Int, joliet: Boolean)

  def read(ch: FileChannel)(using Cancel): Vector[IsoRecord] =
    val root = findRoot(ch)
    val out     = Vector.newBuilder[IsoRecord]
    var count   = 0
    val visited = mutable.HashSet.empty[Long]
    val queue   = mutable.Queue((("", root.extent, root.length, 0)))
    visited += root.extent
    while queue.nonEmpty do
      summon[Cancel].check()
      val (prefix, extent, length, depth) = queue.dequeue()
      val records = readDirectory(ch, extent, length, root)
      records.foreach { r =>
        val path = if prefix.isEmpty then r.name else s"$prefix/${r.name}"
        count += 1
        if count > MaxRecords then throw new IOException("ISO image has too many entries")
        if r.directory then
          out += IsoRecord(path, directory = true, ArchiveIo.Extents(Vector.empty), r.modified, r.hidden)
          val (start, len) = r.extents.parts.head
          val lba = start / root.blockSize
          if depth < MaxDepth && visited.add(lba) then queue.enqueue((path, lba, len, depth + 1))
        else out += IsoRecord(path, directory = false, r.extents, r.modified, r.hidden)
      }
    out.result()

  private def readBlock(ch: FileChannel, offset: Long, length: Int): Array[Byte] =
    val buf = ByteBuffer.allocate(length)
    while buf.hasRemaining do
      if ch.read(buf, offset + buf.position()) < 0 then throw new IOException("Truncated ISO image")
    buf.array()

  private def le16(b: Array[Byte], at: Int): Int = (b(at) & 0xff) | ((b(at + 1) & 0xff) << 8)

  private def le32(b: Array[Byte], at: Int): Long =
    ((b(at) & 0xffL) | ((b(at + 1) & 0xffL) << 8) | ((b(at + 2) & 0xffL) << 16) | ((b(at + 3) & 0xffL) << 24))

  private def findRoot(ch: FileChannel): Root =
    var primary = Option.empty[Root]
    var joliet  = Option.empty[Root]
    var sector  = FirstDescriptor
    var done    = false
    while !done && sector < FirstDescriptor + MaxDescriptors do
      val d = readBlock(ch, sector.toLong * 2048, 2048)
      if new String(d, 1, 5, ISO_8859_1) != "CD001" then done = true
      else
        (d(0) & 0xff) match
          case 1 if primary.isEmpty =>
            val blockSize = le16(d, 128)
            primary = Some(Root(le32(d, 156 + 2), le32(d, 156 + 10), if blockSize > 0 then blockSize else 2048, joliet = false))
          case 2 if d(88) == '%' && d(89) == '/' && (d(90) == '@' || d(90) == 'C' || d(90) == 'E') =>
            val blockSize = le16(d, 128)
            joliet = Some(Root(le32(d, 156 + 2), le32(d, 156 + 10), if blockSize > 0 then blockSize else 2048, joliet = true))
          case 255 => done = true
          case _   => ()
      sector += 1
    joliet.orElse(primary).getOrElse(throw new IOException("No ISO 9660 volume descriptor"))

  private final case class Raw(name: String, directory: Boolean, extents: ArchiveIo.Extents, modified: Option[Instant], hidden: Boolean)

  private def readDirectory(ch: FileChannel, extent: Long, length: Long, root: Root)(using Cancel): Vector[Raw] =
    if length <= 0 || length > MaxDirectory then Vector.empty
    else
      val data = readBlock(ch, extent * root.blockSize, length.toInt)
      val out  = Vector.newBuilder[Raw]
      // Multi-extent files: records with flag 0x80 continue in the next record of the same name.
      var pending = Option.empty[(String, Vector[(Long, Long)])]
      var pos     = 0
      while pos < data.length do
        val len = data(pos) & 0xff
        if len == 0 then pos = ((pos / root.blockSize) + 1) * root.blockSize
        else if len < 34 || pos + len > data.length then pos = data.length
        else
          val extAttr  = data(pos + 1) & 0xff
          val lba      = le32(data, pos + 2)
          val size     = le32(data, pos + 10)
          val flags    = data(pos + 25) & 0xff
          val nameLen  = data(pos + 32) & 0xff
          val special  = nameLen == 1 && (data(pos + 33) == 0 || data(pos + 33) == 1)
          if !special && 33 + nameLen <= len then
            val name      = decodeName(data, pos + 33, nameLen, root.joliet, (flags & 0x02) != 0)
            val directory = (flags & 0x02) != 0
            val part      = ((lba + extAttr) * root.blockSize) -> size
            if (flags & 0x80) != 0 && !directory then
              pending = Some(name -> (pending.filter(_._1 == name).map(_._2).getOrElse(Vector.empty) :+ part))
            else
              val parts = pending.filter(_._1 == name).map(_._2).getOrElse(Vector.empty) :+ part
              pending = None
              if name.nonEmpty then
                out += Raw(name, directory, ArchiveIo.Extents(parts), date(data, pos + 18), (flags & 0x01) != 0)
          pos += len
      out.result()

  private def decodeName(data: Array[Byte], at: Int, len: Int, joliet: Boolean, directory: Boolean): String =
    val raw  = if joliet then new String(data, at, len - (len % 2), UTF_16BE) else new String(data, at, len, ISO_8859_1)
    val semi = raw.lastIndexOf(';')
    val base = if semi >= 0 then raw.substring(0, semi) else raw
    if !directory && base.endsWith(".") then base.dropRight(1) else base

  private def date(data: Array[Byte], at: Int): Option[Instant] =
    val month = data(at + 1)
    if month < 1 || month > 12 then None
    else
      try
        val offsetMinutes = data(at + 6) * 15
        Some(
          OffsetDateTime
            .of(1900 + (data(at) & 0xff), month, data(at + 2), data(at + 3), data(at + 4), data(at + 5), 0,
              ZoneOffset.ofTotalSeconds(offsetMinutes * 60))
            .toInstant
        )
      catch case NonFatal(_) => None
