package com.anjunar.jcommander.vfs.smb

import java.time.Instant

import com.anjunar.jcommander.domain.Cancel

/** What went wrong on the server, as far as the file system cares. */
private[smb] enum SmbStatus:
  case NotFound, AccessDenied, Exists, NotEmpty, NotDirectory, InUse, NoSpace, InvalidName, LogonFailure, Connection, Other

/** A failure of a share operation; `Connection` means the connection broke and may be opened again. */
private[smb] final class SmbFailure(val status: SmbStatus, detail: String, cause: Throwable | Null = null)
    extends RuntimeException(detail, cause)

/** One entry of a folder or the information of a path. */
private[smb] final case class SmbInfo(
    name: String,
    directory: Boolean,
    size: Long,
    modified: Option[Instant],
    hidden: Boolean = false,
    readOnly: Boolean = false,
    system: Boolean = false,
    archive: Boolean = false
)

/** How a file is opened: reading, or writing new, over, or at the end of what is there. */
private[smb] enum SmbOpen:
  case Read, CreateNew, Overwrite, Append

/** An open file: positioned reads and writes, as SMB does them. */
private[smb] trait SmbFile extends AutoCloseable:
  def size: Long
  /** Up to `length` bytes at `position` into `buffer`; `-1` at the end. */
  def read(position: Long, buffer: Array[Byte], offset: Int, length: Int): Int
  def write(position: Long, buffer: Array[Byte], offset: Int, length: Int): Unit

/** A disk share of a server. Paths are relative to its root, separated by `\`; the root is `""`. Failures are
  * [[SmbFailure]]s.
  */
private[smb] trait SmbShare:
  def list(dir: String): Vector[SmbInfo]
  def info(path: String): SmbInfo
  def open(path: String, mode: SmbOpen): SmbFile
  def mkdir(path: String): Unit
  def rename(from: String, to: String, replace: Boolean): Unit
  def deleteFile(path: String): Unit
  def deleteDirectory(path: String): Unit
  def setModified(path: String, time: Instant): Unit

/** The signed-in connection to a server: its disk shares by name. `reset()` drops a broken connection, so the next
  * `share` connects again.
  */
private[smb] trait SmbServer extends AutoCloseable:
  def share(name: String)(using Cancel): SmbShare
  def reset(): Unit
