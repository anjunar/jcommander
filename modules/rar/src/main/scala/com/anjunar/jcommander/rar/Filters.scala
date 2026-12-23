/* Ported from rars (https://github.com/bitplane/rars), codec/filters.rs and codec/rar50.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

/** The reversible transforms that RAR applies before packing, undone in place. */
private[rar] object Filters:

  /** Size that x86 addresses are taken modulo. */
  private val X86FileSize = 0x01000000

  private def getInt(b: Array[Byte], at: Int): Int =
    (b(at) & 0xff) | (b(at + 1) & 0xff) << 8 | (b(at + 2) & 0xff) << 16 | (b(at + 3) & 0xff) << 24

  private def putInt(b: Array[Byte], at: Int, value: Int): Unit =
    b(at) = value.toByte
    b(at + 1) = (value >> 8).toByte
    b(at + 2) = (value >> 16).toByte
    b(at + 3) = (value >> 24).toByte

  /** Undoes the delta filter: each channel is stored on its own, as differences. */
  def delta(data: Array[Byte], from: Int, length: Int, channels: Int): Unit =
    val packed = java.util.Arrays.copyOfRange(data, from, from + length)
    var source = 0
    var ch     = 0
    while ch < channels && ch < length do
      var previous = 0
      var i        = from + ch
      while i < from + length do
        previous -= packed(source)
        data(i) = previous.toByte
        source += 1
        i += channels
      ch += 1

  /** Turns absolute x86 call (`E8`) and, if `jumps`, jump (`E9`) targets back into relative ones.
    *
    * @param wrapped RAR 5 counts the position modulo 16 MiB, RAR 3 does not
    */
  def x86(data: Array[Byte], from: Int, length: Int, offset: Int, jumps: Boolean, wrapped: Boolean): Unit =
    val end = from + length
    var at  = from
    while at <= end - 5 do
      val op = data(at) & 0xff
      at += 1
      if op == 0xe8 || (jumps && op == 0xe9) then
        val full     = offset + (at - from)
        val position = if wrapped then full & (X86FileSize - 1) else full
        val address  = getInt(data, at)
        if address < 0 then
          if address + position >= 0 then putInt(data, at, address + X86FileSize)
        else if address < X86FileSize then putInt(data, at, address - position)
        at += 4

  /** Turns absolute ARM `BL` targets back into relative ones. */
  def arm(data: Array[Byte], from: Int, length: Int, offset: Int): Unit =
    var at = 0
    while at + 3 < length do
      val p = from + at
      if data(p + 3) == 0xeb.toByte then
        val address = getInt(data, p) & 0xffffff
        val value   = address - ((offset + at) >>> 2)
        data(p) = value.toByte
        data(p + 1) = (value >> 8).toByte
        data(p + 2) = (value >> 16).toByte
      at += 4
