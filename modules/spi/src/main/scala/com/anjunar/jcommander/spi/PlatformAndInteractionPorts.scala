package com.anjunar.jcommander.spi

import java.nio.file.Path
import java.time.Instant

import com.anjunar.jcommander.domain.{Cancel, Location, Message, OperationAction, OperationDecision, OperationQuestion, TrashProgress, VolumeKind}
import com.anjunar.scalaee.reflection.annotation.reflect

/** Abstraction over the single UI/Property-Graph thread (§3, §12.3). Enables deterministic
  * headless testing of `core` and `presentation` without starting a JavaFX toolkit.
  */
@reflect
trait AppThread:
  def isAppThread: Boolean
  def execute(task: () => Unit): Unit

  def runOrEnqueue(task: () => Unit): Unit =
    if isAppThread then task() else execute(task)

/** A root offered by the root picker. `label` is the volume's own name ("System", "USB-Stick") and
  * may be empty; the root itself (drive letter, path) comes from `location`.
  */
final case class VolumeInfo(
    location: Location,
    label: String,
    kind: VolumeKind,
    totalBytes: Option[Long] = None,
    freeBytes: Option[Long] = None
)

/** A saved server connection offered by the root picker: its name, where it connects to
  * ("user@host:port") and the folder it opens in.
  */
final case class ServerInfo(name: String, address: String, location: Location)

/** What the root picker returns: a root or server to open, or the wish for a new connection. */
enum RootChoice:
  case Open(location: Location)
  case NewConnection

@reflect
trait VolumeService extends PlatformBackend:
  def roots(): Seq[VolumeInfo]

@reflect
trait ShellService extends PlatformBackend:
  def supported: Boolean
  def openDefault(path: Path): Unit
  def showProperties(path: Path): Boolean

  /** "Open with…" chooser of the operating system; `false` when there is none. */
  def openWith(path: Path): Boolean = false

  /** Whether the system has a context menu for files that [[showContextMenu]] can open; menus leave
    * "System context menu" out otherwise.
    */
  def hasContextMenu: Boolean = false

  /** Native context menu at screen coordinates; `false` when there is none (§8.3). */
  def showContextMenu(paths: Seq[Path], screenX: Double, screenY: Double): Boolean = false

  /** Target of a shell link (`.lnk`); `None` when the file is no link or links are unknown. */
  def resolveLink(path: Path): Option[Path] = None

@reflect
trait TerminalService extends PlatformBackend:
  def supported: Boolean
  def openExternal(directory: Path): Unit

  /** Starts the user's shell in `directory` for the embedded terminal (§11); `None` when the
    * backend cannot.
    */
  def openPty(directory: Path, columns: Int, rows: Int): Option[Pty] = None

@reflect
trait TrashService extends PlatformBackend:
  def supported: Boolean
  def moveToTrash(path: Path): Unit

  /** Like [[moveToTrash]], for a trash that takes its time with a folder: it tells `progress` how far it is, and a
    * cancellation stops it while it checks the entries.
    */
  def moveToTrash(path: Path, progress: TrashProgress => Unit)(using Cancel): Unit = moveToTrash(path)

  /** Whether [[restore]] can take entries back out of this trash. */
  def restorable: Boolean = false

  /** Puts the newest entry the trash holds of `original`, trashed at `since` or later, back in its place.
    * `false` when the trash holds none (emptied, or put back already). Something standing at `original`
    * stays: `AlreadyExists`.
    */
  def restore(original: Path, since: Instant): Boolean = false

@reflect
trait DirectoryWatcher extends PlatformBackend:
  def watch(directory: Location)(onChange: () => Unit)(using Cancel): Unit

final case class ClipboardFiles(locations: Vector[Location], move: Boolean)

@reflect
trait FileClipboard:
  def read(): Option[ClipboardFiles]
  def write(files: ClipboardFiles): Boolean

/** Settings snapshot edited through the Settings dialog. */
final case class SettingsEdit(
    locale: String,
    theme: String,
    showHidden: Boolean,
    foldersFirst: Boolean,
    restoreSession: Boolean,
    iconStyle: String = "theme",
    parseLimitMb: Int = 32,
    imageLimitMb: Int = 64,
    editorLimitMb: Int = 16,
    author: String = ""
)

enum FavoriteChoice:
  case ToggleCurrent
  case NavigateTo(location: Location)

/** What the properties dialog shows of an entry (§5.2): facts in order, each an id the UI titles
  * ("name", "type", "size", "owner", …) and its value; `permissions` (`rwxr-x---`) when they can be
  * changed.
  */
final case class EntryProperties(name: String, facts: Vector[(String, Message)], permissions: Option[String] = None)

/** UI-free dialog and user-prompt port (§6.4). */
@reflect
trait Interaction:
  def showError(title: Message, detail: Message): Unit
  def showInfo(title: Message, detail: Message): Unit

  /** Shows the properties of an entry; the new permissions when they were changed and applied. */
  def showProperties(properties: EntryProperties): Option[String] =
    showInfo(Message.of("command.file.properties"), Message.of("text.literal", "text" -> properties.name))
    None
  def confirm(title: Message, prompt: Message): Boolean
  def askText(title: Message, prompt: Message, initial: String): Option[String]

  /** A question with more than two answers: `details` are listed under the prompt, the index of the chosen answer
    * comes back, nothing when the user cancels.
    */
  def choose(title: Message, prompt: Message, details: Seq[Message], answers: Seq[Message]): Option[Int] = None

  /** Pattern prompt of mark and unmark by pattern (Num+ and Num−): `recent` are the patterns used
    * before, newest first. Rich UIs offer them in a list; the default asks with the newest.
    */
  def askPattern(title: Message, prompt: Message, recent: Seq[String]): Option[String] =
    askText(title, prompt, recent.headOption.getOrElse("*.*"))

  /** Destination prompt of F5/F6: the raw path text the user confirmed. Rich UIs show the sources and
    * the route; the default falls back to a plain text prompt.
    */
  def chooseDestination(title: Message, sources: Seq[Location], initial: Location): Option[String] =
    askText(title, Message.of("operation.destination", "count" -> sources.size), initial.displayString)

  def chooseVolume(title: Message, volumes: Seq[VolumeInfo]): Option[Location]

  /** Root picker of one panel: rich UIs open it at that panel's drive button and mark the panel's
    * current location and also offer the saved `servers` and a new connection; the default falls
    * back to [[chooseVolume]].
    */
  def chooseRoot(
      panelId: String,
      current: Option[Location],
      volumes: Seq[VolumeInfo],
      servers: Seq[ServerInfo] = Nil
  ): Option[RootChoice] =
    chooseVolume(Message.of("dialog.roots.title"), volumes).map(RootChoice.Open(_))

  def chooseFavorite(favorites: Seq[(String, Location)]): Option[FavoriteChoice]
  def editSettings(current: SettingsEdit): Option[SettingsEdit]
  def decideOperation(question: OperationQuestion): OperationDecision =
    OperationDecision(OperationAction.Abort)

  /** Host-key trust dialog of remote providers (§4.4, §12.6). Called from background threads. */
  def trustHostKey(question: HostKeyQuestion): HostKeyDecision = HostKeyDecision.Reject

  /** Password or passphrase prompt of remote providers. Called from background threads. */
  def askSecret(request: SecretRequest): Option[SecretAnswer] = None
