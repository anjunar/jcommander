/* Ported from rars (https://github.com/bitplane/rars), error.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.io.IOException

/** Why an archive or an entry could not be read. */
enum RarProblem:
  /** Not a RAR archive, or a damaged one. */
  case Corrupt

  /** Headers or data end before they should. */
  case Truncated

  /** A checksum does not match the data. */
  case Checksum

  /** A valid archive that uses something this reader does not know. */
  case Unsupported

  /** The entry or the headers are encrypted and no password was given. */
  case PasswordRequired

  /** The password is wrong (or, for old formats without a password check, the data is damaged). */
  case WrongPassword

  /** A volume of a multi-volume set is not there. */
  case MissingVolume

class RarException(val problem: RarProblem, message: String, cause: Throwable | Null = null)
    extends IOException(message, cause)

private[rar] object RarException:
  def corrupt(message: String): RarException     = new RarException(RarProblem.Corrupt, message)
  def truncated(message: String): RarException   = new RarException(RarProblem.Truncated, message)
  def unsupported(message: String): RarException = new RarException(RarProblem.Unsupported, message)
  def endOfData(): RarException                  = truncated("Packed data ends too early")
