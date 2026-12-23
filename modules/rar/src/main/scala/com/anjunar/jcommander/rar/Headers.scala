/* Ported from rars (https://github.com/bitplane/rars), archive.rs, rar50.rs and rar15_40.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.io.{EOFException, InputStream}
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.{CharacterCodingException, StandardCharsets}
import java.nio.file.{Path, StandardOpenOption}
import java.time.{DateTimeException, Instant, LocalDateTime, ZoneId}

/** How an entry's data is packed. */
private[rar] enum Codec:
  case Stored
  case V15
  case V20
  case V29
  case V50(version: Int, dictionary: Long)

  /** Listed, but not readable. */
  case Unknown(reason: String)

  /** Whether an entry packed as `this` can continue the history of one packed as `other`. */
  def continues(other: Codec): Boolean = ordinal == other.ordinal

/** How an entry's data is encrypted. */
private[rar] enum Encryption:
  case Rar13
  case Rar15
  case Rar20

  /** @param salt empty in archives without one */
  case Rar30(salt: Array[Byte])

  /** @param keyed whether the checksums are MACs */
  case Rar50(countLog: Int, salt: Array[Byte], iv: Array[Byte], check: Option[Array[Byte]], keyed: Boolean)

/** What the unpacked data is checked against. */
private[rar] enum Expected:
  case Nothing
  case Sum16(value: Int)
  case Crc(value: Int)
  case Blake(hash: Array[Byte])

/** The part of an entry's packed data that one volume holds. */
private[rar] final case class Fragment(file: Path, start: Long, length: Long)

/** An entry as one volume describes it.
  *
  * @param size       unpacked size, or -1 if the archive does not say
  * @param solid      whether the data continues the history of the entry before
  * @param unixLink   whether the data is the target of a symbolic link
  * @param redirected a RAR 5 link
  */
private[rar] final case class FileRecord(
    name: String,
    directory: Boolean,
    size: Long,
    modified: Option[Instant],
    codec: Codec,
    solid: Boolean,
    encryption: Option[Encryption],
    expected: Expected,
    splitBefore: Boolean,
    splitAfter: Boolean,
    data: Fragment,
    dosAttributes: Int = 0,
    unixMode: Option[Int] = None,
    unixLink: Boolean = false,
    redirected: Option[RarLink] = None
)

/** What the headers of one archive file say.
  *
  * @param volume whether the file is part of a multi-volume set
  * @param next   whether another volume follows; `None` if the file does not say
  * @param layout what is needed to write the archive again, if that is possible without a loss
  */
private[rar] final case class VolumeHeaders(
    solid: Boolean,
    volume: Boolean,
    next: Option[Boolean],
    records: Vector[FileRecord],
    layout: Option[Layout50] = None
)

/** Positioned reads of an archive file, counted from its RAR signature. */
private[rar] final class ArchiveFile(val path: Path, channel: FileChannel, val offset: Long) extends AutoCloseable:
  val length: Long = channel.size() - offset

  /** @throws RarException if the file ends before */
  def read(at: Long, count: Int): Array[Byte] =
    if at < 0 || at + count > length then throw RarException.truncated("RAR archive ends too early")
    val buffer = ByteBuffer.allocate(count)
    while buffer.hasRemaining do
      if channel.read(buffer, offset + at + buffer.position()) < 0 then throw new EOFException(path.toString)
    buffer.array()

  def fragment(at: Long, count: Long): Fragment = Fragment(path, offset + at, count)

  override def close(): Unit = channel.close()

/** A cursor over header fields. */
private[rar] final class Fields(bytes: Array[Byte], private var at: Int, val end: Int):
  private def take(count: Int): Int =
    if count < 0 || count > end - at then throw RarException.truncated("RAR header is too short")
    val from = at
    at += count
    from

  /** The fields from here on, to be read a second time. */
  def copy(): Fields = new Fields(bytes, at, end)

  def position: Int = at
  def left: Int     = end - at

  def u8(): Int  = bytes(take(1)) & 0xff
  def u16(): Int = { val p = take(2); (bytes(p) & 0xff) | (bytes(p + 1) & 0xff) << 8 }
  def i32(): Int = u16() | u16() << 16
  def u32(): Long = i32() & 0xffffffffL
  def i64(): Long = u32() | u32() << 32

  def bytes(count: Int): Array[Byte] =
    val from = take(count)
    java.util.Arrays.copyOfRange(bytes, from, from + count)

  /** The next `count` bytes as fields of their own. */
  def section(count: Int): Fields =
    val from = take(count)
    new Fields(bytes, from, from + count)

  /** A RAR 5 number: seven bits a byte, low ones first. */
  def vint(): Long =
    var value = 0L
    var shift = 0
    while shift < 70 do
      val byte = u8()
      value |= (byte & 0x7fL) << shift
      if (byte & 0x80) == 0 then return value
      shift += 7
    throw RarException.corrupt("RAR 5 number is too long")

  /** A number that says how many bytes follow. */
  def size(): Int =
    val value = vint()
    if value < 0 || value > left then throw RarException.truncated("RAR header is too short")
    value.toInt

