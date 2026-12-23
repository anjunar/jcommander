/* Ported from rars (https://github.com/bitplane/rars), archive.rs, volume_extract.rs, rar13.rs, rar15_40/extract.rs and rar50/extract.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.io.{InputStream, OutputStream}
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.{Path, StandardOpenOption}
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import scala.collection.mutable

/** What an entry without content of its own refers to. */
enum RarLink(val target: String):
  /** A symbolic link. */
  case Symbolic(path: String) extends RarLink(path)

  /** Another name of the entry with this name. */
  case Hard(name: String) extends RarLink(name)

  /** The same content as the entry with this name. */
  case Copy(name: String) extends RarLink(name)

/** An entry of a [[RarArchive]].
  *
  * @param name          with `/` between directories, not checked in any other way
  * @param size          unpacked size, if the archive tells
  * @param dosAttributes attributes as in DOS and Windows; 0 if written on another system
  * @param unixMode      file type and permissions if written on Unix
  */
final class RarEntry private[rar] (
    private[rar] val index: Int,
    private[rar] val records: Vector[FileRecord],
    val link: Option[RarLink]
):
  private def first: FileRecord = records.head
  private[rar] def last: FileRecord = records.last

  def name: String              = first.name
  def isDirectory: Boolean      = first.directory
  def size: Option[Long]        = Some(last.size).filter(_ >= 0)
  def modified: Option[Instant] = first.modified
  def isEncrypted: Boolean      = first.encryption.isDefined
  def dosAttributes: Int        = first.dosAttributes
  def unixMode: Option[Int]     = first.unixMode

  private[rar] def codec: Codec                   = first.codec
  private[rar] def solid: Boolean                 = first.solid
  private[rar] def encryption: Option[Encryption] = first.encryption
  private[rar] def packedSize: Long               = records.iterator.map(_.data.length).sum

  /** Whether all volumes with parts of the entry are there. */
  def isComplete: Boolean = !first.splitBefore && !last.splitAfter

  override def toString: String = s"RarEntry($name)"

/** A RAR archive of any version from 1.3 to 7, opened for reading.
  *
  * The headers are read when it is opened. Its files are opened when an entry needs them, unless
  * `keepOpen` was asked for. Entries may be extracted from several threads at the same time.
  */
