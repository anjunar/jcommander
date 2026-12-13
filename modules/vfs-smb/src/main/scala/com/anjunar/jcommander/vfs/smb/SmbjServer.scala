package com.anjunar.jcommander.vfs.smb

import java.io.IOException
import java.time.Instant
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import com.hierynomus.msdtyp.{AccessMask, FileTime}
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.{FileBasicInformation, FileIdBothDirectoryInformation}
import com.hierynomus.mssmb2.{SMB2CreateDisposition, SMB2CreateOptions, SMB2ShareAccess, SMBApiException}
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.{SMBClient, SmbConfig}
import com.hierynomus.smbj.auth.{AuthenticationContext, NtlmAuthenticator}
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.{DiskShare, File}

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.{RemoteEndpoint, RemoteLogin}

/** Tunables of the SMB provider; tests shorten them. */
final case class SmbSettings(
    connectTimeoutSeconds: Int = 15,
    timeoutSeconds: Int = 60
)

/** [[SmbServer]] on smbj (SMB 2 and 3, NTLM sign-in, signing and encryption as the server wants them). */
private[smb] final class SmbjServer(endpoint: RemoteEndpoint, login: RemoteLogin, settings: SmbSettings) extends SmbServer:
  private val port = if endpoint.port > 0 then endpoint.port else 445

  private val config = SmbConfig
    .builder()
    .withAuthenticators(new NtlmAuthenticator.Factory())
    .withDfsEnabled(false)
    .withSocketFactory(new SmbjServer.ConnectTimeout(settings.connectTimeoutSeconds * 1000))
    .withTimeout(settings.timeoutSeconds.toLong, TimeUnit.SECONDS)
    .withSoTimeout(settings.timeoutSeconds, TimeUnit.SECONDS)
    .build()

  private val client = new SMBClient(config)
  private var connection: Connection | Null = null
  private var session: Session | Null       = null
  private val shares                        = mutable.HashMap.empty[String, DiskShare]

  /** Connects and signs in now, so a wrong password or host shows when the server is opened. */
  def connect()(using Cancel): Unit = synchronized { ensureSession() }

  private def ensureSession()(using cancel: Cancel): Session = synchronized {
    val current = session
    if current != null && connection != null && connection.nn.isConnected then current
    else
      reset()
      cancel.check()
      val opened =
        try client.connect(endpoint.host, port)
        catch case NonFatal(e) => throw SmbjServer.failure(e, s"${endpoint.host}:$port")
      connection = opened
      val signedIn =
        if endpoint.user.trim.isEmpty then
          try opened.authenticate(AuthenticationContext.guest())
          catch
            case e: SMBApiException if SmbjServer.statusOf(e) == SmbStatus.LogonFailure =>
              throw VfsException(VfsError.AuthFailed("sign-in required"), e)
        else
          val (domain, user) = SmbjServer.account(endpoint.user)
          login.login { password =>
            try Some(opened.authenticate(new AuthenticationContext(user, password.clone(), domain)))
            catch
              case e: SMBApiException if SmbjServer.statusOf(e) == SmbStatus.LogonFailure => None
              case e: SMBApiException => throw VfsException(VfsError.AuthFailed(e.getStatus.name), e)
          }
      session = signedIn
      signedIn
  }

  override def share(name: String)(using Cancel): SmbShare = synchronized {
    val disk = shares.get(name).filter(_.isConnected) match
      case Some(open) => open
      case None =>
        val connected =
          try ensureSession().connectShare(name)
          catch case NonFatal(e) => throw SmbjServer.failure(e, name)
        connected match
          case disk: DiskShare =>
            shares(name) = disk
            disk
          case other =>
            try other.close()
            catch case NonFatal(_) => ()
            throw new SmbFailure(SmbStatus.NotFound, s"$name is no disk share")
    new SmbjShare(disk, name)
  }

  override def reset(): Unit = synchronized {
    shares.values.foreach(share => SmbjServer.quietly(share.close()))
    shares.clear()
    val s = session
    if s != null then SmbjServer.quietly(s.close())
    session = null
    val c = connection
    if c != null then SmbjServer.quietly(c.close(true))
    connection = null
  }

  override def close(): Unit = synchronized {
    reset()
    SmbjServer.quietly(client.close())
  }

