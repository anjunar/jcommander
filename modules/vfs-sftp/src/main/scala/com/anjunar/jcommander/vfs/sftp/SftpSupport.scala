package com.anjunar.jcommander.vfs.sftp

import java.io.IOException
import java.net.{SocketTimeoutException, UnknownHostException}
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64

import com.jcraft.jsch.{ChannelSftp, JSchException, SftpATTRS, SftpException}

import com.anjunar.jcommander.domain.*

/** Tunables of the SFTP provider. Production uses [[SftpSettings.Default]]; tests shorten timeouts
  * and point the user's `~/.ssh` somewhere harmless.
  */
private[sftp] final case class SftpSettings(
    userSshDirectory: java.nio.file.Path,
    connectTimeoutMillis: Int = 15000,
    serverAliveIntervalMillis: Int = 15000,
    serverAliveCountMax: Int = 4,
    maxChannels: Int = 8,
    maxIdleChannels: Int = 3,
    listBatchSize: Int = 256
)

private[sftp] object SftpSettings:
  def Default: SftpSettings =
    SftpSettings(userSshDirectory = java.nio.file.Paths.get(System.getProperty("user.home", "."), ".ssh"))

/** Path mapping and error translation shared by the SFTP classes (§4.2, §12.4). */
private[sftp] object SftpSupport:

  // SFTP status codes (draft-ietf-secsh-filexfer; v3 uses 0..8, later versions add the rest).
  final val FxEof                 = 1
  final val FxNoSuchFile          = 2
  final val FxPermissionDenied    = 3
  final val FxFailure             = 4
  final val FxNoConnection        = 6
  final val FxConnectionLost      = 7
  final val FxOpUnsupported       = 8
  final val FxNoSuchPath          = 10
  final val FxFileAlreadyExists   = 11
  final val FxWriteProtect        = 12
  final val FxNoSpaceOnFilesystem = 14
  final val FxQuotaExceeded       = 15
  final val FxLockConflict        = 17
  final val FxDirNotEmpty         = 18
  final val FxNotADirectory       = 19
  final val FxInvalidFilename     = 20
  final val FxFileIsADirectory    = 24

  /** Absolute server path of a VFS path: segments joined below "/". */
  def remote(path: VfsPath): String = path.toString

  /** The same path escaped for the JSch methods that expand glob patterns (`*`, `?`) and strip
    * backslashes: everything except `mkdir` and `realpath`.
    */
  def quoted(path: VfsPath): String =
    val raw = remote(path)
    val b   = new java.lang.StringBuilder(raw.length + 8)
    raw.foreach { c =>
      if c == '\\' || c == '*' || c == '?' then b.append('\\')
      b.append(c)
    }
    b.toString

  def nameOf(path: VfsPath): String = path.name.getOrElse("/")

  def sha256Fingerprint(blob: Array[Byte]): String =
    val digest = MessageDigest.getInstance("SHA-256").digest(blob)
    "SHA256:" + Base64.getEncoder.withoutPadding().encodeToString(digest)

  def message(t: Throwable): String =
    Option(t.getMessage).filter(_.nonEmpty).getOrElse(t.getClass.getSimpleName)

  /** Registers `action` to run when the given cancel token fires (closing a channel unblocks it). */
  def onCancel(action: () => Unit)(using c: Cancel): AutoCloseable = c match
    case token: CancelToken => token.onCancel(action)
    case _                  => () => ()

  /** Translates an SFTP status into the domain ADT; `target` names the path in the message. */
  def fromStatus(id: Int, target: String, detail: String): VfsError = id match
    case FxNoSuchFile | FxNoSuchPath | FxEof           => VfsError.NotFound(target)
    case FxPermissionDenied | FxWriteProtect           => VfsError.AccessDenied(target)
    case FxFileAlreadyExists                           => VfsError.AlreadyExists(target)
    case FxNoSpaceOnFilesystem | FxQuotaExceeded       => VfsError.NoSpace(target)
    case FxLockConflict                                => VfsError.InUse(target)
    case FxDirNotEmpty                                 => VfsError.DirectoryNotEmpty(target)
    case FxNotADirectory                               => VfsError.NotDirectory(target)
    case FxInvalidFilename                             => VfsError.InvalidName(target)
    case FxFileIsADirectory                            => VfsError.AlreadyExists(target)
    case FxOpUnsupported                               => VfsError.Unsupported(detail)
    case FxNoConnection | FxConnectionLost             => VfsError.ConnectionLost(detail)
    case _                                             => VfsError.IoFailure(s"$target: $detail")

  /** Maps any failure of an operation on a live connection. */
  def mapError(target: String, t: Throwable): VfsException = t match
    case v: VfsException => v
    case s: SftpException =>
      VfsException(fromStatus(s.id, target, message(s)), s)
    case io: IOException =>
      io.getCause match
        case s: SftpException => VfsException(fromStatus(s.id, target, message(s)), io)
        case _ =>
          io match
            case _: SocketTimeoutException => VfsException(VfsError.ConnectionLost(s"timeout: ${message(io)}"), io)
            case _: UnknownHostException   => VfsException(VfsError.ConnectionLost(s"unknown host: ${message(io)}"), io)
            case _                         => VfsException(VfsError.IoFailure(s"$target: ${message(io)}"), io)
    case j: JSchException =>
      VfsException(VfsError.ConnectionLost(message(j)), j)
    case other =>
      VfsException(VfsError.IoFailure(s"$target: ${message(other)}"), other)

  def statusOf(t: Throwable): Option[Int] = t match
    case s: SftpException => Some(s.id)
    case io: IOException  => Option(io.getCause).collect { case s: SftpException => s.id }
    case _                => None

  /** Builds a domain entry from SFTP attributes (`attrs` are lstat attributes). */
  def toEntry(name: String, attrs: SftpATTRS, linkTarget: Option[String], target: Option[SftpATTRS]): Entry =
    val flags       = attrs.getFlags
    val hasPerm     = (flags & SftpATTRS.SSH_FILEXFER_ATTR_PERMISSIONS) != 0
    val hasSize     = (flags & SftpATTRS.SSH_FILEXFER_ATTR_SIZE) != 0
    val hasTime     = (flags & SftpATTRS.SSH_FILEXFER_ATTR_ACMODTIME) != 0
    val kind =
      if !hasPerm then EntryKind.File
      else if attrs.isLink then EntryKind.Symlink
      else if attrs.isDir then EntryKind.Directory
      else if attrs.isReg then EntryKind.File
      else EntryKind.Other
    val dirTarget = kind == EntryKind.Symlink && target.exists(_.isDir)
    val permissions =
      if !hasPerm then None
      else
        val s = attrs.getPermissionsString
        Some(if s.length == 10 then s.substring(1) else s)
    val size =
      if kind == EntryKind.Directory || dirTarget then None
      else if kind == EntryKind.Symlink then target.map(_.getSize).orElse(Option.when(hasSize)(attrs.getSize))
      else Option.when(hasSize)(attrs.getSize)
    Entry(
      name = name,
      kind = kind,
      size = size,
      modified = Option.when(hasTime)(Instant.ofEpochSecond(Integer.toUnsignedLong(attrs.getMTime))),
      attributes = EntryAttributes(
        hidden = name.startsWith("."),
        readOnly = hasPerm && (attrs.getPermissions & 0x80) == 0,
        directoryTarget = dirTarget,
        posixPermissions = permissions
      ),
      linkTarget = linkTarget
    )

  def isSelfOrParent(name: String): Boolean = name == "." || name == ".."

  /** Entry for a listed or stat'ed object; symlinks get their target via readlink and stat. */
  def describe(ch: ChannelSftp, path: VfsPath, name: String, attrs: SftpATTRS): Entry =
    if attrs.isLink then
      val q      = quoted(path)
      val link   = try Some(ch.readlink(q)) catch case _: SftpException => None
      val target = try Some(ch.stat(q)) catch case _: SftpException => None
      toEntry(name, attrs, link, target)
    else toEntry(name, attrs, None, None)
