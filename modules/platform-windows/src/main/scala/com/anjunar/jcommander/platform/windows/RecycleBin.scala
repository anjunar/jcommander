package com.anjunar.jcommander.platform.windows

import java.nio.{ByteBuffer, ByteOrder}
import java.nio.charset.StandardCharsets.UTF_16LE
import java.nio.file.{Files, LinkOption, Path}
import java.time.Instant
import java.util.Locale
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.{VfsError, VfsException}

/** The recycle bin of Windows as it lies on disk, for putting entries back without the shell: every volume
  * keeps `\$Recycle.Bin\<SID>\` per user, and in it each recycled entry as `$R…` beside a `$I…` record of
  * the same suffix with its original path and deletion time. Putting back moves `$R…` to that path and
  * removes the record, as Explorer does.
  */
object RecycleBin:
  /** A recycled entry: where it was, when it was recycled, its record and the entry itself. */
  final case class Item(original: String, deleted: Instant, record: Path, entry: Path)

  /** 100-nanosecond steps from 1601-01-01 (FILETIME) to 1970-01-01. */
  private val EpochOffset = 116_444_736_000_000_000L

  def fromFileTime(value: Long): Instant =
    val ticks = value - EpochOffset
    Instant.ofEpochSecond(Math.floorDiv(ticks, 10_000_000L), Math.floorMod(ticks, 10_000_000L) * 100L)

  def toFileTime(instant: Instant): Long =
    EpochOffset + instant.getEpochSecond * 10_000_000L + instant.getNano / 100

  /** Original path and deletion time of a `$I` record: version 1 (Vista to 8.1, the path in 260 UTF-16 units)
    * or version 2 (Windows 10 and later, the length in units, then the path).
    */
  def parse(bytes: Array[Byte]): Option[(String, Instant)] =
    if bytes.length < 28 then None
    else
      val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
      val path = buffer.getLong(0) match
        case 1L => Some(new String(bytes, 24, math.min(520, bytes.length - 24), UTF_16LE))
        case 2L =>
          val units = buffer.getInt(24)
          Option.when(units > 0 && 28L + units * 2L <= bytes.length)(new String(bytes, 28, units * 2, UTF_16LE))
        case _ => None
      path.map(_.takeWhile(_ != '\u0000')).filter(_.nonEmpty).map(_ -> fromFileTime(buffer.getLong(16)))

  /** A version-2 record, as Windows 10 writes it. */
  def render(original: String, size: Long, deleted: Instant): Array[Byte] =
    val path = (original + "\u0000").getBytes(UTF_16LE)
    val buffer = ByteBuffer.allocate(28 + path.length).order(ByteOrder.LITTLE_ENDIAN)
    buffer.putLong(2L).putLong(size).putLong(toFileTime(deleted)).putInt(path.length / 2).put(path)
    buffer.array()

  /** The bins of the volume of `path` this user can read: the folders below `\$Recycle.Bin`. */
  def binsFor(path: Path): Vector[Path] =
    Option(path.toAbsolutePath.getRoot).toVector.map(_.resolve("$Recycle.Bin")).flatMap(list).filter(Files.isDirectory(_))

  /** The recycled entries of one bin; an unreadable bin (another user's) has none. */
  def items(bin: Path): Vector[Item] =
    list(bin).flatMap { record =>
      val name = record.getFileName.toString
      if !name.startsWith("$I") then None
      else
        try parse(Files.readAllBytes(record)).map((original, deleted) => Item(original, deleted, record, bin.resolve("$R" + name.drop(2))))
        catch case NonFatal(_) => None
    }

  /** Puts the newest entry of `original` recycled at `since` or later back; `false` without one. Something
    * standing at `original` stays.
    */
  def restore(original: Path, since: Instant, bins: Seq[Path]): Boolean =
    val target = original.toAbsolutePath.normalize()
    val key = target.toString.toLowerCase(Locale.ROOT)
    val earliest = since.minusSeconds(2)
    bins.iterator
      .flatMap(items)
      .filter(item => item.original.toLowerCase(Locale.ROOT) == key && !item.deleted.isBefore(earliest))
      .filter(item => Files.exists(item.entry, LinkOption.NOFOLLOW_LINKS))
      .maxByOption(_.deleted) match
      case None => false
      case Some(item) =>
        if Files.exists(target, LinkOption.NOFOLLOW_LINKS) then throw VfsException(VfsError.AlreadyExists(target.toString))
        Option(target.getParent).foreach(Files.createDirectories(_))
        Files.move(item.entry, target)
        Files.deleteIfExists(item.record)
        true

  private def list(folder: Path): Vector[Path] =
    try Using.resource(Files.list(folder))(_.iterator.asScala.toVector)
    catch case NonFatal(_) => Vector.empty