final class RarArchive private (
    val entries: Vector[RarEntry],
    val isSolid: Boolean,
    val volumes: Vector[Path],
    keys: Keys,
    private[rar] val layout: Option[Layout50],
    held: Option[FileChannel]
) extends AutoCloseable:
  import RarArchive.*

  /** Whether [[RarWriter]] can write a changed version of the archive without losing anything: only
    * RAR 5, in one file, not locked, and without a recovery record or encrypted names.
    */
  def canRewrite: Boolean = layout.isDefined

  /** The same archive with another password for its entries. It shares the open file, if there is one. */
  def withPassword(password: String): RarArchive =
    new RarArchive(entries, isSolid, volumes, new Keys(Some(password)), layout, held)

  /** Whether the entries that have no check of their own were read with the password of this archive. */
  private val proven = new AtomicReference[Option[Boolean]](None)

  /** Whether `entry` can be read with the password of this archive.
    *
    * RAR 5 stores a value to check it with. In older archives this unpacks the smallest encrypted entry,
    * once, which can take a while.
    */
  def accepts(entry: RarEntry, checkCancelled: () => Unit = () => ()): Boolean =
    def fits(attempt: => Unit): Boolean =
      try
        attempt
        true
      catch
        case e: RarException =>
          e.problem != RarProblem.PasswordRequired && e.problem != RarProblem.WrongPassword
    entry.encryption match
      case None => true
      case Some(Encryption.Rar50(countLog, salt, _, check, _)) if check.exists(_.take(8).exists(_ != 0)) =>
        fits(keys.rar50(countLog, salt, check))
      case _ =>
        proven.get.getOrElse {
          val sample = entries.filter(e => e.isEncrypted && !e.isDirectory && e.link.isEmpty && e.isComplete && e.packedSize > 0)
          val result = sample.minByOption(_.size.getOrElse(Long.MaxValue)).forall { smallest =>
            fits(extract(smallest, OutputStream.nullOutputStream(), checkCancelled))
          }
          proven.set(Some(result))
          result
        }

  /** Closes the file, if it was kept open. Running extractions fail. */
  override def close(): Unit = held.foreach(_.close())

  /** A decoder that stands behind an entry of a solid archive, where the next one can go on. */
  private val parked = new AtomicReference[Decoder | Null](null)

  private lazy val byName: Map[String, RarEntry] =
    entries.iterator.filter(e => e.link.isEmpty && !e.isDirectory).map(e => e.name -> e).toMap

  /** Writes the content of `entry` to `out` and checks it. Directories and symbolic links have none;
    * a hard link or a copy has that of the entry it refers to. A checksum that does not match shows only
    * after everything was written.
    *
    * @param checkCancelled called often; may throw to stop
    * @throws RarException if the entry cannot be read
    */
  def extract(entry: RarEntry, out: OutputStream, checkCancelled: () => Unit = () => ()): Unit =
    val source = entry.link match
      case Some(RarLink.Hard(name)) => linked(entry, name)
      case Some(RarLink.Copy(name)) => linked(entry, name)
      case _                        => entry
    source.codec match
      case _ if source.isDirectory || source.link.isDefined => ()
      case Codec.Unknown(reason)       => throw RarException.unsupported(reason)
      case Codec.Stored                => verified(source, out, checkCancelled)(copyStored(source, _))
      case _ if source.packedSize == 0 => verified(source, out, checkCancelled)(_ => ())
      case _                           => decode(source, out, checkCancelled)

  private def linked(entry: RarEntry, name: String): RarEntry =
    byName.getOrElse(name, throw RarException.corrupt(s"${entry.name} refers to $name, which is not in the archive"))

  private def decode(entry: RarEntry, out: OutputStream, checkCancelled: () => Unit): Unit =
    val chain   = solidChain(entry)
    val waiting = parked.getAndSet(null)
    // Goes on behind the last entry of the chain that a parked decoder has unpacked.
    val (decoder, rest) =
      if waiting == null then (new Decoder(entry.codec), chain)
      else
        chain.indexWhere(_.index == waiting.behind) match
          case at if at >= 0 && at < chain.length - 1 => (waiting, chain.drop(at + 1))
          case _                                      => (new Decoder(entry.codec), chain)
    var solid = rest.length < chain.length
    rest.init.foreach { before =>
      val discard = new CheckedOutput(OutputStream.nullOutputStream(), Expected.Nothing, checkCancelled)
      withPacked(before)(decoder.unpack(before, _, solid, discard))
      solid = true
    }
    verified(entry, out, checkCancelled)(target => withPacked(entry)(decoder.unpack(entry, _, solid, target)))
    if isSolid then parked.set(decoder)

  /** The entries to unpack before `entry`, and itself last. */
  private def solidChain(entry: RarEntry): Vector[RarEntry] =
    val chain = mutable.ArrayDeque(entry)
    var index = entry.index - 1
    while index >= 0 && chain.head.solid do
      val before = entries(index)
      // Entries that were not compressed leave the history as it is.
      if !before.isDirectory && before.codec != Codec.Stored && before.packedSize > 0 then
        if !entry.codec.continues(before.codec) then return chain.toVector
        chain.prepend(before)
      index -= 1
    chain.toVector

  private def copyStored(entry: RarEntry, out: OutputStream): Unit =
    withPacked(entry) { in =>
      // Encrypted data is padded to whole blocks.
      var left   = entry.size.getOrElse(Long.MaxValue)
      val buffer = new Array[Byte](CopyBuffer)
      var n      = 0
      while left > 0 && n >= 0 do
        n = in.read(buffer, 0, math.min(buffer.length.toLong, left).toInt)
        if n > 0 then
          out.write(buffer, 0, n)
          left -= n
    }

  private def withPacked[A](entry: RarEntry)(body: InputStream => A): A =
    if !entry.isComplete then
      throw new RarException(RarProblem.MissingVolume, s"A volume with a part of ${entry.name} is missing")
    val cipher = entry.encryption.map(keys.cipher)
    val packed = new FragmentsInputStream(entry.records.map(_.data), held)
    try body(cipher.fold(packed: InputStream)(new DecryptingInputStream(packed, _)))
    finally packed.close()

  /** Opens a part of the archive's file as it is. */
  private[rar] def withBytes[A](part: Fragment)(body: InputStream => A): A =
    val in = new FragmentsInputStream(Vector(part), held)
    try body(in)
    finally in.close()

  private def verified(entry: RarEntry, out: OutputStream, checkCancelled: () => Unit)(write: OutputStream => Unit): Unit =
    val expected = entry.last.expected
    // MACs instead of checksums need the key, which nobody has to have for an empty entry.
    val macs = entry.last.encryption match
      case Some(Encryption.Rar50(_, _, _, _, true)) if entry.packedSize > 0 =>
        entry.encryption.collect { case Encryption.Rar50(countLog, salt, _, check, _) => keys.rar50(countLog, salt, check) }
      case _ => None
    val target = new CheckedOutput(out, expected, checkCancelled)
    var failure = Option.empty[RarException]
    try write(target)
    catch
      case e: RarException if e.problem == RarProblem.Truncated || e.problem == RarProblem.Corrupt => failure = Some(e)
    val empty = entry.packedSize == 0 && target.count == 0 && entry.size.forall(_ == 0)
    if !empty then
      val problem =
        if !target.matches(macs) then
          failure.orElse(Some(new RarException(RarProblem.Checksum, s"The checksum of ${entry.name} does not match")))
        // Old archives may have an entry that ends early, which its checksum confirms. That of
        // RAR 1.3 is too short to prove anything.
        else if failure.exists(_.problem == RarProblem.Corrupt) then failure
        else if entry.size.forall(_ == target.count) then None
        else
          expected match
            case Expected.Crc(_) | Expected.Blake(_) if target.count > 0 => None
            case _ => failure.orElse(Some(RarException.endOfData()))
      problem.foreach(e => throw blame(entry, e))

  /** Formats without a check of the password show a wrong one as damage. */
  private def blame(entry: RarEntry, problem: RarException): RarException =
    val unchecked = entry.encryption.exists {
      case Encryption.Rar50(_, _, _, check, _) => check.forall(_.take(8).forall(_ == 0))
      case _                                   => true
    }
    if unchecked then
      new RarException(RarProblem.WrongPassword, s"Wrong password, or ${entry.name} is damaged", problem)
    else problem

