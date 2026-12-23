/* Ported from rars (https://github.com/bitplane/rars), codec/rar29/standard_filters.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.util.zip.CRC32

/** The filter programs that RAR 3 and 4 contain, recognized by length and checksum. */
private[rar] enum StandardFilter(val length: Int, val crc: Int):
  case E8      extends StandardFilter(53, 0xad576887)
  case E8E9    extends StandardFilter(57, 0x3cd7e57e)
  case Itanium extends StandardFilter(120, 0x3769893f)
  case Delta   extends StandardFilter(29, 0x0e06077d)
  case Rgb     extends StandardFilter(149, 0x1c2c5dc8)
  case Audio   extends StandardFilter(216, 0xbc85e701)

  /** Undoes the filter in place.
    *
    * @param offset    position of the block in the entry
    * @param registers parameters from the filter record
    */
  def undo(data: Array[Byte], from: Int, size: Int, offset: Int, registers: Array[Int]): Unit =
    this match
      case E8      => Filters.x86(data, from, size, offset, jumps = false, wrapped = false)
      case E8E9    => Filters.x86(data, from, size, offset, jumps = true, wrapped = false)
      case Itanium => StandardFilter.itanium(data, from, size, offset)
      case Delta =>
        StandardFilter.check(registers(0) > 0 && registers(0) <= 1024, "delta")
        Filters.delta(data, from, size, registers(0))
      case Rgb =>
        val width = registers(0) - 3
        val red   = registers(1)
        StandardFilter.check(size >= 3 && width > 0 && width % 3 == 0 && width <= size && red >= 0 && red <= 2, "RGB")
        StandardFilter.rgb(data, from, size, width, red)
      case Audio =>
        StandardFilter.check(registers(0) > 0 && registers(0) <= 128, "audio")
        StandardFilter.audio(data, from, size, registers(0))

private[rar] object StandardFilter:
  def recognize(code: Array[Byte]): StandardFilter =
    val crc = new CRC32
    crc.update(code)
    val value = crc.getValue.toInt
    values
      .find(f => f.length == code.length && f.crc == value)
      .getOrElse(throw RarException.unsupported("RAR filter program is not one of the standard ones"))

  private def check(valid: Boolean, name: String): Unit =
    if !valid then throw RarException.corrupt(s"RAR 2.9 $name filter parameters are invalid")

  /** Turns absolute branch targets in Itanium bundles back into relative ones. */
  private def itanium(data: Array[Byte], from: Int, size: Int, offset: Int): Unit =
    var bundle = offset >>> 4
    var pos    = 0
    while pos < size - 21 do
      val slots = (0x334b0000 >>> (data(from + pos) & 0x1e)) & 3
      if slots != 0 then
        var slot = slots + 1
        while slot <= 4 do
          val p = from + pos + slot * 5 - 8
          if (((data(p + 3) & 0xff) >> slot) & 15) == 5 then
            val raw   = (data(p) & 0xff) | (data(p + 1) & 0xff) << 8 | (data(p + 2) & 0xff) << 16 | (data(p + 3) & 0xff) << 24
            val value = ((raw >>> slot) - bundle) & 0xfffff
            val fixed = (raw & ~(0xfffff << slot)) | (value << slot)
            data(p) = fixed.toByte
            data(p + 1) = (fixed >> 8).toByte
            data(p + 2) = (fixed >> 16).toByte
            data(p + 3) = (fixed >> 24).toByte
          slot += 1
      bundle += 1
      pos += 16

  /** 24-bit pictures: each colour is stored on its own, as differences to a prediction from the
    * pixels to the left and above; red and blue as differences to green.
    */
  private def rgb(data: Array[Byte], from: Int, size: Int, width: Int, red: Int): Unit =
    val packed  = java.util.Arrays.copyOfRange(data, from, from + size)
    var source  = 0
    var channel = 0
    while channel < 3 do
      var previous = 0
      var i        = channel
      while i < size do
        val predicted =
          if i >= width + 3 then predict(previous, data(from + i - width) & 0xff, data(from + i - width - 3) & 0xff)
          else previous
        previous = (predicted - packed(source)) & 0xff
        data(from + i) = previous.toByte
        source += 1
        i += 3
      channel += 1
    var i = from + red
    while i < from + size - 2 do
      val green = data(i + 1)
      data(i) = (data(i) + green).toByte
      data(i + 2) = (data(i + 2) + green).toByte
      i += 3

  private def predict(left: Int, above: Int, aboveLeft: Int): Int =
    val value = left + above - aboveLeft
    val a     = math.abs(value - left)
    val b     = math.abs(value - above)
    val c     = math.abs(value - aboveLeft)
    if a <= b && a <= c then left else if b <= c then above else aboveLeft

  /** Sound: each channel is stored on its own, as differences to an adaptive prediction. */
  private def audio(data: Array[Byte], from: Int, size: Int, channels: Int): Unit =
    val packed  = java.util.Arrays.copyOfRange(data, from, from + size)
    val dif     = new Array[Int](7)
    val k       = new Array[Int](3)
    var source  = 0
    var channel = 0
    while channel < channels do
      java.util.Arrays.fill(dif, 0)
      java.util.Arrays.fill(k, 0)
      var previous = 0
      var delta    = 0
      var d1       = 0
      var d2       = 0
      var d3       = 0
      var count    = 0
      var i        = channel
      while i < size do
        d3 = d2
        d2 = delta - d1
        d1 = delta
        val predicted = (8 * previous + k(0) * d1 + k(1) * d2 + k(2) * d3) >> 3
        val encoded   = packed(source).toInt
        source += 1
        val decoded = (predicted - encoded) & 0xff
        data(from + i) = decoded.toByte
        delta = (decoded - previous).toByte
        previous = decoded
        val d = encoded << 3
        dif(0) += math.abs(d)
        dif(1) += math.abs(d - d1)
        dif(2) += math.abs(d + d1)
        dif(3) += math.abs(d - d2)
        dif(4) += math.abs(d + d2)
        dif(5) += math.abs(d - d3)
        dif(6) += math.abs(d + d3)
        if (count & 31) == 0 then
          var best = 0
          var j    = 1
          while j < 7 do
            if dif(j) < dif(best) then best = j
            j += 1
          java.util.Arrays.fill(dif, 0)
          if best > 0 then
            val factor = (best - 1) >> 1
            if (best & 1) == 1 then { if k(factor) >= -16 then k(factor) -= 1 }
            else if k(factor) < 16 then k(factor) += 1
        count += 1
        i += channels
      channel += 1
