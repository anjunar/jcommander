/* Ported from rars (https://github.com/bitplane/rars), rar50/blake2sp.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

/** BLAKE2sp, the optional file hash of RAR 5: eight interleaved BLAKE2s leaves under one root
  * (RFC 7693 and the BLAKE2 paper).
  */
private[rar] final class Blake2sp:
  import Blake2sp.*

  private val leaves   = Array.tabulate(Leaves)(i => new State(i, 0, last = i == Leaves - 1))
  private val stripe   = new Array[Byte](Leaves * Block)
  private var buffered = 0

  def update(data: Array[Byte], from: Int, length: Int): Unit =
    var at   = from
    var left = length
    while left > 0 do
      if buffered == stripe.length then
        leaves.indices.foreach(i => leaves(i).update(stripe, i * Block, Block))
        buffered = 0
      val n = math.min(left, stripe.length - buffered)
      System.arraycopy(data, at, stripe, buffered, n)
      buffered += n
      at += n
      left -= n

  def digest(): Array[Byte] =
    val root = new State(0, 1, last = true)
    leaves.indices.foreach { i =>
      val count = math.max(0, math.min(Block, buffered - i * Block))
      leaves(i).update(stripe, i * Block, count)
    }
    leaves.foreach(leaf => root.update(leaf.digest(), 0, 32))
    root.digest()

private[rar] object Blake2sp:
  private val Leaves = 8
  private val Block  = 64

  private val Iv = Array(0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19)

  private val Sigma: Array[Array[Int]] = Array(
    Array(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
    Array(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
    Array(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
    Array(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
    Array(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
    Array(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
    Array(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
    Array(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
    Array(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
    Array(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0)
  )

  /** One BLAKE2s node of the tree. */
  private final class State(offset: Int, depth: Int, last: Boolean):
    private val h      = Iv.clone()
    private val buffer = new Array[Byte](Block)
    private var filled = 0
    private var count  = 0L
    private val m      = new Array[Int](16)
    private val v      = new Array[Int](16)
    // Digest length 32, fanout 8, depth 2; node offset; node depth and inner length 32.
    h(0) ^= 32 | Leaves << 16 | 2 << 24
    h(2) ^= offset
    h(3) ^= depth << 16 | 32 << 24

    def update(data: Array[Byte], from: Int, length: Int): Unit =
      var at   = from
      var left = length
      while left > 0 do
        if filled == Block then
          count += Block
          compress(end = false)
          filled = 0
        val n = math.min(left, Block - filled)
        System.arraycopy(data, at, buffer, filled, n)
        filled += n
        at += n
        left -= n

    def digest(): Array[Byte] =
      count += filled
      java.util.Arrays.fill(buffer, filled, Block, 0.toByte)
      compress(end = true)
      Array.tabulate(32)(i => (h(i >> 2) >> ((i & 3) * 8)).toByte)

    private def compress(end: Boolean): Unit =
      var i = 0
      while i < 16 do
        val p = i * 4
        m(i) =
          (buffer(p) & 0xff) | (buffer(p + 1) & 0xff) << 8 | (buffer(p + 2) & 0xff) << 16 | (buffer(p + 3) & 0xff) << 24
        i += 1
      System.arraycopy(h, 0, v, 0, 8)
      System.arraycopy(Iv, 0, v, 8, 8)
      v(12) ^= count.toInt
      v(13) ^= (count >>> 32).toInt
      if end then
        v(14) = ~v(14)
        if last then v(15) = ~v(15)
      var r = 0
      while r < 10 do
        val s = Sigma(r)
        mix(0, 4, 8, 12, m(s(0)), m(s(1)))
        mix(1, 5, 9, 13, m(s(2)), m(s(3)))
        mix(2, 6, 10, 14, m(s(4)), m(s(5)))
        mix(3, 7, 11, 15, m(s(6)), m(s(7)))
        mix(0, 5, 10, 15, m(s(8)), m(s(9)))
        mix(1, 6, 11, 12, m(s(10)), m(s(11)))
        mix(2, 7, 8, 13, m(s(12)), m(s(13)))
        mix(3, 4, 9, 14, m(s(14)), m(s(15)))
        r += 1
      i = 0
      while i < 8 do
        h(i) ^= v(i) ^ v(i + 8)
        i += 1

    private def mix(a: Int, b: Int, c: Int, d: Int, x: Int, y: Int): Unit =
      v(a) = v(a) + v(b) + x
      v(d) = Integer.rotateRight(v(d) ^ v(a), 16)
      v(c) = v(c) + v(d)
      v(b) = Integer.rotateRight(v(b) ^ v(c), 12)
      v(a) = v(a) + v(b) + y
      v(d) = Integer.rotateRight(v(d) ^ v(a), 8)
      v(c) = v(c) + v(d)
      v(b) = Integer.rotateRight(v(b) ^ v(c), 7)