private[smb] object SmbjServer:
  /** Sockets that give up connecting after `millis` (smbj itself waits as long as the system does). */
  final class ConnectTimeout(millis: Int) extends javax.net.SocketFactory:
    private def connected(address: java.net.InetSocketAddress, local: Option[java.net.InetSocketAddress]): java.net.Socket =
      val socket = new java.net.Socket()
      try
        local.foreach(socket.bind)
        socket.connect(address, millis)
        socket
      catch
        case e: Throwable =>
          quietly(socket.close())
          throw e
    override def createSocket(): java.net.Socket = new java.net.Socket()
    override def createSocket(host: String, port: Int): java.net.Socket =
      connected(new java.net.InetSocketAddress(host, port), None)
    override def createSocket(host: String, port: Int, localHost: java.net.InetAddress, localPort: Int): java.net.Socket =
      connected(new java.net.InetSocketAddress(host, port), Some(new java.net.InetSocketAddress(localHost, localPort)))
    override def createSocket(host: java.net.InetAddress, port: Int): java.net.Socket =
      connected(new java.net.InetSocketAddress(host, port), None)
    override def createSocket(host: java.net.InetAddress, port: Int, localHost: java.net.InetAddress, localPort: Int): java.net.Socket =
      connected(new java.net.InetSocketAddress(host, port), Some(new java.net.InetSocketAddress(localHost, localPort)))

  def quietly(action: => Unit): Unit =
    try action
    catch case NonFatal(_) => ()

  /** `DOMAIN\user` → (`DOMAIN`, `user`); `user` and `user@domain` sign in without a domain. */
  def account(raw: String): (String, String) =
    val trimmed = raw.trim
    trimmed.indexOf('\\') match
      case -1 => ("", trimmed)
      case i  => (trimmed.substring(0, i), trimmed.substring(i + 1))

  private val QuotaExceeded       = 0xc0000044L
  private val WrongPassword       = 0xc000006aL
  private val MediaWriteProtected = 0xc00000a2L

  def statusOf(e: SMBApiException): SmbStatus =
    import NtStatus.*
    e.getStatus match
      case STATUS_OBJECT_NAME_NOT_FOUND | STATUS_OBJECT_PATH_NOT_FOUND | STATUS_NO_SUCH_FILE | STATUS_BAD_NETWORK_NAME |
          STATUS_NOT_FOUND | STATUS_DELETE_PENDING | STATUS_FILE_DELETED | STATUS_BAD_NETWORK_PATH =>
        SmbStatus.NotFound
      case STATUS_ACCESS_DENIED | STATUS_CANNOT_DELETE | STATUS_PRIVILEGE_NOT_HELD => SmbStatus.AccessDenied
      case STATUS_OBJECT_NAME_COLLISION | STATUS_FILE_IS_A_DIRECTORY             => SmbStatus.Exists
      case STATUS_DIRECTORY_NOT_EMPTY                                            => SmbStatus.NotEmpty
      case STATUS_NOT_A_DIRECTORY                                                => SmbStatus.NotDirectory
      case STATUS_SHARING_VIOLATION | STATUS_FILE_LOCK_CONFLICT | STATUS_LOCK_NOT_GRANTED | STATUS_FILES_OPEN =>
        SmbStatus.InUse
      case STATUS_DISK_FULL                                         => SmbStatus.NoSpace
      case STATUS_OBJECT_NAME_INVALID | STATUS_NAME_TOO_LONG        => SmbStatus.InvalidName
      case STATUS_LOGON_FAILURE                                     => SmbStatus.LogonFailure
      case STATUS_NETWORK_NAME_DELETED | STATUS_NETWORK_SESSION_EXPIRED | STATUS_USER_SESSION_DELETED |
          STATUS_CONNECTION_DISCONNECTED | STATUS_CONNECTION_RESET =>
        SmbStatus.Connection
      case _ =>
        e.getStatusCode match
          case QuotaExceeded       => SmbStatus.NoSpace
          case WrongPassword       => SmbStatus.LogonFailure
          case MediaWriteProtected => SmbStatus.AccessDenied
          case _                   => SmbStatus.Other

  /** Any failure of smbj as an [[SmbFailure]]; transport problems are `Connection`. */
  def failure(e: Throwable, target: String): Throwable = e match
    case v: VfsException    => v
    case f: SmbFailure      => f
    case a: SMBApiException => new SmbFailure(statusOf(a), s"$target: ${a.getStatus.name}", a)
    case t: TransportException => new SmbFailure(SmbStatus.Connection, s"$target: ${message(t)}", t)
    case io: IOException       => new SmbFailure(SmbStatus.Connection, s"$target: ${message(io)}", io)
    case r: SMBRuntimeException =>
      Iterator.iterate[Throwable | Null](r.getCause)(c => if c == null then null else c.getCause).takeWhile(_ != null).take(6)
        .collectFirst { case a: SMBApiException => a; case t: TransportException => t; case io: IOException => io } match
        case Some(cause) => failure(cause, target)
        case None        => new SmbFailure(SmbStatus.Connection, s"$target: ${message(r)}", r)
    case other => new SmbFailure(SmbStatus.Other, s"$target: ${message(other)}", other)

  def message(t: Throwable): String = Option(t.getMessage).filter(_.nonEmpty).getOrElse(t.getClass.getSimpleName)

  def infoOf(name: String, attributes: Long, size: Long, modified: FileTime | Null): SmbInfo =
    def has(flag: FileAttributes): Boolean = (attributes & flag.getValue) != 0
    SmbInfo(
      name = name,
      directory = has(FileAttributes.FILE_ATTRIBUTE_DIRECTORY),
      size = size,
      modified = Option(modified).map(t => Instant.ofEpochMilli(t.toEpochMillis)).filter(_.toEpochMilli > 0),
      hidden = has(FileAttributes.FILE_ATTRIBUTE_HIDDEN) || name.startsWith("."),
      readOnly = has(FileAttributes.FILE_ATTRIBUTE_READONLY),
      system = has(FileAttributes.FILE_ATTRIBUTE_SYSTEM),
      archive = has(FileAttributes.FILE_ATTRIBUTE_ARCHIVE)
    )

