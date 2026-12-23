/* Ported from rars (https://github.com/bitplane/rars), codec/rar13.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.io.{InputStream, OutputStream}

/** RAR 1.3, 1.4 and 1.5 decompression: LZ77 with fixed Huffman codes over alphabets that adapt by
  * moving symbols to the front.
  */
private[rar] final class Unpack15 extends Unpacker:
  import Unpack15.*

  private val stage  = new FilterStage
  private val window = new Window(stage)
  private var bits   = BitReader.of(new Array[Byte](0), 0)

  // Symbols in order of use; the low byte is a rank for charSet, charSetB and charSetC.
  private val charSet  = new Array[Int](256)
  private val charSetA = new Array[Int](256)
  private val charSetB = new Array[Int](256)
  private val charSetC = new Array[Int](256)
  private val places   = new Array[Int](256)
  private val placesB  = new Array[Int](256)
  private val placesC  = new Array[Int](256)

  private var averagePlace  = 0
  private var averagePlaceB = 0
  private var averageLen1   = 0
  private var averageLen2   = 0
  private var averageLen3   = 0
  private var literalRun    = 0
  private var buf60         = 0
  private var maxDist3      = 0
  private var huffWeight    = 0
  private var lzWeight      = 0
  private val oldDistances  = new Array[Long](4)
  private var oldIndex      = 0
  private var lastDistance  = 0L
  private var lastLength    = 0

  private var flags          = 0
  private var flagCount      = 0
  private var staticMode     = false
  private var repeatedLength = 0

  private def reset(): Unit =
    window.reset()
    averagePlace = 0x3500
    averagePlaceB = 0
    averageLen1 = 0
    averageLen2 = 0
    averageLen3 = 0
    literalRun = 0
    buf60 = 0
    maxDist3 = 0x2001
    huffWeight = 0x80
    lzWeight = 0x80
    java.util.Arrays.fill(oldDistances, UnsetDistance)
    oldIndex = 0
    lastDistance = UnsetDistance
    lastLength = 0
    var i = 0
    while i < 256 do
      charSet(i) = i << 8
      charSetA(i) = i
      charSetB(i) = i << 8
      charSetC(i) = (-i & 0xff) << 8
      i += 1
    java.util.Arrays.fill(places, 0)
    java.util.Arrays.fill(placesB, 0)
    java.util.Arrays.fill(placesC, 0)
    renumber(charSetB, placesB)

  reset()

  override def unpack(packed: InputStream, size: Long, solid: Boolean, out: OutputStream): Unit =
    if !solid then reset()
    bits = BitReader.streaming(packed)
    window.startEntry(WindowSize)
    stage.start(out, size)
    flags = 0
    flagCount = -2
    staticMode = false
    repeatedLength = 0
    val limit = if size < 0 then Long.MaxValue else size
    try
      while window.written < limit do
        step()
        if bits.overrun then throw RarException.endOfData()
    finally window.flush()
    stage.finish()

  private def nextFlag(): Boolean =
    flagCount -= 1
    if flagCount < 0 then
      readFlags()
      flagCount = 7
    val flag = (flags & 0x80) != 0
    flags = (flags << 1) & 0xff
    flag

  private def step(): Unit =
    if flagCount == -2 then
      readFlags()
      flagCount = 8
    if staticMode then literal()
    else if nextFlag() then { if lzWeight > huffWeight then longMatch() else literal() }
    else if nextFlag() then { if lzWeight > huffWeight then literal() else longMatch() }
    else shortMatch()

  private def shortMatch(): Unit =
    literalRun = 0
    var field = bits.peek(16)
    if repeatedLength == 2 then
      bits.advance(1)
      if field >= 0x8000 then
        window.copy(lastDistance, lastLength)
        return
      field = (field << 1) & 0xffff
      repeatedLength = 0

    val firstCodes = averageLen1 < 37
    val codes      = if firstCodes then ShortCodes1 else ShortCodes2
    val variable   = if firstCodes then 1 else 3
    val byte       = field >> 8
    var code       = 0
    var width      = 0
    var found      = false
    while !found do
      width = if code == variable then buf60 + 3 else (if firstCodes then ShortLengths1 else ShortLengths2)(code)
      found = ((byte ^ codes(code)) & ~(0xff >> width) & 0xff) == 0
      if !found then code += 1
    bits.advance(width)

    if code < 9 then
      repeatedLength = 0
      averageLen1 += code
      averageLen1 -= averageLen1 >> 4
      val place = readNumber(5, DecHf2, PosHf2) & 0xff
      val entry = charSetA(place)
      if place > 0 then
        charSetA(place) = charSetA(place - 1)
        charSetA(place - 1) = entry
      remember(entry + 1, code + 2)
      window.copy(lastDistance, lastLength)
    else if code == 9 then
      repeatedLength += 1
      window.copy(lastDistance, lastLength)
    else if code == 14 then
      repeatedLength = 0
      lastLength = readNumber(3, DecL2, PosL2) + 5
      lastDistance = (bits.peek(16) >> 1) | 0x8000
      bits.advance(15)
      window.copy(lastDistance, lastLength)
    else
      repeatedLength = 0
      val distance = oldDistances((oldIndex - (code - 9)) & 3)
      var length   = readNumber(2, DecL1, PosL1) + 2
      if length == 0x101 && code == 10 then buf60 ^= 1
      else
        if distance > 256 then length += 1
        if distance >= maxDist3 then length += 1
        remember(distance, length)
        window.copy(distance, length)

  private def longMatch(): Unit =
    literalRun = 0
    lzWeight += 16
    if lzWeight > 0xff then
      lzWeight = 0x90
      huffWeight >>= 1
    val oldLen2 = averageLen2
    var length =
      if averageLen2 >= 122 then readNumber(3, DecL2, PosL2)
      else if averageLen2 >= 64 then readNumber(2, DecL1, PosL1)
      else
        val field = bits.peek(16)
        if field < 0x100 then
          bits.advance(16)
          field
        else
          val zeros = Integer.numberOfLeadingZeros(field) - 16
          bits.advance(zeros + 1)
          zeros
    averageLen2 += length
    averageLen2 -= averageLen2 >> 5

    val place =
      if averagePlaceB > 0x28ff then readNumber(5, DecHf2, PosHf2)
      else if averagePlaceB > 0x06ff then readNumber(5, DecHf1, PosHf1)
      else readNumber(4, DecHf0, PosHf0)
    averagePlaceB += place
    averagePlaceB -= averagePlaceB >> 8

    val high     = moveForward(charSetB, placesB, place & 0xff, 0xff)
    val distance = (((high + 1) & 0xff00) | (bits.peek(16) >> 8)) >> 1
    bits.advance(7)

    val oldLen3 = averageLen3
    if length != 1 && length != 4 then
      if length == 0 && distance <= maxDist3 then
        averageLen3 += 1
        averageLen3 -= averageLen3 >> 8
      else if averageLen3 > 0 then averageLen3 -= 1
    length += 3
    if distance >= maxDist3 then length += 1
    if distance <= 256 then length += 8
    maxDist3 = if oldLen3 > 0xb0 || (averagePlace >= 0x2a00 && oldLen2 < 0x40) then 0x7f00 else 0x2001
    remember(distance, length)
    window.copy(distance, length)

  private def literal(): Unit =
    val field = bits.peek(16)
    var place =
      (if averagePlace > 0x75ff then readNumber(8, DecHf4, PosHf4)
       else if averagePlace > 0x5dff then readNumber(6, DecHf3, PosHf3)
       else if averagePlace > 0x35ff then readNumber(5, DecHf2, PosHf2)
       else if averagePlace > 0x0dff then readNumber(5, DecHf1, PosHf1)
       else readNumber(4, DecHf0, PosHf0)) & 0xff

    if staticMode then
      if place == 0 && field > 0x0fff then place = 0x100
      if place == 0 then
        val next = bits.peek(16)
        bits.advance(1)
        if (next & 0x8000) != 0 then
          literalRun = 0
          staticMode = false
        else
          val length = if (next & 0x4000) != 0 then 4 else 3
          bits.advance(1)
          val high     = readNumber(5, DecHf2, PosHf2)
          val distance = (high << 5) | (bits.peek(16) >> 11)
          bits.advance(5)
          window.copy(distance, length)
        return
      place -= 1
    else
      if literalRun >= 16 && flagCount == 0 then staticMode = true
      literalRun += 1

    averagePlace += place
    averagePlace -= averagePlace >> 8
    huffWeight += 16
    if huffWeight > 0xff then
      huffWeight = 0x90
      lzWeight >>= 1
    window.put(charSet(place) >> 8)
    moveForward(charSet, places, place, 0xa1)

  private def readFlags(): Unit =
    val place = readNumber(5, DecHf2, PosHf2)
    if place < 256 then flags = moveForward(charSetC, placesC, place, 0xff) >> 8

  /** Moves the symbol at `place` to the front of the symbols of its rank and raises its rank. When
    * the rank would pass `maxRank`, all are ranked anew first.
    *
    * @return the entry before its rank was raised
    */
  private def moveForward(set: Array[Int], places: Array[Int], place: Int, maxRank: Int): Int =
    var entry    = 0
    var newPlace = 0
    var done     = false
    while !done do
      entry = set(place)
      val rank = entry & 0xff
      newPlace = places(rank)
      places(rank) = (newPlace + 1) & 0xff
      val next = (entry + 1) & 0xff
      // A rank of 0xff wraps around.
      if (if maxRank == 0xff then next == 0 else next > maxRank) then renumber(set, places)
      else done = true
    set(place) = set(newPlace)
    set(newPlace) = (entry + 1) & 0xffff
    entry

  private def renumber(set: Array[Int], places: Array[Int]): Unit =
    var i = 0
    while i < 256 do
      set(i) = (set(i) & ~0xff) | (7 - (i >> 5))
      i += 1
    java.util.Arrays.fill(places, 0)
    var rank = 0
    while rank <= 6 do
      places(rank) = (7 - rank) * 32
      rank += 1

  private def readNumber(start: Int, limits: Array[Int], positions: Array[Int]): Int =
    val field = bits.peek(16) & 0xfff0
    var i     = 0
    while limits(i) <= field do i += 1
    val width = start + i
    bits.advance(width)
    ((field - (if i > 0 then limits(i - 1) else 0)) >> (16 - width)) + positions(width)

  private def remember(distance: Long, length: Int): Unit =
    oldDistances(oldIndex) = distance
    oldIndex = (oldIndex + 1) & 3
    lastLength = length
    lastDistance = distance

