/* Ported from rars (https://github.com/bitplane/rars), codec/canonical.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

/** Canonical Huffman decoder for code lengths up to 15 bits. Codes up to 10 bits take one lookup.
  *
  * Incomplete tables are accepted, since unused alphabets and unassigned prefixes occur in valid
  * archives; an unassigned prefix fails when it is met. Oversubscribed tables are refused.
  */
private[rar] final class Huffman(lengths: Array[Byte], from: Int, until: Int, what: String):
  import Huffman.QuickBits

  private val counts     = new Array[Int](16)
  private val firstCode  = new Array[Int](16)
  private val firstIndex = new Array[Int](16)

  /** `symbol << 4 | length` for every 10-bit prefix; 0 for long codes and invalid prefixes. */
  private val quick = new Array[Int](1 << QuickBits)

  private val symbols: Array[Short] =
    var i = from
    while i < until do
      counts(lengths(i)) += 1
      i += 1
    counts(0) = 0
    var left = 1
    var len  = 1
    while len <= 15 do
      left = (left << 1) - counts(len)
      if left < 0 then throw RarException.corrupt(s"RAR $what table is oversubscribed")
      firstCode(len) = (firstCode(len - 1) + counts(len - 1)) << 1
      firstIndex(len) = firstIndex(len - 1) + counts(len - 1)
      len += 1
    val sorted = new Array[Short](firstIndex(15) + counts(15))
    val next   = firstIndex.clone()
    i = from
    while i < until do
      val l = lengths(i)
      if l != 0 then
        sorted(next(l)) = (i - from).toShort
        next(l) += 1
      i += 1
    sorted

  locally {
    var start = 0
    var len   = 1
    while len <= QuickBits do
      val span = 1 << (QuickBits - len)
      var i    = firstIndex(len)
      val end  = i + counts(len)
      while i < end do
        java.util.Arrays.fill(quick, start, start + span, symbols(i) << 4 | len)
        start += span
        i += 1
      len += 1
  }

  def isEmpty: Boolean = symbols.length == 0

  /** Decodes one symbol. */
  def decode(bits: BitReader): Int =
    val peek  = bits.peek(15)
    val entry = quick(peek >> (15 - QuickBits))
    if entry != 0 then
      bits.skip(entry & 15)
      entry >> 4
    else decodeLong(bits, peek)

  private def decodeLong(bits: BitReader, peek: Int): Int =
    var len = QuickBits + 1
    while len <= 15 do
      val offset = (peek >> (15 - len)) - firstCode(len)
      if offset >= 0 && offset < counts(len) then
        bits.skip(len)
        return symbols(firstIndex(len) + offset)
      len += 1
    if bits.available < 15 then throw RarException.endOfData()
    throw RarException.corrupt(if isEmpty then s"RAR $what table is empty" else s"RAR $what code is invalid")

private[rar] object Huffman:
  private val QuickBits = 10

  def apply(lengths: Array[Byte], from: Int, size: Int, what: String): Huffman =
    new Huffman(lengths, from, from + size, what)