/** [[SmbShare]] on an smbj `DiskShare`. */
private[smb] final class SmbjShare(disk: DiskShare, shareName: String) extends SmbShare:
  private def guard[A](target: String)(body: => A): A =
    try body
    catch case NonFatal(e) => throw SmbjServer.failure(e, s"$shareName\\$target")

  override def list(dir: String): Vector[SmbInfo] = guard(dir) {
    disk.list(dir).asScala.toVector.filterNot(i => i.getFileName == "." || i.getFileName == "..").map {
      (i: FileIdBothDirectoryInformation) => SmbjServer.infoOf(i.getFileName, i.getFileAttributes, i.getEndOfFile, i.getLastWriteTime)
    }
  }

  override def info(path: String): SmbInfo = guard(path) {
    val all  = disk.getFileInformation(path)
    val name = if path.isEmpty then shareName else path.split('\\').last
    SmbjServer.infoOf(name, all.getBasicInformation.getFileAttributes, all.getStandardInformation.getEndOfFile,
      all.getBasicInformation.getLastWriteTime)
  }

  override def open(path: String, mode: SmbOpen): SmbFile = guard(path) {
    val (access, disposition) = mode match
      case SmbOpen.Read      => EnumSet.of(AccessMask.GENERIC_READ) -> SMB2CreateDisposition.FILE_OPEN
      case SmbOpen.CreateNew => EnumSet.of(AccessMask.GENERIC_WRITE) -> SMB2CreateDisposition.FILE_CREATE
      case SmbOpen.Overwrite => EnumSet.of(AccessMask.GENERIC_WRITE) -> SMB2CreateDisposition.FILE_OVERWRITE_IF
      case SmbOpen.Append    => EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE) -> SMB2CreateDisposition.FILE_OPEN_IF
    val share =
      if mode == SmbOpen.Read then EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE)
      else EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ)
    val file = disk.openFile(path, access, null, share, disposition, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))
    new SmbjFile(file, path)
  }

  override def mkdir(path: String): Unit = guard(path)(disk.mkdir(path))

  override def rename(from: String, to: String, replace: Boolean): Unit = guard(from) {
    val entry = disk.open(
      from,
      EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_READ),
      null,
      EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
      SMB2CreateDisposition.FILE_OPEN,
      null
    )
    try entry.rename(to, replace)
    finally SmbjServer.quietly(entry.close())
  }

  override def deleteFile(path: String): Unit = guard(path)(disk.rm(path))

  override def deleteDirectory(path: String): Unit = guard(path)(disk.rmdir(path, false))

  override def setModified(path: String, time: Instant): Unit = guard(path) {
    val current = disk.getFileInformation(path).getBasicInformation
    val written = FileTime.ofEpochMillis(time.toEpochMilli)
    disk.setFileInformation(
      path,
      new FileBasicInformation(current.getCreationTime, current.getLastAccessTime, written, current.getChangeTime, current.getFileAttributes)
    )
  }

  private final class SmbjFile(file: File, path: String) extends SmbFile:
    override def size: Long = guard(path)(file.getFileInformation.getStandardInformation.getEndOfFile)
    override def read(position: Long, buffer: Array[Byte], offset: Int, length: Int): Int =
      guard(path)(file.read(buffer, position, offset, length))
    override def write(position: Long, buffer: Array[Byte], offset: Int, length: Int): Unit = guard(path) {
      var done = 0
      while done < length do
        val n = file.write(buffer, position + done, offset + done, length - done)
        if n <= 0 then throw new SmbFailure(SmbStatus.Other, s"$shareName\\$path: nothing written")
        done += n.toInt
    }
    override def close(): Unit = guard(path)(file.close())
