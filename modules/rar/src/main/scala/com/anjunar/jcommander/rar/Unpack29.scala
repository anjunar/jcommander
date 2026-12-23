/* Ported from rars (https://github.com/bitplane/rars), codec/rar29.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.io.{InputStream, OutputStream}
import scala.collection.mutable

/** RAR 2.9 decompression, used by RAR 3 and 4: blocks of LZ77 with Huffman codes or of PPMd, and
  * filters.
  *
  * Filters come as programs for a virtual machine. RAR only ever wrote six of them, which
  * [[StandardFilter]] recognizes; other programs are refused rather than run.
  */
private[rar] final class Unpack29 extends Unpacker:
  import LzSlots.*
  import Unpack29.*

  private val stage  = new FilterStage
  private val window = new Window(stage)

  private var bits            = BitReader.of(new Array[Byte](0), 0)
  private var levels          = new Array[Byte](TableCount)
  private var main            = Empty
  private var offsets         = Empty
  private var lowOffsets      = Empty
  private var lengths         = Empty
  private var lastLowOffset   = 0
  private var lowOffsetRepeat = 0

  private val oldOffsets = Array.fill(4)(UnsetOffset)
  private var lastOffset = 0L
  private var lastLength = 0

  private val ppmd       = new Ppmd7(() => bits)
  private var ppmdEscape = InitialEscape
  private var ppmdBlock  = false

  /** Whether the tables or the model of the current block are read. */
  private var inBlock = false

  /** Whether the end marker of the entry was met. */
  private var ended = false

  private val programs    = mutable.ArrayBuffer.empty[Program]
  private var lastProgram = 0

  private def reset(): Unit =
    window.reset()
    levels = new Array[Byte](TableCount)
    main = Empty
    offsets = Empty
    lowOffsets = Empty
    lengths = Empty
    lastLowOffset = 0
    lowOffsetRepeat = 0
    java.util.Arrays.fill(oldOffsets, UnsetOffset)
    lastOffset = 0
    lastLength = 0
    ppmd.reset()
    ppmdEscape = InitialEscape
    ppmdBlock = false
    inBlock = false
    programs.clear()
    lastProgram = 0

  override def unpack(packed: InputStream, size: Long, solid: Boolean, out: OutputStream): Unit =
    if !solid then reset()
    bits = BitReader.streaming(packed)
    ended = false
    window.startEntry(MaxOffset)
    stage.start(out, size)
    val limit = if size < 0 then Long.MaxValue else size
    try
      // Even an empty entry of a solid archive has a block.
      if limit == 0 && !inBlock && !bits.atEnd then readTables()
      while !ended && window.written < limit do
        if !inBlock then readTables()
        if ppmdBlock then decodePpmdBlock(limit) else decodeLzBlock(limit)
      if !ended then finishEntry()
    finally window.flush()
    stage.finish()

  /** Reads on to the end marker, which decides what the next solid entry starts from. */
  private def finishEntry(): Unit =
    try
      while !ended && inBlock && !restIsZero() do
        val before = window.written
        // One symbol at a time: more output means the entry goes on past its size.
        if ppmdBlock then decodePpmdSymbol() else decodeLzSymbol()
        if window.written != before then return
        if !ended && !inBlock then readTables()
    // This concerns the next entry only, so this one does not fail with it.
    catch case _: RarException => ()

  private def restIsZero(): Boolean =
    !ppmdBlock && bits.available < 64 && {
      val at = bits.available
      (0 until at).forall(i => bits.peekAt(i) == 0)
    }

  private def readTables(): Unit =
    bits.alignToByte()
    if bits.peek(1) != 0 then
      val escape = ppmd.start(bits.read(8))
      if escape >= 0 then ppmdEscape = escape
      ppmdBlock = true
    else
      bits.skip(1)
      ppmdBlock = false
      val keep = bits.readBit() != 0
      lastLowOffset = 0
      lowOffsetRepeat = 0
      if !keep then java.util.Arrays.fill(levels, 0.toByte)
      readLevels()
      main = Huffman(levels, 0, MainCount, "2.9 main")
      offsets = Huffman(levels, MainCount, OffsetCount, "2.9 offset")
      lowOffsets = Huffman(levels, MainCount + OffsetCount, LowOffsetCount, "2.9 low offset")
      lengths = Huffman(levels, MainCount + OffsetCount + LowOffsetCount, LengthCount, "2.9 length")
    inBlock = true

  private def readLevels(): Unit =
    val preLengths = new Array[Byte](PreCount)
    var i          = 0
    while i < PreCount do
      val length = bits.read(4)
      val zeros  = if length == 15 then bits.read(4) else 0
      if zeros > 0 then i += zeros + 2
      else
        preLengths(i) = length.toByte
        i += 1
    val pre   = Huffman(preLengths, 0, PreCount, "2.9 level")
    val fresh = new Array[Byte](TableCount)
    i = 0
    while i < TableCount do
      val symbol = pre.decode(bits)
      if symbol < 16 then
        fresh(i) = ((levels(i) + symbol) & 15).toByte
        i += 1
      else
        val count = if (symbol & 1) == 0 then 3 + bits.read(3) else 11 + bits.read(7)
        val until = math.min(TableCount, i + count)
        if symbol < 18 then
          if i == 0 then throw RarException.corrupt("RAR 2.9 table repeats a missing length")
          java.util.Arrays.fill(fresh, i, until, fresh(i - 1))
        i = until
    levels = fresh

  // --- LZ blocks ------------------------------------------------------------------------------

  private def decodeLzBlock(limit: Long): Unit =
    while inBlock && !ended && window.written < limit do decodeLzSymbol()

  private def decodeLzSymbol(): Unit =
    val symbol = main.decode(bits)
    if symbol < 256 then window.put(symbol)
    else if symbol >= 271 then
      var length = readLength(symbol - 271) + 3
      val offset = readOffset()
      if offset >= 0x2000 then length += 1
      if offset >= 0x40000 then length += 1
      pushAndCopy(offset, length)
    else if symbol >= 263 then
      val slot = symbol - 263
      pushAndCopy(ShortBases(slot) + 1 + bits.read(ShortBits(slot)), 2)
    else if symbol >= 259 then
      val index  = symbol - 259
      val offset = oldOffsets(index)
      val length = readLength(lengths.decode(bits)) + 2
      System.arraycopy(oldOffsets, 0, oldOffsets, 1, index)
      oldOffsets(0) = offset
      copy(offset, length)
    else if symbol == 258 then { if lastLength != 0 then window.copy(lastOffset, lastLength) }
    else if symbol == 257 then readFilter(() => bits.read(8))
    else if bits.readBit() != 0 then inBlock = false // more of this entry, with new tables
    else
      ended = true
      inBlock = bits.readBit() == 0

  private def pushAndCopy(offset: Long, length: Int): Unit =
    System.arraycopy(oldOffsets, 0, oldOffsets, 1, 3)
    oldOffsets(0) = offset
    copy(offset, length)

  private def copy(offset: Long, length: Int): Unit =
    lastOffset = offset
    lastLength = length
    window.copy(offset, length)

  private def readLength(slot: Int): Int = LengthBases(slot) + bits.read(LengthBits(slot))

  private def readOffset(): Int =
    val slot   = offsets.decode(bits)
    val extra  = OffsetBits(slot)
    var offset = OffsetBases(slot) + 1
    if slot <= 9 then offset + bits.read(extra)
    else
      if extra > 4 then offset += bits.read(extra - 4) << 4
      if lowOffsetRepeat > 0 then lowOffsetRepeat -= 1
      else
        val low = lowOffsets.decode(bits)
        if low == 16 then lowOffsetRepeat = 15 else lastLowOffset = low
      offset + lastLowOffset

  // --- PPMd blocks ----------------------------------------------------------------------------

  private def decodePpmdBlock(limit: Long): Unit =
    while inBlock && !ended && window.written < limit do decodePpmdSymbol()

  private def ppmdByte(): Int =
    val byte = ppmd.decode()
    if byte < 0 then throw RarException.corrupt("RAR PPMd data is damaged")
    byte

  private def decodePpmdSymbol(): Unit =
    val symbol = ppmdByte()
    if symbol != ppmdEscape then window.put(symbol)
    else
      ppmdByte() match
        case 0 => inBlock = false
        case 1 => window.put(ppmdEscape)
        case 2 =>
          inBlock = false
          ended = true
        case 3 => readFilter(() => ppmdByte())
        case 4 =>
          val offset = ppmdByte() << 16 | ppmdByte() << 8 | ppmdByte()
          window.copy(offset + 2, ppmdByte() + 32)
        case 5 => window.copy(1, ppmdByte() + 4)
        case _ => throw RarException.corrupt("RAR PPMd command is unknown")

  // --- filters --------------------------------------------------------------------------------

  private def readFilter(next: () => Int): Unit =
    val flags = next()
    val length = (flags & 7) + 1 match
      case 7 => next() + 7
      case 8 => next() << 8 | next()
      case n => n
    val record = BitReader.buffer(length)
    var i      = 0
    while i < length do
      record(i) = next().toByte
      i += 1
    addFilter(flags, BitReader.of(record, length))

  private def addFilter(flags: Int, record: BitReader): Unit =
    val index =
      if (flags & 0x80) == 0 then lastProgram
      else
        val number = readNumber(record)
        if number == 0 then
          stage.clear()
          programs.clear()
          0
        else number - 1
    if index < 0 || index > programs.length || index > MaxPrograms then
      throw RarException.corrupt("RAR 2.9 filter program is missing")
    lastProgram = index
    val known = index < programs.length

    val start = window.written + (readNumber(record) & 0xffffffffL) + (if (flags & 0x40) != 0 then 258 else 0)
    val size =
      if (flags & 0x20) != 0 then readNumber(record)
      else if known then programs(index).blockSize
      else 0
    if size < 0 || size > MaxBlockSize then throw RarException.corrupt("RAR 2.9 filter block is too large")

    val registers = new Array[Int](7)
    if (flags & 0x10) != 0 then
      val mask = record.read(7)
      (0 until 7).foreach(r => if (mask & (1 << r)) != 0 then registers(r) = readNumber(record))

    if known then programs(index).blockSize = size
    else
      val codeSize = readNumber(record)
      if codeSize <= 0 || codeSize >= 0x10000 then throw RarException.corrupt("RAR 2.9 filter program is too large")
      val code   = Array.fill(codeSize)(record.read(8).toByte)
      val filter = StandardFilter.recognize(code)
      programs += new Program(filter, size)
    // Fixed data for the program may follow, which the standard ones do not use.

    val offset = (start & 0xffffffffL).toInt
    val filter = programs(index).filter
    stage.addIfInside(PendingFilter(start, size, (data, from) => filter.undo(data, from, size, offset, registers)))

  private def readNumber(record: BitReader): Int =
    record.read(2) match
      case 0 => record.read(4)
      case 1 =>
        val high = record.read(8)
        if high >= 16 then high else 0xffffff00 | high << 4 | record.read(4)
      case 2 => record.read(16)
      case _ => record.read(32)

private[rar] object Unpack29:
  private val MainCount      = 299
  private val OffsetCount    = 60
  private val LowOffsetCount = 17
  private val PreCount       = 20
  private val TableCount     = MainCount + OffsetCount + LowOffsetCount + LzSlots.LengthCount
  private val MaxOffset      = 0x400000L
  private val InitialEscape  = 2
  private val MaxPrograms    = 8192
  private val MaxBlockSize   = 0x40000

  private val Empty = Huffman(new Array[Byte](1), 0, 1, "2.9")

  private final class Program(val filter: StandardFilter, var blockSize: Int)
