/* Ported from rars (https://github.com/bitplane/rars), rar15_40.rs and file_times.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.zip.CRC32

/** Headers of RAR 1.5 to 4. */
private[rar] object Headers15:
  private val SignatureSize = 7
  private val BaseSize      = 7
  private val FileFixedSize = 32

  private val Mark    = 0x72
  private val Main    = 0x73
  private val File    = 0x74
  private val Comment = 0x75
  private val OldAuth = 0x76
  private val Sub     = 0x77
  private val Sign    = 0x79
  private val End     = 0x7b

  private val LongBlock = 0x8000

  private val MainVolume    = 0x01
  private val MainComment   = 0x02
  private val MainSolid     = 0x08
  private val MainEncrypted = 0x80

  private val SplitBefore   = 0x01
  private val SplitAfter    = 0x02
  private val Password      = 0x04
  private val FileComment   = 0x08
  private val Solid         = 0x10
  private val Large         = 0x100
  private val Unicode       = 0x200
  private val Salt          = 0x400
  private val ExtTime       = 0x1000
  private val DirectoryMask = 0xe0

  private val EndNextVolume = 0x01

  private val HostUnix = 3
  private val HostBeOs = 5

  private final class Block(val header: Array[Byte], val headSize: Int, val dataStart: Long):
    val kind: Int     = header(2) & 0xff
    val flags: Int    = u16(header, 3)
    val dataSize: Long = if (flags & LongBlock) != 0 then new Fields(header, BaseSize, header.length).u32() else 0
    def next: Long    = dataStart + dataSize

  private def u16(bytes: Array[Byte], at: Int): Int = (bytes(at) & 0xff) | (bytes(at + 1) & 0xff) << 8

  def read(file: ArchiveFile, keys: Keys): VolumeHeaders =
    val main = plainBlock(file, SignatureSize)
    if main.kind != Main then throw RarException.corrupt("RAR main header is missing")
    val solid     = (main.flags & MainSolid) != 0
    val encrypted = (main.flags & MainEncrypted) != 0
    val records   = Vector.newBuilder[FileRecord]
    var next      = Option.empty[Boolean]
    var at        = main.next
    var first     = true
    var ended     = false
    while !ended && at < file.length do
      val block =
        try Some(if encrypted then encryptedBlock(file, at, keys, first) else plainBlock(file, at))
        // The file was cut: what is there can still be read.
        catch case e: RarException if e.problem == RarProblem.Truncated && !first => None
      block match
        case None => ended = true
        case Some(block) =>
          first = false
          at = block.next
          block.kind match
            case File =>
              val (record, packed) = fileRecord(file, block, solid)
              records += record
              at = block.dataStart + packed
            case End =>
              next = Some((block.flags & EndNextVolume) != 0)
              ended = true
            case _ => ()
    VolumeHeaders(solid, (main.flags & MainVolume) != 0, next, records.result())

  private def plainBlock(file: ArchiveFile, at: Long): Block =
    val size = u16(file.read(at, BaseSize), 5)
    if size < BaseSize then throw RarException.corrupt("RAR block header is too short")
    var header = file.read(at, size)
    val names  = ownerNames(header)
    if names > 0 then header = file.read(at, size + names)
    check(header, size, strict = false)
    new Block(header, size, at + size)

  private def encryptedBlock(file: ArchiveFile, at: Long, keys: Keys, first: Boolean): Block =
    val cipher = keys.rar30(file.read(at, 8))
    val start  = file.read(at + 8, 16)
    cipher.decrypt(start, 0, 16)
    // There is no other check of the password than whether the first header makes sense.
    def wrong(e: RarException) =
      if first then new RarException(RarProblem.WrongPassword, "Wrong password, or the RAR archive is damaged", e) else e
    try
      val size = u16(start, 5)
      if size < BaseSize then throw RarException.corrupt("RAR block header is too short")
      val rounded = (size + 15) & ~15
      val header  = java.util.Arrays.copyOf(start, rounded)
      if rounded > 16 then
        val rest = file.read(at + 24, rounded - 16)
        cipher.decrypt(rest, 0, rest.length)
        System.arraycopy(rest, 0, header, 16, rest.length)
      val exact = java.util.Arrays.copyOf(header, size)
      check(exact, size, strict = first)
      new Block(exact, size, at + 8 + rounded)
    catch case e: RarException => throw wrong(e)

  /** Checks the header's CRC. Old signature blocks carry wrong ones, which only matters where the
    * CRC tells whether the password is right.
    */
  private def check(header: Array[Byte], size: Int, strict: Boolean): Unit =
    val kind  = header(2) & 0xff
    val flags = u16(header, 3)
    if (flags & LongBlock) != 0 && size < BaseSize + 4 then throw RarException.corrupt("RAR block header is too short")
    val exempt = kind == Mark || kind == OldAuth || kind == Sign
    if strict || !exempt then
      // Comments inside a header, and nothing else, are left out.
      val end = kind match
        case Sub                                      => header.length
        case Main if (flags & MainComment) != 0       => math.min(13, size)
        case Comment                                  => math.min(13, size)
        case File if (flags & FileComment) != 0       => math.min(fileFieldsEnd(header, flags), size)
        case _                                        => size
      val crc = new CRC32
      crc.update(header, 2, end - 2)
      if (crc.getValue & 0xffff) != u16(header, 0) then
        throw new RarException(RarProblem.Checksum, "RAR block header is damaged")

  private def fileFieldsEnd(header: Array[Byte], flags: Int): Int =
    if header.length < FileFixedSize then throw RarException.corrupt("RAR file header is too short")
    FileFixedSize + (if (flags & Large) != 0 then 8 else 0) + u16(header, 26) + (if (flags & Salt) != 0 then 8 else 0)

  /** RAR 2 counts the Unix owner names in a block's CRC, though they are its data. */
  private def ownerNames(header: Array[Byte]): Int =
    if (header(2) & 0xff) != Sub || (u16(header, 3) & LongBlock) == 0 || header.length < 18 || u16(header, 11) != 0x0101
    then 0
    else
      val names = u16(header, 14) + u16(header, 16)
      if names > new Fields(header, 7, 11).u32() then 0 else names

  private def fileRecord(file: ArchiveFile, block: Block, archiveSolid: Boolean): (FileRecord, Long) =
    val flags = block.flags
    if block.headSize < FileFixedSize || (flags & LongBlock) == 0 then
      throw RarException.corrupt("RAR file header is too short")
    val fields     = new Fields(block.header, BaseSize, block.headSize)
    var packed     = fields.u32()
    var unpacked   = fields.u32()
    val host       = fields.u8()
    val crc        = fields.i32()
    val time       = fields.i32()
    val version    = fields.u8()
    val method     = fields.u8()
    val nameSize   = fields.u16()
    val attributes = fields.i32()
    if (flags & Large) != 0 then
      packed |= fields.u32() << 32
      unpacked |= fields.u32() << 32
      if packed < 0 then throw RarException.corrupt("RAR file size is invalid")
    val splitAfter = (flags & SplitAfter) != 0
    if unpacked < 0 && !(unpacked == -1 && splitAfter) then throw RarException.corrupt("RAR file size is invalid")
    val rawName = fields.bytes(nameSize)
    val salt    = if (flags & Salt) != 0 then fields.bytes(8) else new Array[Byte](0)
    val ext     = Option.when((flags & ExtTime) != 0 && (flags & FileComment) == 0)(fields.bytes(fields.left))

    val unicode = if (flags & Unicode) != 0 then unicodeName(rawName) else None
    val unix    = host >= HostUnix && host <= HostBeOs
    val directory = (flags & DirectoryMask) == DirectoryMask || (version < 20 && (attributes & 0x10) != 0)
    val codec =
      if method == 0x30 then Codec.Stored
      else if version == 15 then Codec.V15
      else if version == 20 || version == 26 then Codec.V20
      else if version == 29 || version == 36 then Codec.V29
      else Codec.Unknown(s"RAR compression version $version")
    val encryption = Option.when((flags & Password) != 0) {
      if version < 15 then Encryption.Rar13
      else if version < 20 then Encryption.Rar15
      else if version < 29 then Encryption.Rar20
      else Encryption.Rar30(salt)
    }
    val record = FileRecord(
      name = unicode.getOrElse(Headers.legacyName(rawName)).replace('\\', '/'),
      directory = directory,
      size = unpacked,
      modified = Headers.dosTime(time).map(refine(_, ext)),
      codec = codec,
      // RAR 1.5 marks only the archive.
      solid = archiveSolid && (version < 20 || (flags & Solid) != 0),
      encryption = encryption,
      expected = Expected.Crc(crc),
      splitBefore = (flags & SplitBefore) != 0,
      splitAfter = splitAfter,
      data = file.fragment(block.dataStart, packed),
      dosAttributes = if unix then 0 else attributes,
      unixMode = Option.when(unix)(attributes & 0xffff),
      unixLink = unix && !directory && (attributes & 0xf000) == 0xa000
    )
    (record, packed)

  /** Adds what the extended times say on top of the two seconds resolution of DOS. */
  private def refine(time: Instant, ext: Option[Array[Byte]]): Instant =
    ext.filter(_.length >= 2).map { bytes =>
      val mode  = u16(bytes, 0) >> 12
      val count = mode & 3
      if (mode & 8) == 0 || bytes.length < 2 + count then time
      else
        val ticks = (0 until count).foldLeft(0)((t, i) => (bytes(2 + i) & 0xff) << 16 | t >> 8)
        time.plusSeconds(if (mode & 4) != 0 then 1 else 0).plusNanos(ticks * 100L)
    }.getOrElse(time)

  /** Decodes a name field with a Unicode part: the name in some code page, a zero, and UTF-16 units
    * given by their difference to it. `None` if the Unicode part is damaged.
    */
  private[rar] def unicodeName(raw: Array[Byte]): Option[String] =
    val zero = raw.indexOf(0.toByte)
    if zero < 0 then Headers.utf8(raw).filter(_.nonEmpty)
    else if zero + 1 >= raw.length then None
    else
      val high     = (raw(zero + 1) & 0xff) << 8
      val in       = new Fields(raw, zero + 2, raw.length)
      val name     = new java.lang.StringBuilder
      var modes    = 0
      var modeBits = 0
      try
        while in.left > 0 do
          if modeBits == 0 then
            modes = in.u8()
            modeBits = 8
          modeBits -= 2
          (modes >> modeBits) & 3 match
            case 0 => name.append(in.u8().toChar)
            case 1 => name.append((high | in.u8()).toChar)
            case 2 => name.append(in.u16().toChar)
            case _ =>
              val length     = in.u8()
              val shifted    = (length & 0x80) != 0
              val correction = if shifted then in.u8() else 0
              var left       = (length & 0x7f) + 2
              while left > 0 do
                if name.length >= zero then throw RarException.corrupt("RAR file name is damaged")
                val low = (raw(name.length) + correction) & 0xff
                name.append((if shifted then high | low else low).toChar)
                left -= 1
        val text = name.toString
        val sane = text.nonEmpty && zero <= 3 * text.length && text.forall(_ >= ' ') &&
          StandardCharsets.UTF_16LE.newEncoder().canEncode(text)
        Option.when(sane)(text)
      catch case _: RarException => None