object RarArchive:
  private val CopyBuffer = 64 * 1024

  /** Whether `head`, the first bytes of a file (eight are enough), is the start of a RAR archive. */
  def isRar(head: Array[Byte]): Boolean = Headers.familyOf(head).isDefined

  /** Opens an archive, with all its volumes if it has several: those that lie next to it and have
    * the names that RAR gives them. Any of them may be passed as `path`.
    *
    * @throws RarException if it cannot be read. An archive with encrypted names needs the password
    *                      here, others for their encrypted entries only.
    * @param keepOpen      whether an archive that can be rewritten holds on to its file until it is
    *                      closed, so that it can still be read when another file takes its place
    */
  def open(path: Path, password: Option[String] = None, keepOpen: Boolean = false): RarArchive =
    val keys = new Keys(password)
    val own  = Headers.read(path, keys)
    val (start, first) =
      if !own.volume then (path, own)
      else
        VolumeNames
          .first(path)
          .flatMap(file => readVolume(file, keys).map(file -> _))
          .getOrElse((path, own))
    val volumes = Vector.newBuilder[Path]
    val records = Vector.newBuilder[Vector[FileRecord]]
    var pending = Vector.empty[FileRecord]

    def add(file: Path, headers: VolumeHeaders): Unit =
      volumes += file
      headers.records.foreach { record =>
        if pending.nonEmpty && !record.splitBefore then
          records += pending
          pending = Vector.empty
        pending = pending :+ record
        if !record.splitAfter then
          records += pending
          pending = Vector.empty
      }

    add(start, first)
    var file    = start
    var headers = first
    while headers.volume && headers.next.getOrElse(true) do
      VolumeNames.neighbour(file, 1).flatMap(next => readVolume(next, keys).map(next -> _)) match
        case Some((nextFile, nextHeaders)) =>
          file = nextFile
          headers = nextHeaders
          add(file, headers)
        case None => headers = VolumeHeaders(first.solid, volume = false, None, Vector.empty)
    if pending.nonEmpty then records += pending

    val entries = records.result().zipWithIndex.map((parts, index) => new RarEntry(index, parts, linkOf(parts, keys)))
    val solid   = first.solid || entries.exists(_.solid)
    // Solid archives have to be packed again, which needs all of their content.
    val layout =
      first.layout.filter(_ => !solid || entries.forall(e => !e.isEncrypted && !e.codec.isInstanceOf[Codec.Unknown]))
    val held = Option.when(keepOpen && layout.isDefined)(FileChannel.open(path, StandardOpenOption.READ))
    new RarArchive(entries, solid, volumes.result(), keys, layout, held)

  /** Another volume of the set. A file that only has the name of one is none. */
  private def readVolume(file: Path, keys: Keys): Option[VolumeHeaders] =
    try Some(Headers.read(file, keys)).filter(_.volume)
    catch case e: RarException if e.problem != RarProblem.PasswordRequired => None

  private def linkOf(parts: Vector[FileRecord], keys: Keys): Option[RarLink] =
    val record = parts.head
    // Up to RAR 4, the target of a symbolic link is the entry's data.
    if !record.unixLink || record.encryption.isDefined || record.codec != Codec.Stored || parts.length > 1 ||
      record.size <= 0 || record.size > 4096 || record.splitAfter || record.splitBefore
    then record.redirected
    else
      val in = new FragmentsInputStream(Vector(record.data), None)
      try Some(RarLink.Symbolic(Headers.legacyName(in.readNBytes(record.size.toInt))))
      finally in.close()

  /** An unpacker and the entry it was last used for. */
  private final class Decoder(codec: Codec):
    var behind: Int = -1

    private val unpacker: Unpacker = codec match
      case Codec.V15       => new Unpack15
      case Codec.V20       => new Unpack20
      case Codec.V29       => new Unpack29
      case Codec.V50(_, _) => new Unpack50
      case _               => throw new IllegalArgumentException(codec.toString)

    def unpack(entry: RarEntry, packed: InputStream, solid: Boolean, out: OutputStream): Unit =
      (unpacker, entry.codec) match
        case (unpack: Unpack50, Codec.V50(version, dictionary)) =>
          unpack.version = version
          unpack.dictionary = dictionary
        case _ => ()
      unpacker.unpack(packed, entry.size.getOrElse(-1L), solid, out)
      behind = entry.index

  /** Passes data on and computes its checksum. */
  private final class CheckedOutput(out: OutputStream, expected: Expected, checkCancelled: () => Unit) extends OutputStream:
    var count: Long   = 0
    private val crc   = new CRC32
    private var sum16 = 0
    private val blake = expected match
      case Expected.Blake(_) => new Blake2sp
      case _                 => null

    override def write(b: Int): Unit = write(Array(b.toByte), 0, 1)

    override def write(bytes: Array[Byte], from: Int, length: Int): Unit =
      checkCancelled()
      expected match
        case Expected.Nothing  => ()
        case Expected.Crc(_)   => crc.update(bytes, from, length)
        case Expected.Blake(_) => blake.update(bytes, from, length)
        case Expected.Sum16(_) =>
          var i = from
          while i < from + length do
            sum16 = (sum16 + (bytes(i) & 0xff)) & 0xffff
            sum16 = ((sum16 << 1) | (sum16 >> 15)) & 0xffff
            i += 1
      out.write(bytes, from, length)
      count += length

    def matches(macs: Option[Rar50Keys]): Boolean =
      expected match
        case Expected.Nothing => true
        case Expected.Crc(value) =>
          val actual = crc.getValue.toInt
          value == macs.fold(actual)(_.macCrc(actual))
        case Expected.Blake(value) =>
          val actual = blake.digest()
          java.util.Arrays.equals(value, macs.fold(actual)(_.macHash(actual)))
        case Expected.Sum16(value) => value == sum16

  /** The parts of an entry's packed data as one stream. It ends early if a file does.
    *
    * @param held a channel to read from instead of opening the files; it stays open
    */
  private final class FragmentsInputStream(fragments: Vector[Fragment], held: Option[FileChannel]) extends InputStream:
    private var next                         = 0
    private var left                         = 0L
    private var at                           = 0L
    private var channel: FileChannel | Null = null

    private def advance(): Boolean =
      while left == 0 && next < fragments.length do
        close()
        val fragment = fragments(next)
        next += 1
        if fragment.length > 0 then
          channel = held.getOrElse(FileChannel.open(fragment.file, StandardOpenOption.READ))
          at = fragment.start
          left = fragment.length
      left > 0

    override def read(): Int =
      val one = new Array[Byte](1)
      if read(one, 0, 1) < 0 then -1 else one(0) & 0xff

    override def read(bytes: Array[Byte], from: Int, length: Int): Int =
      if length == 0 then 0
      else if !advance() then -1
      else
        val n = channel.nn.read(ByteBuffer.wrap(bytes, from, math.min(length.toLong, left).toInt), at)
        if n < 0 then
          next = fragments.length
          left = 0
        else
          at += n
          left -= n
        n

    override def close(): Unit =
      if channel != null && held.isEmpty then channel.nn.close()
      channel = null
