package com.anjunar.jcommander.spi

import java.nio.file.Path

import com.anjunar.jcommander.domain.{Cancel, Location, Message, OperationAction, OperationDecision, OperationQuestion, VolumeKind}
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

@reflect
trait VolumeService extends PlatformBackend:
  def roots(): Seq[VolumeInfo]

@reflect
trait ShellService extends PlatformBackend:
  def supported: Boolean
  def openDefault(path: Path): Unit
  def showProperties(path: Path): Boolean

@reflect
trait TerminalService extends PlatformBackend:
  def supported: Boolean
  def openExternal(directory: Path): Unit

@reflect
trait TrashService extends PlatformBackend:
  def supported: Boolean
  def moveToTrash(path: Path): Unit

@reflect
trait DirectoryWatcher extends PlatformBackend:
  def watch(directory: Location)(onChange: () => Unit)(using Cancel): Unit

final case class ClipboardFiles(locations: Vector[Location], move: Boolean)

@reflect
trait FileClipboard:
  def read(): Option[ClipboardFiles]
  def write(files: ClipboardFiles): Boolean

/** Settings snapshot edited through the Settings dialog in Phase 1. */
final case class SettingsEdit(
    locale: String,
    theme: String,
    showHidden: Boolean,
    foldersFirst: Boolean,
    restoreSession: Boolean
)

enum FavoriteChoice:
  case ToggleCurrent
  case NavigateTo(location: Location)

/** UI-free dialog and user-prompt port (§6.4). */
@reflect
trait Interaction:
  def showError(title: Message, detail: Message): Unit
  def showInfo(title: Message, detail: Message): Unit
  def confirm(title: Message, prompt: Message): Boolean
  def askText(title: Message, prompt: Message, initial: String): Option[String]

  /** Destination prompt of F5/F6: the raw path text the user confirmed. Rich UIs show the sources and
    * the route; the default falls back to a plain text prompt.
    */
  def chooseDestination(title: Message, sources: Seq[Location], initial: Location): Option[String] =
    askText(title, Message.of("operation.destination", "count" -> sources.size), initial.displayString)

  def chooseVolume(title: Message, volumes: Seq[VolumeInfo]): Option[Location]

  /** Root picker of one panel: rich UIs open it at that panel's drive button and mark the panel's
    * current location; the default falls back to [[chooseVolume]].
    */
  def chooseRoot(panelId: String, current: Option[Location], volumes: Seq[VolumeInfo]): Option[Location] =
    chooseVolume(Message.of("dialog.roots.title"), volumes)

  def chooseFavorite(favorites: Seq[(String, Location)]): Option[FavoriteChoice]
  def editSettings(current: SettingsEdit, supportedLocales: Seq[String]): Option[SettingsEdit]
  def decideOperation(question: OperationQuestion): OperationDecision =
    OperationDecision(OperationAction.Abort)