private[rar] object Unpack15:
  private val WindowSize = 0x10000L

  /** A distance that was never set. */
  private val UnsetDistance = 0xffffffffL

  private val DecL1 = Array(0x8000, 0xa000, 0xc000, 0xd000, 0xe000, 0xea00, 0xee00, 0xf000, 0xf200, 0xf200, 0xffff)
  private val PosL1 = Array(0, 0, 0, 2, 3, 5, 7, 11, 16, 20, 24, 32, 32)
  private val DecL2 = Array(0xa000, 0xc000, 0xd000, 0xe000, 0xea00, 0xee00, 0xf000, 0xf200, 0xf240, 0xffff)
  private val PosL2 = Array(0, 0, 0, 0, 5, 7, 9, 13, 18, 22, 26, 34, 36)

  private val DecHf0 = Array(0x8000, 0xc000, 0xe000, 0xf200, 0xf200, 0xf200, 0xf200, 0xf200, 0xffff)
  private val PosHf0 = Array(0, 0, 0, 0, 0, 8, 16, 24, 33, 33, 33, 33, 33)
  private val DecHf1 = Array(0x2000, 0xc000, 0xe000, 0xf000, 0xf200, 0xf200, 0xf7e0, 0xffff)
  private val PosHf1 = Array(0, 0, 0, 0, 0, 0, 4, 44, 60, 76, 80, 80, 127)
  private val DecHf2 = Array(0x1000, 0x2400, 0x8000, 0xc000, 0xfa00, 0xffff, 0xffff, 0xffff)
  private val PosHf2 = Array(0, 0, 0, 0, 0, 0, 2, 7, 53, 117, 233, 0, 0)
  private val DecHf3 = Array(0x0800, 0x2400, 0xee00, 0xfe80, 0xffff, 0xffff, 0xffff)
  private val PosHf3 = Array(0, 0, 0, 0, 0, 0, 0, 2, 16, 218, 251, 0, 0)
  private val DecHf4 = Array(0xff00, 0xffff, 0xffff, 0xffff, 0xffff, 0xffff)
  private val PosHf4 = Array(0, 0, 0, 0, 0, 0, 0, 0, 0, 255, 0, 0, 0)

  // Prefix codes for the kind or the length of a short match, and their widths.
  private val ShortLengths1 = Array(1, 3, 4, 4, 5, 6, 7, 8, 8, 4, 4, 5, 6, 6, 4)
  private val ShortCodes1   = Array(0x00, 0xa0, 0xd0, 0xe0, 0xf0, 0xf8, 0xfc, 0xfe, 0xff, 0xc0, 0x80, 0x90, 0x98, 0x9c, 0xb0)
  private val ShortLengths2 = Array(2, 3, 3, 3, 4, 4, 5, 6, 6, 4, 4, 5, 6, 6, 4)
  private val ShortCodes2   = Array(0x00, 0x40, 0x60, 0xa0, 0xd0, 0xe0, 0xf0, 0xf8, 0xfc, 0xc0, 0x80, 0x90, 0x98, 0x9c, 0xb0)
