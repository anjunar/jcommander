package com.anjunar.jcommander.spi

import java.io.{InputStream, OutputStream}
import java.nio.file.Path

import com.anjunar.jcommander.domain.{Cancel, Entry, Location}
import com.anjunar.scalaee.reflection.annotation.reflect

// --- Directories and container access (§4.4, §9.2, §12.6) ---

/** Directories owned by the current user: configuration (next to `config.json`) and a cache for
  * temporary copies (§12.6). Both exist when returned.
  */
@reflect
trait AppDirectories:
  def configDirectory: Path
  def cacheDirectory: Path

/** A local file standing for a [[Location]]: the real file when the provider has a local path,
  * otherwise a temporary copy in the cache directory that `close()` removes (§4.5, §12.6).
  */
final class LocalFile(val path: Path, val temporary: Boolean, cleanup: () => Unit) extends AutoCloseable:
  private var closed = false
  override def close(): Unit = synchronized {
    if !closed then
      closed = true
      cleanup()
  }

/** Lets container providers (archives) reach the file they mount without knowing where it lives:
  * a container may itself sit on SFTP or inside another archive (§4.1, §4.4).
  */
@reflect
trait ContainerAccess:
  def stat(location: Location)(using Cancel): Entry
  def openLocal(location: Location)(using Cancel): LocalFile

// --- Remote profiles, host keys and secrets (§4.4 sftp, §5.2 SecretStore, §12.6) ---

enum RemoteAuth:
  case Password, Key, Agent

  def id: String = this match
    case Password => "password"
    case Key      => "key"
    case Agent    => "agent"

object RemoteAuth:
  def fromId(id: String): RemoteAuth =
    values.find(_.id.equalsIgnoreCase(Option(id).getOrElse(""))).getOrElse(Password)

/** Connection data of one remote profile, without secrets (§9.1 `remotes[]`). `protocol` is the scheme of the provider
  * (`sftp`, `webdav`, `smb`, `s3`); `tls` and `region` only concern WebDAV and S3.
  */
final case class RemoteEndpoint(
    id: String,
    host: String,
    port: Int,
    user: String,
    auth: RemoteAuth,
    keyFile: Option[String] = None,
    directory: Option[String] = None,
    protocol: String = "sftp",
    tls: Boolean = true,
    region: Option[String] = None
)

/** Read access to the profiles stored in the state tree; implemented by the core. */
@reflect
trait RemoteProfiles:
  def find(id: String): Option[RemoteEndpoint]

/** Host-key trust question (§4.4): `known` is the fingerprint remembered so far, if any — a
  * different one means the key changed.
  */
final case class HostKeyQuestion(
    host: String,
    port: Int,
    keyType: String,
    fingerprint: String,
    known: Option[String]
)

object HostKeyQuestion:
  /** `keyType` of the question for a TLS certificate the system does not trust (WebDAV, S3 over HTTPS). */
  final val TlsCertificate = "TLS"

enum HostKeyDecision:
  case Reject, AcceptOnce, AcceptAndRemember

enum SecretKind:
  /** `AccessSecret`: the secret access key of an S3 access key (the user is the access key id).
    * `Archive`: the password of an archive file (`host` is its name), which is never stored.
    */
  case Password, KeyPassphrase, AccessSecret, Archive

final case class SecretRequest(profile: String, user: String, host: String, kind: SecretKind, failedBefore: Boolean)

final case class SecretAnswer(secret: Array[Char], remember: Boolean)

/** Password vault of the operating system (§5.2). The portable backend is not supported: the user
  * is asked every time.
  */
@reflect
trait SecretStore extends PlatformBackend:
  def supported: Boolean
  def load(key: String): Option[Array[Char]]
  def store(key: String, secret: Array[Char]): Unit
  def remove(key: String): Unit

// --- Icons, elevation, window integration, native clipboard (§5.2) ---

/** Premultiplied-free ARGB pixels of a file icon. */
final case class IconImage(width: Int, height: Int, argb: Array[Int])

@reflect
trait IconService extends PlatformBackend:
  def supported: Boolean

  /** Icon of a file or folder; `path` is the real file when local (shell icons may differ per
    * file, e.g. executables), otherwise only the name's extension counts.
    */
  def iconFor(path: Option[Path], name: String, directory: Boolean, size: Int): Option[IconImage]

/** A local operation repeated with elevated rights after "access denied" (§6.4). */
enum ElevatedOperation:
  case Copy(sources: Vector[Path], directory: Path)
  case Move(sources: Vector[Path], directory: Path)
  case Delete(sources: Vector[Path])
  case CreateDirectory(path: Path)
  case Rename(source: Path, name: String)

@reflect
trait ElevationService extends PlatformBackend:
  def supported: Boolean

  /** Runs the operation with elevated rights; throws a `VfsException` on failure or refusal. */
  def run(operation: ElevatedOperation): Unit

enum TaskbarState:
  case None, Indeterminate, Normal, Paused, Error

@reflect
trait WindowIntegration extends PlatformBackend:
  def supported: Boolean

  /** Progress of the main window's taskbar button; the window is found by its title. */
  def setProgress(windowTitle: String, state: TaskbarState, done: Long, total: Long): Unit

  /** A desktop notification (Linux: `org.freedesktop.Notifications`); `false` when the system has
    * none for this program.
    */
  def showNotification(summary: String, body: String): Boolean = false

/** System clipboard for file lists including "cut" (Windows: `CF_HDROP` + "Preferred DropEffect").
  * The JavaFX clipboard is the fallback when no native backend is supported.
  */
@reflect
trait NativeFileClipboard extends PlatformBackend:
  def supported: Boolean
  def read(): Option[(Vector[Path], Boolean)]
  def write(paths: Vector[Path], move: Boolean): Boolean

// --- Pseudo terminal for the embedded terminal (§11) ---

/** A running shell attached to a pseudo terminal (ConPTY, `forkpty`) or, portably, to pipes. */
trait Pty extends AutoCloseable:
  /** Bytes the shell writes (UTF-8 with VT sequences). */
  def output: InputStream

  /** Keyboard input for the shell. */
  def input: OutputStream

  /** Whether this is a real pseudo terminal; pipes neither echo nor understand resize. */
  def interactive: Boolean

  def resize(columns: Int, rows: Int): Unit
  def isAlive: Boolean
  def exitCode: Option[Int]
