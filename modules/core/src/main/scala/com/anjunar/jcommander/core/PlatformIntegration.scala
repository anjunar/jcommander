package com.anjunar.jcommander.core

import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.{ReadOnlyProperty, Subscription, computed}
import com.anjunar.scalaee.reflection.annotation.reflect

/** Where the mouse pointer is on screen, for menus opened by key (§8.3); the UI implements it. */
@reflect
trait PointerPosition:
  def screenPosition: Option[(Double, Double)]

/** What the program's windows know for the desktop integration; the UI implements it. */
@reflect
trait DesktopPresence:
  /** Whether one of the program's windows has the keyboard focus. */
  def focused: Boolean

  /** The message in the language of the UI. */
  def text(message: Message): String

/** Shift+F10: the context menu of the operating system for the selected local entries (§8.3). */
@Singleton
class ShellCommands(shells: ShellService, vfs: Vfs, tasks: Tasks, pointer: PointerPosition) extends CommandSet:
  override def applicable(id: String, workspace: Workspace): Option[ReadOnlyProperty[Boolean]] =
    Option.when(id == "file.contextMenu")(Applicable.entries(workspace))

  override def offered(id: String): Boolean = id != "file.contextMenu" || shells.hasContextMenu

  @Command("file.contextMenu")
  def contextMenu(selection: HasSelection, workspace: Workspace): Unit =
    val items = selection.effective.filterNot(_.isParentLink)
    val paths = items.flatMap(item => vfs.localPath(item.location)).toVector
    if !shells.supported || paths.isEmpty || paths.size != items.size then
      workspace.postNotice(VfsError.Unsupported("context menu").toMessage)
    else
      val (x, y) = pointer.screenPosition.getOrElse((240.0, 240.0))
      tasks.run(_ => shells.showContextMenu(paths, x, y)) {
        case Right(true)  => ()
        case Right(false) => workspace.postNotice(VfsError.Unsupported("context menu").toMessage)
        case Left(error)  => workspace.postNotice(error.toMessage)
      }

/** Starts the integrations that watch the jobs: elevation after "access denied" (§6.4), the
  * progress of the taskbar button (§5.2) and a desktop notification when a file operation ends while
  * no JCommander window has the focus. Installed once by the application.
  */
@ApplicationScoped
class PlatformIntegration(
    jobs: JobManager,
    elevation: ElevationService,
    window: WindowIntegration,
    interaction: Interaction,
    vfs: Vfs,
    tasks: Tasks,
    changes: VfsChangeBus,
    presence: DesktopPresence
):
  @volatile private var lastReported: Option[(TaskbarState, Long, Long)] = None

  def install(windowTitle: String): AutoCloseable =
    val finished = jobs.onFinished { job =>
      notifyEnded(job)
      offerElevation(job)
    }
    val progress = taskbarProgress(windowTitle)
    () =>
      finished.close()
      progress.close()
      if window.supported then report(windowTitle, (TaskbarState.None, 0L, 0L))

  // --- notification (§5.2) ---

  private def notifyEnded(job: OperationJob): Unit =
    if window.supported && job.state.get != JobState.Cancelled && !presence.focused then
      val title = presence.text(Message.of(s"command.${job.request.commandId}"))
      val body = job.error.get match
        case Some(error) => presence.text(error.toMessage)
        case None        => presence.text(Message.of("notice.operationDone"))
      tasks.run { _ =>
        try window.showNotification(title, body)
        catch case NonFatal(_) => false
      }(_ => ())

  // --- elevation (§6.4) ---

  private def offerElevation(job: OperationJob): Unit =
    val denied = job.error.get.exists {
      case VfsError.AccessDenied(_) => true
      case _                        => false
    }
    if denied && elevation.supported then
      PlatformIntegration.elevated(job.request, vfs).foreach { operation =>
        if interaction.confirm(Message.of(s"command.${job.request.commandId}"), Message.of("elevation.ask")) then
          tasks.run(_ => elevation.run(operation)) {
            case Right(()) => touched(job.request).foreach(location => changes.publish(VfsChanged(location, ChangeKind.Refreshed)))
            case Left(error) => interaction.showError(Message.of("dialog.error.title"), error.toMessage)
          }
      }

  private def touched(request: OperationRequest): Seq[Location] = request match
    case OperationRequest.Transfer(sources, directory, move, _) =>
      directory +: (if move then sources.flatMap(_.parent).distinct else Nil)
    case OperationRequest.Rename(source, _)    => source.parent.toSeq
    case OperationRequest.Create(directory, _, _) => Seq(directory)
    case OperationRequest.Remove(sources, _)   => sources.flatMap(_.parent).distinct
    case OperationRequest.Sync(copies, removals, _) =>
      (copies.map(_._2) ++ removals).flatMap(_.parent).distinct
    case OperationRequest.Relocate(moves, _) =>
      moves.flatMap((from, to) => from.parent.toSeq ++ to.parent).distinct
    case OperationRequest.Restore(entries) => entries.flatMap(_._1.parent).distinct

  // --- taskbar (§5.2) ---

  private def taskbarProgress(title: String): AutoCloseable =
    if !window.supported then () => ()
    else
      val summary = computed {
        val operations = jobs.jobs().asSeq.collect { case job: OperationJob => job }
        val running = operations.filter(_.state().active)
        if running.isEmpty then (TaskbarState.None, 0L, 0L)
        else
          val progress = running.map(_.progress())
          val total = progress.map(p => if p.totalBytes > 0 then p.totalBytes else p.totalItems).sum
          val done  = progress.map(p => if p.totalBytes > 0 then p.bytesDone else p.itemsDone).sum
          val state =
            if running.exists(_.state() == JobState.Waiting) then TaskbarState.Error
            else if running.forall(_.state() == JobState.Paused) then TaskbarState.Paused
            else if total <= 0 || running.exists(_.state() == JobState.Scanning) then TaskbarState.Indeterminate
            else TaskbarState.Normal
          (state, done, total)
      }
      val subscription: Subscription = summary.onChange((_, next) => report(title, next))
      () => subscription.close()

  private def report(title: String, value: (TaskbarState, Long, Long)): Unit =
    if !lastReported.contains(value) then
      lastReported = Some(value)
      val (state, done, total) = value
      tasks.run { _ =>
        try window.setProgress(title, state, done, total)
        catch case NonFatal(_) => ()
      }(_ => ())

object PlatformIntegration:
  /** The local operation an elevated helper can repeat; `None` for remote places and trashing. */
  def elevated(request: OperationRequest, vfs: Vfs): Option[ElevatedOperation] =
    def local(location: Location) = vfs.localPath(location)
    def all(locations: Vector[Location]) =
      val paths = locations.flatMap(local)
      Option.when(paths.nonEmpty && paths.size == locations.size)(paths)
    request match
      case OperationRequest.Transfer(sources, directory, move, None) =>
        for
          paths <- all(sources)
          target <- local(directory)
        yield if move then ElevatedOperation.Move(paths, target) else ElevatedOperation.Copy(paths, target)
      case OperationRequest.Rename(source, name) => local(source).map(ElevatedOperation.Rename(_, name))
      case OperationRequest.Create(directory, name, true) =>
        local(directory).map(path => ElevatedOperation.CreateDirectory(path.resolve(name)))
      case OperationRequest.Remove(sources, false) => all(sources).map(ElevatedOperation.Delete(_))
      case _ => None
