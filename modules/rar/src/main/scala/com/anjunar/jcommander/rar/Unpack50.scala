/* Ported from rars (https://github.com/bitplane/rars), codec/rar50.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.io.{InputStream, OutputStream}

/** RAR 5 and RAR 7 decompression. RAR 7 (`version` 1) only has more distance slots. */
private[rar] final class Unpack50 extends Unpacker:
  import Unpack50.*

  private val stage      = new FilterStage
  private val window     = new Window(stage)
  private val reps       = new Array[Long](4)
  private var lastLength = 0
  private var tables     = Option.empty[Tables]

  /** Set before each entry from its header. */
  var version: Int     = 0
  var dictionary: Long = 0x400000

  override def unpack(packed: InputStream, size: Long, solid: Boolean, out: OutputStream): Unit =
    if !solid then
      window.reset()
      java.util.Arrays.fill(reps, 0L)
      lastLength = 0
      tables = None
    window.startEntry(dictionary)
    stage.start(out, size)
    try
      val limit = if size < 0 then Long.MaxValue else size
      var last  = false
      while !last do
        // Blocks after the declared size can only set the tables of the next solid entry.
        val past  = window.written >= limit
        val block = if past then readBlockPastSize(packed) else Some(readBlock(packed))
        block match
          case None => last = true
          case Some(b) =>
            if b.hasTables then tables = Some(readTables(b.bits))
            val t = tables.getOrElse(throw RarException.corrupt("RAR 5 block reuses missing tables"))
            if !past then decode(b, t, limit)
            if window.written >= limit then checkRest(b, t)
            last = b.isLast
    finally window.flush()
    stage.finish()

  private def decode(block: Block, tables: Tables, limit: Long): Unit =
    val bits = block.bits
    val end  = block.bitCount
    while bits.position < end && window.written < limit do
      val symbol = tables.main.decode(bits)
      if symbol < 256 then window.put(symbol)
      else if symbol >= 262 then
        var length   = readLength(bits, symbol - 262)
        val distance = readDistance(bits, tables)
        if distance > 0x100 then length += 1
        if distance > 0x2000 then length += 1
        if distance > 0x40000 then length += 1
        reps(3) = reps(2)
        reps(2) = reps(1)
        reps(1) = reps(0)
        reps(0) = distance
        lastLength = length
        window.copy(distance, length)
      else if symbol == 256 then stage.add(readFilter(bits).at(window.written))
      else if symbol == 257 then
        if lastLength != 0 then window.copy(reps(0), lastLength)
      else
        val index    = symbol - 258
        val distance = reps(index)
        if distance == 0 then throw RarException.corrupt("RAR 5 repeat distance is not initialized")
        val length = readLength(bits, tables.length.decode(bits))
        var i      = index
        while i > 0 do
          reps(i) = reps(i - 1)
          i -= 1
        reps(0) = distance
        lastLength = length
        window.copy(distance, length)

  private def readTables(bits: BitReader): Tables =
    val levels = new Array[Byte](LevelCodes)
    var i      = 0
    while i < LevelCodes do
      val length = bits.read(4)
      if length == 15 then
        val zeros = bits.read(4)
        if zeros == 0 then
          levels(i) = 15
          i += 1
        else i += zeros + 2
      else
        levels(i) = length.toByte
        i += 1
    val level     = Huffman(levels, 0, LevelCodes, "5 level")
    val distances = if version == 0 then DistanceCodes50 else DistanceCodes70
    val total     = MainCodes + distances + AlignCodes + LengthCodes
    val lengths   = new Array[Byte](total)
    i = 0
    while i < total do
      val symbol = level.decode(bits)
      if symbol < 16 then
        lengths(i) = symbol.toByte
        i += 1
      else
        val count = if (symbol & 1) == 0 then 3 + bits.read(3) else 11 + bits.read(7)
        val until = math.min(total, i + count)
        if symbol < 18 then
          if i == 0 then throw RarException.corrupt("RAR 5 table repeats a missing length")
          java.util.Arrays.fill(lengths, i, until, lengths(i - 1))
        i = until
    val alignAt  = MainCodes + distances
    val lengthAt = alignAt + AlignCodes
    Tables(
      main = Huffman(lengths, 0, MainCodes, "5 main"),
      distance = Huffman(lengths, MainCodes, distances, "5 distance"),
      align = Huffman(lengths, alignAt, AlignCodes, "5 align"),
      length = Huffman(lengths, lengthAt, LengthCodes, "5 length"),
      // Equal lengths mean the low distance bits are stored as they are.
      aligned = (alignAt until lengthAt).exists(j => lengths(j) != 0 && lengths(j) != 4)
    )

