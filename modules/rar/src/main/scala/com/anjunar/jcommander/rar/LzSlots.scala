/* Ported from rars (https://github.com/bitplane/rars), codec/lz_slots.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

/** Match length and offset slots shared by RAR 2.0 (first 48 offset slots) and RAR 2.9. */
private[rar] object LzSlots:
  val LengthCount = 28

  val LengthBases: Array[Int] =
    Array(0, 1, 2, 3, 4, 5, 6, 7, 8, 10, 12, 14, 16, 20, 24, 28, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224)

  val LengthBits: Array[Int] =
    Array(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5)

  val OffsetBits: Array[Int] = Array.tabulate(60)(slot => if slot < 4 then 0 else if slot < 36 then (slot >> 1) - 1 else if slot < 48 then 16 else 18)

  val OffsetBases: Array[Int] = OffsetBits.scanLeft(0)((base, bits) => base + (1 << bits)).take(60)

  val ShortBases: Array[Int] = Array(0, 4, 8, 16, 32, 64, 128, 192)
  val ShortBits: Array[Int]  = Array(2, 2, 3, 4, 5, 6, 6, 6)

  /** An old offset that was never set: past every length adjustment and before the stream. */
  val UnsetOffset: Long = Long.MaxValue
