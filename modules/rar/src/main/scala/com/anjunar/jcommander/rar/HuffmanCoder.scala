/* Ported from rars (https://github.com/bitplane/rars), codec/huffman.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.util.PriorityQueue

/** A Huffman code to write with: counts symbols, then gives them lengths and codes. */
private[rar] final class HuffmanCoder(size: Int):
  val counts: Array[Int]     = new Array[Int](size)
  val lengths: Array[Byte]   = new Array[Byte](size)
  private val codes          = new Array[Int](size)

  def write(out: BitWriter, symbol: Int): Unit = out.write(codes(symbol), lengths(symbol))

  /** Makes the code for the counted symbols and forgets the counts. */
  def build(): Unit =
    java.util.Arrays.fill(lengths, 0.toByte)
    val used = counts.count(_ > 0)
    if used == 1 then
      // Decoders want complete codes, so one that nobody uses fills the gap.
      val symbol = counts.indexWhere(_ > 0)
      lengths(symbol) = 1
      lengths(if symbol == 0 then 1 else 0) = 1
    else if used > 1 then
      tree()
      if lengths.exists(_ > HuffmanCoder.MaxLength) then limit()
    assign()
    java.util.Arrays.fill(counts, 0)

  private def tree(): Unit =
    // Nodes are ordered by count, then by age, which keeps the tree flat.
    val parents = new Array[Int](size * 2)
    val queue   = new PriorityQueue[Long]
    def node(count: Long, index: Int): Long = count << 16 | index
    var symbol = 0
    while symbol < size do
      if counts(symbol) > 0 then queue.add(node(counts(symbol), symbol))
      symbol += 1
    var next = size
    while queue.size > 1 do
      val a = queue.poll()
      val b = queue.poll()
      parents((a & 0xffff).toInt) = next
      parents((b & 0xffff).toInt) = next
      queue.add(node((a >> 16) + (b >> 16), next))
      next += 1
    val root   = next - 1
    val depths = new Array[Int](next)
    var i      = root - 1
    while i >= 0 do
      if i >= size || counts(i) > 0 then depths(i) = depths(parents(i)) + 1
      i -= 1
    i = 0
    while i < size do
      lengths(i) = depths(i).toByte
      i += 1

  /** Shortens codes that are too long, and pays for it with longer ones for rare symbols. */
  private def limit(): Unit =
    val max    = HuffmanCoder.MaxLength
    val target = 1 << max
    var sum    = 0
    var i      = 0
    while i < size do
      if lengths(i) > max then lengths(i) = max.toByte
      if lengths(i) > 0 then sum += 1 << (max - lengths(i))
      i += 1
    while sum > target do
      var best = -1
      i = 0
      while i < size do
        if lengths(i) > 0 && lengths(i) < max &&
          (best < 0 || counts(i) < counts(best) || counts(i) == counts(best) && lengths(i) > lengths(best))
        then best = i
        i += 1
      sum -= 1 << (max - lengths(best) - 1)
      lengths(best) = (lengths(best) + 1).toByte
    var more = true
    while more do
      var best = -1
      i = 0
      while i < size do
        if lengths(i) > 1 && sum + (1 << (max - lengths(i))) <= target && (best < 0 || counts(i) > counts(best)) then best = i
        i += 1
      more = best >= 0
      if more then
        sum += 1 << (max - lengths(best))
        lengths(best) = (lengths(best) - 1).toByte

  private def assign(): Unit =
    val next = new Array[Int](HuffmanCoder.MaxLength + 2)
    lengths.foreach(length => if length > 0 then next(length + 1) += 1)
    var length = 1
    while length < next.length do
      next(length) = (next(length) + next(length - 1)) << 1
      length += 1
    var i = 0
    while i < size do
      if lengths(i) > 0 then
        codes(i) = next(lengths(i))
        next(lengths(i)) += 1
      i += 1

private[rar] object HuffmanCoder:
  val MaxLength = 15

/** Collects bits, the first one in the highest place of a byte. */
private[rar] final class BitWriter:
  private var bytes   = new Array[Byte](64 * 1024)
  private var pending = 0L
  private var held    = 0
  private var count   = 0

  def buffer: Array[Byte] = bytes
  def bitCount: Int       = count * 8 + held

  /** @param length at most 32 */
  def write(value: Int, length: Int): Unit =
    pending = pending << length | (value & ((1L << length) - 1))
    held += length
    while held >= 8 do
      held -= 8
      if count == bytes.length then bytes = java.util.Arrays.copyOf(bytes, count * 2)
      bytes(count) = (pending >> held).toByte
      count += 1

  /** Fills the last byte with zeros. Returns the number of bytes. */
  def finish(): Int =
    if held > 0 then write(0, 8 - held)
    count

  def reset(): Unit =
    pending = 0
    held = 0
    count = 0
