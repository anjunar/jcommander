/* Ported from rars (https://github.com/bitplane/rars), codec/rar20.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.io.{InputStream, OutputStream}

/** RAR 2.0 decompression: LZ77 with Huffman codes, and an adaptive predictor for audio data. */
private[rar] final class Unpack20 extends Unpacker:
  import LzSlots.*
  import Unpack20.*

  private val stage  = new FilterStage
  private val window = new Window(stage)

  private var bits    = BitReader.of(new Array[Byte](0), 0)
  private val levels  = new Array[Byte](LevelCount)
  private var main    = Empty
  private var offsets = Empty
  private var lengths = Empty

  private var audioBlock     = false
  private val audioTables    = Array.fill(MaxChannels)(Empty)
  private var channels       = 1
  private var currentChannel = 0
  private var audio          = Array.fill(MaxChannels)(new AudioState)
  private var channelDelta   = 0

  private val oldOffsets = Array.fill(4)(UnsetOffset)
  private var lastOffset = 0L
  private var lastLength = 0

  /** Whether the tables of the current block are read. */
  private var inBlock = false

  private def reset(): Unit =
    window.reset()
    java.util.Arrays.fill(levels, 0.toByte)
    java.util.Arrays.fill(oldOffsets, UnsetOffset)
    main = Empty
    offsets = Empty
    lengths = Empty
    audioBlock = false
    audioTables.indices.foreach(audioTables(_) = Empty)
    channels = 1
    currentChannel = 0
    audio = Array.fill(MaxChannels)(new AudioState)
    channelDelta = 0
    lastOffset = 0
    lastLength = 0
    inBlock = false

  override def unpack(packed: InputStream, size: Long, solid: Boolean, out: OutputStream): Unit =
    if !solid then reset()
    bits = BitReader.streaming(packed)
    window.startEntry(MaxOffset)
    stage.start(out, size)
    val limit = if size < 0 then Long.MaxValue else size
    try
      if !inBlock && !bits.atEnd then readTables()
      while window.written < limit do
        if !inBlock then readTables()
        if audioBlock then decodeAudioBlock(limit) else decodeLzBlock(limit)
      readLastTables()
    finally window.flush()
    stage.finish()

  private def readTables(): Unit =
    val flags = bits.peek(16)
    audioBlock = (flags & 0x8000) != 0
    val keep = (flags & 0x4000) != 0
    bits.skip(2)
    val size =
      if audioBlock then
        channels = ((flags >> 12) & 3) + 1
        if currentChannel >= channels then currentChannel = 0
        bits.skip(2)
        AudioCount * channels
      else MainCount + OffsetCount + LengthCount

    val preLengths = Array.fill(PreCount)(bits.read(4).toByte)
    val pre        = Huffman(preLengths, 0, PreCount, "2.0 level")
    val fresh      = new Array[Byte](LevelCount)
    var at         = 0
    while at < size do
      val symbol = pre.decode(bits)
      if symbol < 16 then
        val old = if keep then levels(at).toInt else 0
        fresh(at) = ((old + symbol) & 15).toByte
        at += 1
      else
        val (count, value) = symbol match
          case 16 =>
            if at == 0 then throw RarException.corrupt("RAR 2.0 table repeats a missing length")
            (3 + bits.read(2), fresh(at - 1))
          case 17 => (3 + bits.read(3), 0.toByte)
          case _  => (11 + bits.read(7), 0.toByte)
        val until = math.min(LevelCount, at + count)
        java.util.Arrays.fill(fresh, at, until, value)
        at = until

    if !keep then java.util.Arrays.fill(levels, 0.toByte)
    // Only the lengths that were read change. The lengths of further audio channels stay for the
    // differences of a later block.
    System.arraycopy(fresh, 0, levels, 0, at)
    if audioBlock then
      (0 until channels).foreach(ch => audioTables(ch) = Huffman(levels, ch * AudioCount, AudioCount, "2.0 audio"))
    else
      main = Huffman(levels, 0, MainCount, "2.0 main")
      offsets = Huffman(levels, MainCount, OffsetCount, "2.0 offset")
      lengths = Huffman(levels, MainCount + OffsetCount, LengthCount, "2.0 length")
    inBlock = true

  private def decodeLzBlock(limit: Long): Unit =
    while inBlock && window.written < limit do
      val symbol = main.decode(bits)
      if symbol < 256 then window.put(symbol)
      else if symbol >= 270 then
        var length = readLength(symbol - 270) + 3
        val offset = readOffset()
        if offset >= 0x2000 then length += 1
        if offset >= 0x40000 then length += 1
        copy(offset, length)
      else if symbol == 269 then inBlock = false
      else if symbol >= 261 then
        val slot = symbol - 261
        copy(ShortBases(slot) + 1 + bits.read(ShortBits(slot)), 2)
      else if symbol >= 257 then
        val offset = oldOffsets(symbol - 257)
        var length = readLength(lengths.decode(bits)) + 2
        if offset >= 0x101 then length += 1
        if offset >= 0x2000 then length += 1
        if offset >= 0x40000 then length += 1
        copy(offset, length)
      else if lastLength != 0 then copy(lastOffset, lastLength)

  private def copy(offset: Long, length: Int): Unit =
    System.arraycopy(oldOffsets, 0, oldOffsets, 1, 3)
    oldOffsets(0) = offset
    lastOffset = offset
    lastLength = length
    window.copy(offset, length)

  private def readLength(slot: Int): Int = LengthBases(slot) + bits.read(LengthBits(slot))

  private def readOffset(): Int =
    val slot = offsets.decode(bits)
    OffsetBases(slot) + 1 + bits.read(OffsetBits(slot))

  private def decodeAudioBlock(limit: Long): Unit =
    while inBlock && window.written < limit do
      val symbol = audioTables(currentChannel).decode(bits)
      if symbol == 256 then inBlock = false
      else
        window.put(decodeAudio(symbol))
        currentChannel += 1
        if currentChannel == channels then currentChannel = 0

  private def decodeAudio(delta: Int): Int =
    val s = audio(currentChannel)
    import s.*
    count += 1
    d4 = d3
    d3 = d2
    d2 = lastDelta - d1
    d1 = lastDelta
    val predicted = 8 * lastChar + k(0) * d1 + k(1) * d2 + k(2) * d3 + k(3) * d4 + k(4) * channelDelta
    val byte      = (((predicted >> 3) & 0xff) - delta) & 0xff

    val d = delta.toByte << 3
    dif(0) += math.abs(d)
    dif(1) += math.abs(d - d1)
    dif(2) += math.abs(d + d1)
    dif(3) += math.abs(d - d2)
    dif(4) += math.abs(d + d2)
    dif(5) += math.abs(d - d3)
    dif(6) += math.abs(d + d3)
    dif(7) += math.abs(d - d4)
    dif(8) += math.abs(d + d4)
    dif(9) += math.abs(d - channelDelta)
    dif(10) += math.abs(d + channelDelta)

    channelDelta = (byte - lastChar).toByte
    lastDelta = channelDelta
    lastChar = byte

    if (count & 31) == 0 then
      var best = 0
      var i    = 1
      while i < dif.length do
        if dif(i) < dif(best) then best = i
        i += 1
      java.util.Arrays.fill(dif, 0)
      if best > 0 then
        val factor = (best - 1) >> 1
        if (best & 1) == 1 then { if k(factor) >= -16 then k(factor) -= 1 }
        else if k(factor) < 16 then k(factor) += 1
    byte

  /** An entry may end with the tables that the next solid entry uses. */
  private def readLastTables(): Unit =
    if bits.available >= 5 * 8 then
      val table = if audioBlock then audioTables(currentChannel) else main
      try
        if !table.isEmpty && table.decode(bits) == (if audioBlock then 256 else 269) then
          inBlock = false
          readTables()
      // They concern the next entry only, so this one does not fail with them.
      catch case _: RarException => ()

private[rar] object Unpack20:
  private val MainCount   = 298
  private val OffsetCount = 48
  private val PreCount    = 19
  private val AudioCount  = 257
  private val MaxChannels = 4
  private val LevelCount  = AudioCount * MaxChannels
  private val MaxOffset   = 0x100000L

  private val Empty = Huffman(new Array[Byte](1), 0, 1, "2.0")

  private final class AudioState:
    val k: Array[Int]   = new Array[Int](5)
    val dif: Array[Int] = new Array[Int](11)
    var d1              = 0
    var d2              = 0
    var d3              = 0
    var d4              = 0
    var lastDelta       = 0
    var lastChar        = 0
    var count           = 0
