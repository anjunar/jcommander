/* Ported from rars (https://github.com/bitplane/rars), crypto/rar13.rs, crypto/rar15.rs and crypto/rar20
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.io.InputStream
import java.nio.charset.StandardCharsets

/** Decrypts packed data as a continuous stream. */
private[rar] trait PayloadCipher:
  /** Data comes in multiples of this many bytes. */
  def blockSize: Int
  def decrypt(data: Array[Byte], from: Int, length: Int): Unit

/** An encrypted stream, decrypted. A cut last block is dropped. */
private[rar] final class DecryptingInputStream(in: InputStream, cipher: PayloadCipher) extends InputStream:
  private val buffer = new Array[Byte](32 * 1024)
  private var at     = 0
  private var end    = 0

  private def fill(): Boolean =
    if at < end then true
    else
      at = 0
      val n = in.readNBytes(buffer, 0, buffer.length)
      end = n - n % cipher.blockSize
      if end > 0 then cipher.decrypt(buffer, 0, end)
      end > 0

  override def read(): Int =
    if !fill() then -1
    else
      at += 1
      buffer(at - 1) & 0xff

  override def read(b: Array[Byte], from: Int, length: Int): Int =
    if length == 0 then 0
    else if !fill() then -1
    else
      val n = math.min(length, end - at)
      System.arraycopy(buffer, at, b, from, n)
      at += n
      n

  override def close(): Unit = in.close()

private[rar] object Passwords:
  /** RAR uses this many characters of a password and ignores the rest. */
  private val MaxChars = 127

  def clamp(password: String): String =
    if password.codePointCount(0, password.length) <= MaxChars then password
    else password.substring(0, password.offsetByCodePoints(0, MaxChars))

  def bytes(password: String): Array[Byte] = clamp(password).getBytes(StandardCharsets.UTF_8)

private[rar] object Crc32Table:
  private val table = Array.tabulate(256) { n =>
    (0 until 8).foldLeft(n)((c, _) => if (c & 1) != 0 then (c >>> 1) ^ 0xedb88320 else c >>> 1)
  }

  def apply(index: Int): Int = table(index & 0xff)

/** RAR 1.3 and 1.4. */
private[rar] final class Rar13Cipher(password: Array[Byte]) extends PayloadCipher:
  private var key0 = 0
  private var key1 = 0
  private var key2 = 0
  password.foreach { byte =>
    val b = byte & 0xff
    key0 = (key0 + b) & 0xff
    key1 ^= b
    val sum = (key2 + b) & 0xff
    key2 = ((sum << 1) | (sum >> 7)) & 0xff
  }

  override def blockSize: Int = 1

  override def decrypt(data: Array[Byte], from: Int, length: Int): Unit =
    var i = from
    while i < from + length do
      key1 = (key1 + key2) & 0xff
      key0 = (key0 + key1) & 0xff
      data(i) = (data(i) - key0).toByte
      i += 1

/** RAR 1.5. */
private[rar] final class Rar15Cipher(password: Array[Byte]) extends PayloadCipher:
  private val used = password.takeWhile(_ != 0)
  private val key = new Array[Int](4)

  locally {
    var crc = -1
    used.foreach { byte =>
      crc = (crc >>> 8) ^ Crc32Table(crc ^ byte)
      val entry = Crc32Table(byte)
      key(2) ^= ((byte & 0xff) ^ entry) & 0xffff
      key(3) = (key(3) + (byte & 0xff) + (entry >>> 16)) & 0xffff
    }
    key(0) = crc & 0xffff
    key(1) = crc >>> 16
  }

  override def blockSize: Int = 1

  private def rotateRight(value: Int): Int = ((value >>> 1) | (value << 15)) & 0xffff

  override def decrypt(data: Array[Byte], from: Int, length: Int): Unit =
    var i = from
    while i < from + length do
      key(0) = (key(0) + 0x1234) & 0xffff
      val entry = Crc32Table((key(0) & 0x1fe) >> 1)
      key(1) ^= entry & 0xffff
      key(2) = (key(2) - (entry >>> 16)) & 0xffff
      key(0) ^= key(2)
      key(3) = rotateRight(rotateRight(key(3)) ^ key(1))
      key(0) ^= key(3)
      data(i) = (data(i) ^ (key(0) >> 8)).toByte
      i += 1

