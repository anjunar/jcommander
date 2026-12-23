/* Ported from rars (https://github.com/bitplane/rars), codec/bit_reader.rs and codec/packed_window.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.io.InputStream
import java.lang.invoke.{MethodHandles, VarHandle}
import java.nio.ByteOrder

/** Reads bits, most significant first, from a whole buffer or from a stream that refills it.
  *
  * The buffer keeps [[BitReader.Padding]] zero bytes after the input, so that peeking near the end
  * needs no checks; consuming bits past the end fails.
  */
private[rar] final class BitReader private (private var buf: Array[Byte], private var source: InputStream | Null):
  import BitReader.*

  /** Position and end of the input, in bits. */
  private var pos      = 0
  private var limit    = 0
  private var refillAt = 0

  def position: Int = pos

  /** Goes back to an earlier position; only for a reader over a whole buffer. */
  def moveTo(position: Int): Unit = pos = position

  /** Whether all input is consumed, except for less than one byte. */
  def atEnd: Boolean =
    topUp()
    limit - pos < 8

  /** Bits left; for a stream, a lower bound that is exact near its end. */
  def available: Int =
    topUp()
    limit - pos

  private def topUp(): Unit = if pos >= refillAt then refill()

  private def refill(): Unit =
    source match
      case null => refillAt = Int.MaxValue
      case in: InputStream =>
        val from = pos >> 3
        val rest = (limit >> 3) - from
        if rest > 0 then System.arraycopy(buf, from, buf, 0, rest)
        var end = math.max(rest, 0)
        pos &= 7
        val room = buf.length - Padding
        var n    = 0
        while n >= 0 && end < room do
          n = in.read(buf, end, room - end)
          if n > 0 then end += n
        java.util.Arrays.fill(buf, end, end + Padding, 0.toByte)
        limit = end * 8
        if n < 0 then
          source = null
          refillAt = Int.MaxValue
        else refillAt = limit - Margin * 8

  private def word(at: Int): Long = LongView.get(buf, at).asInstanceOf[Long]

  /** The next `count` (0 to 32) bits without consuming them; zeros past the end. */
  def peek(count: Int): Int =
    topUp()
    if count == 0 || pos > limit then 0
    else ((word(pos >> 3) << (pos & 7)) >>> (64 - count)).toInt

  /** The bit `offset` bits ahead, which must be less than [[available]]. */
  def peekAt(offset: Int): Int =
    val at = pos + offset
    (buf(at >> 3) >> (7 - (at & 7))) & 1

  /** Consumes `count` bits that were peeked. */
  def skip(count: Int): Unit =
    pos += count
    if pos > limit then throw RarException.endOfData()

  /** Consumes `count` bits without a check, for a format that reads zeros past its end; see [[overrun]]. */
  def advance(count: Int): Unit = pos += count

  /** Whether bits past the end were consumed. */
  def overrun: Boolean = pos > limit

  /** The next `count` (0 to 32) bits. */
  def read(count: Int): Int =
    val value = peek(count)
    skip(count)
    value

  /** The next `count` (0 to 56) bits. */
  def readLong(count: Int): Long =
    if count <= 32 then read(count) & 0xffffffffL
    else
      val high = read(count - 32) & 0xffffffffL
      (high << 32) | (read(32) & 0xffffffffL)

  def readBit(): Int = read(1)

  /** Moves to the next byte boundary. */
  def alignToByte(): Unit = pos = (pos + 7) & ~7

private[rar] object BitReader:
  /** Zero bytes after the input: one 64-bit word past any position inside it. */
  private val Padding = 16

  /** A stream is refilled when fewer bytes than this are left. */
  private val Margin     = 64
  private val BufferSize = 64 * 1024

  private val LongView: VarHandle =
    MethodHandles.byteArrayViewVarHandle(classOf[Array[Long]], ByteOrder.BIG_ENDIAN)

  def streaming(in: InputStream): BitReader = new BitReader(new Array[Byte](BufferSize), in)

  /** Reads `length` bytes at the start of `bytes`. */
  def of(bytes: Array[Byte], length: Int): BitReader =
    val padded = if bytes.length >= length + Padding then bytes else java.util.Arrays.copyOf(bytes, length + Padding)
    java.util.Arrays.fill(padded, length, length + Padding, 0.toByte)
    val reader = new BitReader(padded, null)
    reader.limit = length * 8
    reader.refillAt = Int.MaxValue
    reader

  /** A buffer that [[of]] uses without copying. */
  def buffer(length: Int): Array[Byte] = new Array[Byte](length + Padding)
