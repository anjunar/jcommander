/* Ported from rars (https://github.com/bitplane/rars), crypto/rar50
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** What RAR 5 derives from a password: the AES-256 key, the key that turns checksums into MACs, and
  * a value that tells whether the password is right.
  */
private[rar] final class Rar50Keys(val key: Array[Byte], hashKey: Array[Byte], check: Array[Byte]):

  /** Compares with a stored check record. WinRAR up to 5.21 wrote zeros there, which say nothing. */
  def accepts(stored: Array[Byte]): Boolean =
    val value = stored.take(8)
    value.forall(_ == 0) || {
      val sum = MessageDigest.getInstance("SHA-256").digest(value).take(4)
      MessageDigest.isEqual(sum, stored.drop(8)) && MessageDigest.isEqual(value, check)
    }

  /** The stored form of a CRC-32 in an entry with keyed checksums. */
  def macCrc(crc: Int): Int =
    val digest = macHash(Array(crc.toByte, (crc >> 8).toByte, (crc >> 16).toByte, (crc >> 24).toByte))
    var result = 0
    digest.indices.foreach(i => result ^= (digest(i) & 0xff) << ((i & 3) * 8))
    result

  /** The stored form of a hash in an entry with keyed checksums. */
  def macHash(hash: Array[Byte]): Array[Byte] = Rar50Keys.hmac(hashKey).doFinal(hash)

private[rar] object Rar50Keys:
  private val MaxCountLog = 24

  private def hmac(key: Array[Byte]): Mac =
    val mac = Mac.getInstance("HmacSHA256")
    // An empty password is a key of zeros to HMAC, but SecretKeySpec refuses it.
    mac.init(new SecretKeySpec(if key.isEmpty then new Array[Byte](1) else key, "HmacSHA256"))
    mac

  /** PBKDF2-HMAC-SHA256 with `2^countLog` rounds, and 16 and 32 more for the other two values. */
  def derive(password: String, salt: Array[Byte], countLog: Int): Rar50Keys =
    if countLog > MaxCountLog then throw RarException.unsupported("RAR 5 key derivation count is too large")
    val mac = hmac(Passwords.bytes(password))
    mac.update(salt)
    val u           = mac.doFinal(Array[Byte](0, 0, 0, 1))
    val accumulated = u.clone()

    def rounds(count: Int): Array[Byte] =
      var i = 0
      while i < count do
        mac.update(u)
        mac.doFinal(u, 0)
        var j = 0
        while j < 32 do
          accumulated(j) = (accumulated(j) ^ u(j)).toByte
          j += 1
        i += 1
      accumulated.clone()

    val key     = rounds((1 << countLog) - 1)
    val hashKey = rounds(16)
    val last    = rounds(16)
    new Rar50Keys(key, hashKey, Array.tabulate(8)(i => (last(i) ^ last(i + 8) ^ last(i + 16) ^ last(i + 24)).toByte))
