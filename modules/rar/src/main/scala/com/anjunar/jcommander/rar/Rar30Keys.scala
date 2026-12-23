/* Ported from rars (https://github.com/bitplane/rars), crypto/rar30, crypto/mod.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.{IvParameterSpec, SecretKeySpec}

/** AES in CBC mode, with 128 (RAR 3 and 4) or 256 bit keys (RAR 5). */
private[rar] final class AesCipher(key: Array[Byte], iv: Array[Byte]) extends PayloadCipher:
  private val cipher = Cipher.getInstance("AES/CBC/NoPadding")
  cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv))

  override val blockSize: Int = 16

  override def decrypt(data: Array[Byte], from: Int, length: Int): Unit =
    cipher.update(data, from, length, data, from)

/** What RAR 3 and 4 derive from a password: an AES-128 key and the first IV. */
private[rar] final class Rar30Keys(key: Array[Byte], iv: Array[Byte]):
  def newCipher(): PayloadCipher = new AesCipher(key, iv)

private[rar] object Rar30Keys:
  private val Rounds = 0x40000

  /** SHA-1 over many repetitions of password, salt and a counter.
    *
    * RAR's own SHA-1 overwrote its input while it read whole blocks from it, so long passwords
    * change from round to round.
    *
    * @param salt eight bytes, or empty
    */
  def derive(password: String, salt: Array[Byte]): Rar30Keys =
    val raw       = Passwords.clamp(password).getBytes(StandardCharsets.UTF_16LE) ++ salt
    val sha       = MessageDigest.getInstance("SHA-1")
    val iv        = new Array[Byte](16)
    val counter   = new Array[Byte](3)
    val schedule  = new Array[Int](80)
    var position  = 0L
    var round     = 0
    while round < Rounds do
      sha.update(raw)
      // The first block touched may have started before, and is read from a copy.
      var block = (position & ~63L) + 128
      val end   = (position + raw.length) & ~63L
      while block <= end do
        overwrite(raw, (block - 64 - position).toInt, schedule)
        block += 64
      position += raw.length + 3
      counter(0) = round.toByte
      counter(1) = (round >> 8).toByte
      counter(2) = (round >> 16).toByte
      sha.update(counter)
      if round % (Rounds / 16) == 0 then
        iv(round / (Rounds / 16)) = sha.clone().asInstanceOf[MessageDigest].digest()(19)
      round += 1
    val digest = sha.digest()
    // Each word of the key is stored with its low byte first.
    new Rar30Keys(Array.tabulate(16)(i => digest((i & ~3) + 3 - (i & 3))), iv)

  private def overwrite(raw: Array[Byte], at: Int, w: Array[Int]): Unit =
    var i = 0
    while i < 16 do
      val p = at + i * 4
      w(i) = (raw(p) & 0xff) << 24 | (raw(p + 1) & 0xff) << 16 | (raw(p + 2) & 0xff) << 8 | (raw(p + 3) & 0xff)
      i += 1
    while i < 80 do
      w(i) = Integer.rotateLeft(w(i - 3) ^ w(i - 8) ^ w(i - 14) ^ w(i - 16), 1)
      i += 1
    i = 0
    while i < 16 do
      val word = w(64 + i)
      val p    = at + i * 4
      raw(p) = word.toByte
      raw(p + 1) = (word >> 8).toByte
      raw(p + 2) = (word >> 16).toByte
      raw(p + 3) = (word >> 24).toByte
      i += 1
