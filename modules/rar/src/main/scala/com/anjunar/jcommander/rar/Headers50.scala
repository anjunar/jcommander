/* Ported from rars (https://github.com/bitplane/rars), rar50.rs and filename.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.zip.CRC32

/** Headers of RAR 5 and 7. */
private[rar] object Headers50:
  private val SignatureSize = 8

  private val Main    = 1L
  private val File    = 2L
  private val Encrypt = 4L
  private val End     = 5L

  private val BlockExtra       = 0x01L
  private val BlockData        = 0x02L
  private val BlockSplitBefore = 0x08L
  private val BlockSplitAfter  = 0x10L

  private val MainVolume = 0x01L
  private val MainSolid  = 0x04L

  private val FileDirectory   = 0x01L
  private val FileTime        = 0x02L
  private val FileCrc         = 0x04L
  private val FileUnknownSize = 0x08L

  private val ExtraEncryption = 1L
  private val ExtraHash       = 2L
  private val ExtraTime       = 3L
  private val ExtraVersion    = 4L
  private val ExtraLink       = 5L

  /** Seconds from 1601 to 1970. */
  private val WindowsEpoch = 11644473600L

  private final class Block(val kind: Long, val flags: Long, val fields: Fields, val extra: Fields, val dataStart: Long, val dataSize: Long):
    def next: Long = dataStart + dataSize

  def read(file: ArchiveFile, keys: Keys): VolumeHeaders =
    var headerKey = Option.empty[Array[Byte]]
    var main      = block(file, SignatureSize, None)
    if main.kind == Encrypt then
      headerKey = Some(archiveKey(main.fields, keys))
      main = block(file, main.next, headerKey)
    if main.kind != Main then throw RarException.corrupt("RAR 5 main header is missing")
    val flags   = main.fields.vint()
    val records = Vector.newBuilder[FileRecord]
    var next    = Option.empty[Boolean]
    var at      = main.next
    var ended   = false
    while !ended && at < file.length do
      val current =
        try Some(block(file, at, headerKey))
        // The file was cut: what is there can still be read.
        catch case e: RarException if e.problem == RarProblem.Truncated => None
      current match
        case None => ended = true
        case Some(block) =>
          at = block.next
          if block.kind == File then records += fileRecord(file, block)
          else if block.kind == End then
            next = Some(block.fields.left > 0 && (block.fields.vint() & 1) != 0)
            ended = true
    VolumeHeaders((flags & MainSolid) != 0, (flags & MainVolume) != 0, next, records.result())

  private def archiveKey(fields: Fields, keys: Keys): Array[Byte] =
    if fields.vint() != 0 then throw RarException.unsupported("RAR 5 header encryption version")
    val checked  = (fields.vint() & 1) != 0
    val countLog = fields.u8()
    val salt     = fields.bytes(16)
    keys.rar50(countLog, salt, Option.when(checked)(fields.bytes(12))).key

  private def block(file: ArchiveFile, at: Long, key: Option[Array[Byte]]): Block =
    val (header, stored) = key match
      case None =>
        val start = file.read(at, math.min(14L, file.length - at).toInt)
        val size  = headerSize(start)
        (file.read(at, size), size)
      case Some(key) =>
        val iv    = file.read(at, 16)
        val start = file.read(at + 16, 16)
        new AesCipher(key, iv).decrypt(start, 0, 16)
        val size    = headerSize(start)
        val rounded = (size + 15) & ~15
        val bytes   = file.read(at + 16, rounded)
        new AesCipher(key, iv).decrypt(bytes, 0, rounded)
        (java.util.Arrays.copyOf(bytes, size), 16 + rounded)
    val crc = new CRC32
    crc.update(header, 4, header.length - 4)
    val fields = new Fields(header, 0, header.length)
    if fields.i32() != crc.getValue.toInt then
      throw new RarException(RarProblem.Checksum, "RAR 5 block header is damaged")
    fields.vint() // size
    val kind      = fields.vint()
    val flags     = fields.vint()
    val extraSize = if (flags & BlockExtra) != 0 then fields.vint() else 0
    val dataSize  = if (flags & BlockData) != 0 then fields.vint() else 0
    if extraSize < 0 || extraSize > fields.left || dataSize < 0 || at + stored + dataSize < 0 then
      throw RarException.corrupt("RAR 5 block header has invalid sizes")
    val own   = fields.section(fields.left - extraSize.toInt)
    val extra = fields.section(fields.left)
    new Block(kind, flags, own, extra, at + stored, dataSize)

  /** Size of the whole header, from its CRC to its extra records. */
  private def headerSize(start: Array[Byte]): Int =
    val fields = new Fields(start, 4, start.length)
    val size   = fields.vint()
    // RAR itself allows 2 MiB.
    if size <= 0 || size > (8 << 20) then throw RarException.corrupt("RAR 5 header size is invalid")
    fields.position + size.toInt

  private def fileRecord(file: ArchiveFile, block: Block): FileRecord =
    val fields      = block.fields
    val flags       = fields.vint()
    val size        = fields.vint()
    val attributes  = fields.vint()
    val unixTime    = Option.when((flags & FileTime) != 0)(Instant.ofEpochSecond(fields.u32()))
    val crc         = Option.when((flags & FileCrc) != 0)(fields.i32())
    val compression = fields.vint()
    val unix        = fields.vint() == 1
    val name        = decodeName(fields.bytes(fields.size()))
    if size < 0 && (flags & FileUnknownSize) == 0 then throw RarException.corrupt("RAR 5 file size is invalid")

    val record = FileRecord(
      name = name,
      directory = (flags & FileDirectory) != 0,
      size = if (flags & FileUnknownSize) != 0 then -1 else size,
      modified = unixTime,
      codec = codec(compression),
      solid = (compression & 0x40) != 0,
      encryption = None,
      expected = crc.fold(Expected.Nothing)(Expected.Crc(_)),
      splitBefore = (block.flags & BlockSplitBefore) != 0,
      splitAfter = (block.flags & BlockSplitAfter) != 0,
      data = file.fragment(block.dataStart, block.dataSize),
      dosAttributes = if unix then 0 else attributes.toInt,
      unixMode = Option.when(unix)(attributes.toInt & 0xffff)
    )
    withExtras(record, block.extra)

  private def codec(info: Long): Codec =
    val version = (info & 0x3f).toInt
    val method  = ((info >> 7) & 7).toInt
    val power   = ((info >> 10) & 0x1f).toInt
    if method == 0 then Codec.Stored
    else if version > 1 then Codec.Unknown(s"RAR compression version ${version + 50}")
    else if method > 5 then Codec.Unknown(s"RAR 5 compression method $method")
    else if version == 0 then
      if power > 15 || (info >> 15) != 0 then Codec.Unknown("RAR 5 dictionary size")
      else Codec.V50(0, 0x20000L << power)
    else
      val fraction = (info >> 15) & 0x1f
      // RAR 7 can pack the way RAR 5 does, with its own dictionary sizes.
      Codec.V50(if (info & 0x100000) != 0 then 0 else 1, (32 + fraction) << (power + 12))

  private def withExtras(start: FileRecord, extra: Fields): FileRecord =
    var record = start
    // Records that are cut short end the list, as in RAR itself.
    var ended = false
    while !ended && extra.left > 0 do
      val parsed =
        try
          val data = extra.section(extra.size())
          Some(data.vint() -> data)
        catch case _: RarException => None
      parsed match
        case None               => ended = true
        case Some((kind, data)) => record = withExtra(record, kind, data)
    record

  private def withExtra(record: FileRecord, kind: Long, data: Fields): FileRecord =
    kind match
      case ExtraEncryption =>
        if data.vint() != 0 then throw RarException.unsupported("RAR 5 encryption version")
        val flags    = data.vint()
        val countLog = data.u8()
        val salt     = data.bytes(16)
        val iv       = data.bytes(16)
        val check    = Option.when((flags & 1) != 0)(data.bytes(12))
        record.copy(encryption = Some(Encryption.Rar50(countLog, salt, iv, check, keyed = (flags & 2) != 0)))
      case ExtraHash =>
        if data.vint() == 0 then record.copy(expected = Expected.Blake(data.bytes(32))) else record
      case ExtraTime => optional(record)(modified(data).fold(record)(time => record.copy(modified = Some(time))))
      case ExtraVersion =>
        optional(record) {
          data.vint()
          val version = data.vint()
          if version == 0 then record else record.copy(name = s"${record.name};$version")
        }
      case ExtraLink =>
        val linkKind = data.vint()
        data.vint() // flags
        val target = decodeName(data.bytes(data.size()))
        val link = linkKind match
          case 1     => Some(RarLink.Symbolic(target))
          case 2 | 3 => Some(RarLink.Symbolic(target.stripPrefix("\\??\\").stripPrefix("/??/").replace('\\', '/')))
          case 4     => Some(RarLink.Hard(target))
          case 5     => Some(RarLink.Copy(target))
          case _     => None
        record.copy(redirected = link)
      case _ => record

  /** Damaged records of this kind do not cost the entry. */
  private def optional(record: FileRecord)(parsed: => FileRecord): FileRecord =
    try parsed
    catch case _: RarException => record

  private def modified(data: Fields): Option[Instant] =
    val flags = data.vint()
    if (flags & 2) == 0 then None
    else if (flags & 1) != 0 then
      val seconds = Instant.ofEpochSecond(data.u32())
      // The fractions follow all the times.
      val others = java.lang.Long.bitCount(flags & 0x0c)
      if (flags & 0x10) == 0 || data.left < others * 4 + 4 then Some(seconds)
      else
        data.bytes(others * 4)
        val nanos = data.u32()
        Some(if nanos < 1000000000L then seconds.plusNanos(nanos) else seconds)
    else
      val ticks = data.i64()
      Option.when(ticks >= 0)(Instant.ofEpochSecond(ticks / 10000000 - WindowsEpoch, ticks % 10000000 * 100))

  /** Names are UTF-8. A mark in front says that bytes which are not valid UTF-8 are in there as
    * U+E080 to U+E0FF.
    */
  private def decodeName(bytes: Array[Byte]): String =
    val name = new String(bytes.takeWhile(_ != 0), StandardCharsets.UTF_8)
    if name.indexOf('\ufffe') < 0 then name
    else name.filter(_ != '\ufffe').map(c => if c >= '\ue080' && c <= '\ue0ff' then (c - 0xe000).toChar else c)