/** RAR 2.0: a 32-round block cipher that feeds each block into its key. */
private[rar] final class Rar20Cipher(password: Array[Byte]) extends PayloadCipher:
  import Rar20Cipher.*

  private val key   = Array(0xd3a3b879, 0x3f6d12f7, 0x7515a235, 0xa4e7f123)
  private val subst = InitialSubst.clone()

  locally {
    var j = 0
    while j < 256 do
      var i = 0
      while i < password.length do
        val next = if i + 1 < password.length then password(i + 1).toInt else 0
        var n1   = Crc32Table(password(i) - j) & 0xff
        val n2   = Crc32Table(next + j) & 0xff
        var k    = 1
        while n1 != n2 do
          val other = (n1 + i + k) & 0xff
          val saved = subst(n1)
          subst(n1) = subst(other)
          subst(other) = saved
          n1 = (n1 + 1) & 0xff
          k += 1
        i += 2
      j += 1
    val padded = java.util.Arrays.copyOf(password, (password.length + 15) / 16 * 16)
    (0 until padded.length by 16).foreach(encryptBlock(padded, _))
  }

  override def blockSize: Int = 16

  override def decrypt(data: Array[Byte], from: Int, length: Int): Unit =
    val saved = new Array[Byte](16)
    var at    = from
    while at < from + length do
      System.arraycopy(data, at, saved, 0, 16)
      transform(data, at, forward = false)
      updateKeys(saved, 0)
      at += 16

  private def encryptBlock(data: Array[Byte], at: Int): Unit =
    transform(data, at, forward = true)
    updateKeys(data, at)

  private def transform(data: Array[Byte], at: Int, forward: Boolean): Unit =
    var a = getInt(data, at) ^ key(0)
    var b = getInt(data, at + 4) ^ key(1)
    var c = getInt(data, at + 8) ^ key(2)
    var d = getInt(data, at + 12) ^ key(3)
    var i = 0
    while i < 32 do
      val k  = key((if forward then i else 31 - i) & 3)
      val ta = a ^ substitute((c + Integer.rotateLeft(d, 11)) ^ k)
      val tb = b ^ substitute((d ^ Integer.rotateLeft(c, 17)) + k)
      a = c
      b = d
      c = ta
      d = tb
      i += 1
    putInt(data, at, c ^ key(0))
    putInt(data, at + 4, d ^ key(1))
    putInt(data, at + 8, a ^ key(2))
    putInt(data, at + 12, b ^ key(3))

  private def substitute(v: Int): Int =
    subst(v & 0xff) | subst((v >> 8) & 0xff) << 8 | subst((v >> 16) & 0xff) << 16 | subst(v >>> 24) << 24

  private def updateKeys(block: Array[Byte], at: Int): Unit =
    var i = 0
    while i < 16 do
      key(i & 3) ^= Crc32Table(block(at + i))
      i += 1

private[rar] object Rar20Cipher:
  private def getInt(b: Array[Byte], at: Int): Int =
    (b(at) & 0xff) | (b(at + 1) & 0xff) << 8 | (b(at + 2) & 0xff) << 16 | (b(at + 3) & 0xff) << 24

  private def putInt(b: Array[Byte], at: Int, value: Int): Unit =
    b(at) = value.toByte
    b(at + 1) = (value >> 8).toByte
    b(at + 2) = (value >> 16).toByte
    b(at + 3) = (value >> 24).toByte

  private val InitialSubst: Array[Int] = Array(
    215, 19, 149, 35, 73, 197, 192, 205, 249, 28, 16, 119, 48, 221, 2, 42, 232, 1, 177, 233, 14,
    88, 219, 25, 223, 195, 244, 90, 87, 239, 153, 137, 255, 199, 147, 70, 92, 66, 246, 13, 216, 40,
    62, 29, 217, 230, 86, 6, 71, 24, 171, 196, 101, 113, 218, 123, 93, 91, 163, 178, 202, 67, 44,
    235, 107, 250, 75, 234, 49, 167, 125, 211, 83, 114, 157, 144, 32, 193, 143, 36, 158, 124, 247,
    187, 89, 214, 141, 47, 121, 228, 61, 130, 213, 194, 174, 251, 97, 110, 54, 229, 115, 57, 152,
    94, 105, 243, 212, 55, 209, 245, 63, 11, 164, 200, 31, 156, 81, 176, 227, 21, 76, 99, 139, 188,
    127, 17, 248, 51, 207, 120, 189, 210, 8, 226, 41, 72, 183, 203, 135, 165, 166, 60, 98, 7, 122,
    38, 155, 170, 69, 172, 252, 238, 39, 134, 59, 128, 236, 27, 240, 80, 131, 3, 85, 206, 145, 79,
    154, 142, 159, 220, 201, 133, 74, 64, 20, 129, 224, 185, 138, 103, 173, 182, 43, 34, 254, 82,
    198, 151, 231, 180, 58, 10, 118, 26, 102, 12, 50, 132, 22, 191, 136, 111, 162, 179, 45, 4, 148,
    108, 161, 56, 78, 126, 242, 222, 15, 175, 146, 23, 33, 241, 181, 190, 77, 225, 0, 46, 169, 186,
    68, 95, 237, 65, 53, 208, 253, 168, 9, 18, 100, 52, 116, 184, 160, 96, 109, 37, 30, 106, 140,
    104, 150, 5, 204, 117, 112, 84
  )
