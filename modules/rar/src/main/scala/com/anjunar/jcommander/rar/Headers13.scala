/* Ported from rars (https://github.com/bitplane/rars), rar13.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

/** Headers of RAR 1.3 and 1.4. */
private[rar] object Headers13:
  private val MainSize = 7
  private val FileSize = 21

  private val Volume      = 0x01
  private val Solid       = 0x08
  private val SplitBefore = 0x01
  private val SplitAfter  = 0x02
  private val Password    = 0x04

  def read(file: ArchiveFile): VolumeHeaders =
    val main = new Fields(file.read(0, MainSize), 4, MainSize)
    val size = main.u16()
    val flags = main.u8()
    if size < MainSize then throw RarException.corrupt("RAR 1.3 main header is too short")
    val solid   = (flags & Solid) != 0
    val records = Vector.newBuilder[FileRecord]
    var at      = size.toLong
    while at + FileSize <= file.length do
      val fixed = new Fields(file.read(at, FileSize), 0, FileSize)
      val packed     = fixed.u32()
      val unpacked   = fixed.u32()
      val checksum   = fixed.u16()
      val headSize   = fixed.u16()
      val time       = fixed.i32()
      val attributes = fixed.u8()
      val fileFlags  = fixed.u8()
      fixed.u8() // version
      val nameSize = fixed.u8()
      val method   = fixed.u8()
      if headSize < FileSize + nameSize then throw RarException.corrupt("RAR 1.3 file header is shorter than its name")
      val name = Headers.legacyName(file.read(at + FileSize, nameSize)).replace('\\', '/')
      records += FileRecord(
        name = name,
        directory = (attributes & 0x10) != 0,
        size = unpacked,
        modified = Headers.dosTime(time),
        codec = if method == 0 then Codec.Stored else Codec.V15,
        solid = solid,
        encryption = Option.when((fileFlags & Password) != 0)(Encryption.Rar13),
        expected = Expected.Sum16(checksum),
        splitBefore = (fileFlags & SplitBefore) != 0,
        splitAfter = (fileFlags & SplitAfter) != 0,
        data = file.fragment(at + headSize, packed),
        dosAttributes = attributes
      )
      at += headSize + packed
    VolumeHeaders(solid, (flags & Volume) != 0, None, records.result())