private[rar] object Headers:
  private val Signature50 = "Rar!\u001a\u0007\u0001\u0000".getBytes(StandardCharsets.ISO_8859_1)
  private val Signature15 = "Rar!\u001a\u0007\u0000".getBytes(StandardCharsets.ISO_8859_1)
  private val Signature13 = "RE~^".getBytes(StandardCharsets.ISO_8859_1)

  /** How far into a self-extracting archive the signature is looked for. */
  private val ScanLimit = 8 << 20

  enum Family:
    case Rar13, Rar15, Rar50

  /** Reads the headers of one archive file. */
  def read(path: Path, keys: Keys): VolumeHeaders =
    val channel = FileChannel.open(path, StandardOpenOption.READ)
    try
      val (family, offset) = find(channel).getOrElse(throw RarException.corrupt("Not a RAR archive"))
      val file             = new ArchiveFile(path, channel, offset)
      family match
        case Family.Rar13 => Headers13.read(file)
        case Family.Rar15 => Headers15.read(file, keys)
        case Family.Rar50 => Headers50.read(file, keys)
    finally channel.close()

  /** The format that `head`, the first bytes of a file, shows. */
  def familyOf(head: Array[Byte]): Option[Family] = familyAt(head, 0, head.length)

  private def familyAt(bytes: Array[Byte], at: Int, end: Int): Option[Family] =
    def has(signature: Array[Byte]) =
      signature.length <= end - at && signature.indices.forall(i => bytes(at + i) == signature(i))
    if bytes.isEmpty || at >= end || bytes(at) != 'R' then None
    else if has(Signature50) then Some(Family.Rar50)
    else if has(Signature15) then Some(Family.Rar15)
    else if has(Signature13) then Some(Family.Rar13)
    else None

  /** The first signature. The short one of RAR 1.3 counts only if no other follows, since a
    * self-extracting stub may contain it by chance.
    */
  private def find(channel: FileChannel): Option[(Family, Long)] =
    def load(count: Int): (Array[Byte], Int) =
      val buffer = ByteBuffer.allocate(math.min(channel.size(), count.toLong).toInt)
      while buffer.hasRemaining && channel.read(buffer, buffer.position().toLong) >= 0 do ()
      (buffer.array(), buffer.position())

    val (head, headEnd) = load(Signature50.length)
    familyAt(head, 0, headEnd).map(_ -> 0L).orElse {
      val (bytes, end) = load(ScanLimit + Signature50.length)
      var old          = Option.empty[(Family, Long)]
      var found        = Option.empty[(Family, Long)]
      var at           = 0
      while found.isEmpty && at < end do
        familyAt(bytes, at, end) match
          case Some(Family.Rar13) => if old.isEmpty then old = Some(Family.Rar13 -> at.toLong)
          case Some(family)       => found = Some(family -> at.toLong)
          case None               => ()
        at += 1
      found.orElse(old)
    }

  /** A time as DOS stores it, which is local time with a resolution of two seconds. */
  def dosTime(value: Int): Option[Instant] =
    try
      Some(
        LocalDateTime
          .of(1980 + (value >>> 25), (value >>> 21) & 15, (value >>> 16) & 31, (value >>> 11) & 31, (value >>> 5) & 63, (value & 31) * 2)
          .atZone(ZoneId.systemDefault())
          .toInstant
      )
    catch case _: DateTimeException => None

  def utf8(bytes: Array[Byte]): Option[String] =
    try Some(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString)
    catch case _: CharacterCodingException => None

  /** The upper half of code page 850, which DOS used in Western Europe. The JDK's own charset for it
    * is missing in native images.
    */
  private val CodePage850 =
    "ÇüéâäàåçêëèïîìÄÅÉæÆôöòûùÿÖÜø£Ø×ƒ" +
    "áíóúñÑªº¿®¬½¼¡«»░▒▓│┤ÁÂÀ©╣║╗╝¢¥┐" +
    "└┴┬├─┼ãÃ╚╔╩╦╠═╬¤ðÐÊËÈıÍÎÏ┘┌█▄¦Ì▀" +
    "ÓßÔÒõÕµþÞÚÛÙýÝ¯´\u00ad±‗¾¶§÷¸°¨·¹³²■\u00a0"

  /** A name from a time before Unicode, which does not say what code page it is in. */
  def legacyName(bytes: Array[Byte]): String =
    val name = bytes.takeWhile(_ != 0)
    utf8(name).getOrElse(name.map(b => if b >= 0 then b.toChar else CodePage850(b & 0x7f)).mkString)