private[rar] object Unpack50:
  private val LevelCodes      = 20
  private val MainCodes       = 306
  private val DistanceCodes50 = 64
  private val DistanceCodes70 = 80
  private val AlignCodes      = 16
  private val LengthCodes     = 44

  private final case class Tables(main: Huffman, distance: Huffman, align: Huffman, length: Huffman, aligned: Boolean)

  private final class Block(val bits: BitReader, val bitCount: Int, val hasTables: Boolean, val isLast: Boolean)

  private def readBlock(in: InputStream): Block =
    val flags    = readByte(in)
    val checksum = readByte(in)
    val count    = ((flags >> 3) & 3) + 1
    if count == 4 then throw RarException.corrupt("RAR 5 block size length is invalid")
    var size = 0
    var sum  = checksum ^ flags
    var i    = 0
    while i < count do
      val byte = readByte(in)
      sum ^= byte
      size |= byte << (i * 8)
      i += 1
    if sum != 0x5a then throw RarException.corrupt("RAR 5 block header checksum mismatch")
    val payload = BitReader.buffer(size)
    if in.readNBytes(payload, 0, size) < size then throw RarException.endOfData()
    val bitCount = if size == 0 then 0 else (size - 1) * 8 + (flags & 7) + 1
    new Block(BitReader.of(payload, size), bitCount, (flags & 0x80) != 0, (flags & 0x40) != 0)

  private def readByte(in: InputStream): Int =
    val byte = in.read()
    if byte < 0 then throw RarException.endOfData()
    byte

  /** Past the declared size, junk or the end of the data ends the entry. */
  private def readBlockPastSize(in: InputStream): Option[Block] =
    try Some(readBlock(in))
    catch case e: RarException if e.problem == RarProblem.Corrupt || e.problem == RarProblem.Truncated => None

  /** Past the declared size, a block may hold only filter records and the zero bits that pad it. */
  private def checkRest(block: Block, tables: Tables): Unit =
    val bits    = block.bits
    val payload = block.bitCount
    var start   = bits.position
    var more    = true
    while more do
      more =
        try
          val whole = tables.main.decode(bits) == 256 && { readFilter(bits); bits.position <= payload }
          if whole then start = bits.position
          whole
        catch case _: RarException => false
    bits.moveTo(start)
    while bits.position < payload do
      if bits.read(math.min(32, payload - bits.position)) != 0 then
        throw RarException.corrupt("RAR 5 data continues past the size of the entry")

  private def readLength(bits: BitReader, slot: Int): Int =
    if slot < 8 then slot + 2
    else
      val count = (slot >> 2) - 1
      ((4 | (slot & 3)) << count | bits.read(count)) + 2

  private def readDistance(bits: BitReader, tables: Tables): Long =
    val slot = tables.distance.decode(bits)
    if slot < 4 then slot + 1
    else
      val count = (slot - 2) >> 1
      val extra =
        if count >= 4 && tables.aligned then
          val high = bits.readLong(count - 4)
          (high << 4) | tables.align.decode(bits)
        else bits.readLong(count)
      ((2L | (slot & 1)) << count | extra) + 1

  private final case class FilterRecord(offset: Long, length: Long, kind: Int, channels: Int):
    def at(position: Long): PendingFilter =
      if length > Int.MaxValue then throw RarException.corrupt("RAR filter range is too large")
      val start = position + offset
      val count = length.toInt
      val base  = start.toInt
      PendingFilter(
        start,
        count,
        kind match
          case 0 => (data, from) => Filters.delta(data, from, count, channels)
          case 1 => (data, from) => Filters.x86(data, from, count, base, jumps = false, wrapped = true)
          case 2 => (data, from) => Filters.x86(data, from, count, base, jumps = true, wrapped = true)
          case 3 => (data, from) => Filters.arm(data, from, count, base)
          case _ => throw RarException.unsupported("RAR 5 filter type is unknown")
      )

  private def readFilter(bits: BitReader): FilterRecord =
    val offset = readFilterNumber(bits)
    val length = readFilterNumber(bits)
    val kind   = bits.read(3)
    FilterRecord(offset, length, kind, if kind == 0 then bits.read(5) + 1 else 0)

  private def readFilterNumber(bits: BitReader): Long =
    val count = bits.read(2) + 1
    var value = 0L
    var i     = 0
    while i < count do
      value |= bits.read(8).toLong << (i * 8)
      i += 1
    value
