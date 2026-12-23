/* Ported from rars (https://github.com/bitplane/rars), codec/rar50.rs (StreamedHistory, StreamingOutput)
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

/** The sliding window of an unpacker: a ring that grows up to the dictionary size plus some room for
  * output that has not been passed on yet. It outlives an entry, since the next entry of a solid
  * archive refers back into it.
  */
private[rar] final class Window(output: Window.Output):
  import Window.*

  private var ring     = new Array[Byte](InitialSize)
  private var maximum  = InitialSize.toLong
  private var end      = 0
  private var filled   = 0
  private var pending  = 0
  private var counted  = 0L
  private var distance = 0L

  /** Bytes written since [[startEntry]]. */
  def written: Long = counted

  /** Forgets the history, for an entry that does not continue the one before. */
  def reset(): Unit =
    end = 0
    filled = 0
    pending = 0

  /** Starts counting a new entry that may reach `dictionary` bytes back. */
  def startEntry(dictionary: Long): Unit =
    counted = 0
    pending = 0
    distance = dictionary
    maximum = math.max(ring.length.toLong, math.min(dictionary + Headroom, MaxArray.toLong))

  /** Whether `back` bytes back is inside the history. */
  def reaches(back: Long): Boolean = back > 0 && back <= distance && back <= filled

  /** Makes room for `count` more contiguous-in-the-ring bytes without losing history. */
  private def reserve(count: Int): Unit =
    if pending + count > FlushSize then flush()
    if filled.toLong + count > ring.length && ring.length < maximum then grow(filled.toLong + count)

  private def tooLarge(): Nothing =
    throw RarException.unsupported(s"RAR dictionary of ${distance >> 20} MiB is too large")

  private def grow(needed: Long): Unit =
    val size = math.min(maximum, math.max(needed, ring.length * 2L))
    val larger =
      try new Array[Byte](size.toInt)
      catch case _: OutOfMemoryError => tooLarge()
    // The oldest kept byte moves to the start.
    val start = end - filled
    if start >= 0 then System.arraycopy(ring, start, larger, 0, filled)
    else
      val tail = -start
      System.arraycopy(ring, ring.length - tail, larger, 0, tail)
      System.arraycopy(ring, 0, larger, tail, end)
    ring = larger
    end = filled

  private def advance(count: Int): Unit =
    end += count
    if end >= ring.length then end -= ring.length
    filled = math.min(ring.length, filled + count)
    pending += count
    counted += count

  def put(byte: Int): Unit =
    if pending == FlushSize || (filled == ring.length && ring.length < maximum) then reserve(1)
    ring(end) = byte.toByte
    end += 1
    if end == ring.length then end = 0
    if filled < ring.length then filled += 1
    pending += 1
    counted += 1

  /** Repeats `length` bytes from `back` bytes back. A match that starts outside the history writes
    * zeros, as RAR does.
    */
  def copy(back: Long, length: Int): Unit =
    reserve(length)
    if !reaches(back) then
      // The history was there, but is longer than an array can be.
      if back > filled && back <= distance && filled == ring.length then tooLarge()
      zeros(length)
    else
      val dist = back.toInt
      var from = end - dist
      if from < 0 then from += ring.length
      var to = end
      if from + length <= ring.length && to + length <= ring.length then
        if dist >= length then
          if length <= 16 then
            var i = 0
            while i < length do
              ring(to + i) = ring(from + i)
              i += 1
          else System.arraycopy(ring, from, ring, to, length)
        else
          var i = 0
          while i < length do
            ring(to + i) = ring(from + i)
            i += 1
      else
        val size = ring.length
        var i    = 0
        while i < length do
          ring(to) = ring(from)
          from += 1
          if from == size then from = 0
          to += 1
          if to == size then to = 0
          i += 1
      advance(length)

  private def zeros(length: Int): Unit =
    val first = math.min(length, ring.length - end)
    java.util.Arrays.fill(ring, end, end + first, 0.toByte)
    java.util.Arrays.fill(ring, 0, length - first, 0.toByte)
    advance(length)

  /** Passes the bytes on that were written since the last flush. */
  def flush(): Unit =
    if pending > 0 then
      val count = pending
      pending = 0
      val start = end - count
      if start >= 0 then output.accept(ring, start, count)
      else
        output.accept(ring, ring.length + start, -start)
        if end > 0 then output.accept(ring, 0, end)

private[rar] object Window:
  /** Takes the unpacked bytes in order, before filters. */
  trait Output:
    def accept(bytes: Array[Byte], from: Int, count: Int): Unit

  private val InitialSize = 256 * 1024
  private val FlushSize   = 64 * 1024

  /** Pending output plus the longest single match of any format. */
  private val Headroom = FlushSize + 16 * 1024
  private val MaxArray = Int.MaxValue - 16
