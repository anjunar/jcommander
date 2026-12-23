/* Ported from rars (https://github.com/bitplane/rars), crypto/key_cache.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import scala.collection.concurrent.TrieMap

/** The keys derived from an archive's password. Deriving one is slow by design, and the entries of
  * an archive mostly share a salt.
  */
private[rar] final class Keys(password: Option[String]):
  private val keys30 = TrieMap.empty[Seq[Byte], Rar30Keys]
  private val keys50 = TrieMap.empty[(Int, Seq[Byte]), Rar50Keys]

  private def required: String =
    password.getOrElse(throw new RarException(RarProblem.PasswordRequired, "The RAR archive needs a password"))

  def rar30(salt: Array[Byte]): PayloadCipher =
    keys30.getOrElseUpdate(salt.toSeq, Rar30Keys.derive(required, salt)).newCipher()

  def rar50(countLog: Int, salt: Array[Byte], check: Option[Array[Byte]]): Rar50Keys =
    val keys = keys50.getOrElseUpdate((countLog, salt.toSeq), Rar50Keys.derive(required, salt, countLog))
    if !check.forall(keys.accepts) then throw new RarException(RarProblem.WrongPassword, "Wrong password")
    keys

  def cipher(encryption: Encryption): PayloadCipher =
    encryption match
      case Encryption.Rar13                              => new Rar13Cipher(Passwords.bytes(required))
      case Encryption.Rar15                              => new Rar15Cipher(Passwords.bytes(required))
      case Encryption.Rar20                              => new Rar20Cipher(Passwords.bytes(required))
      case Encryption.Rar30(salt)                        => rar30(salt)
      case Encryption.Rar50(countLog, salt, iv, check, _) => new AesCipher(rar50(countLog, salt, check).key, iv)
