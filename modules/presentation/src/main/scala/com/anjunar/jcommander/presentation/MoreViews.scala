package com.anjunar.jcommander.presentation

import java.nio.file.Files
import java.time.{Instant, ZoneId}
import java.time.format.{DateTimeFormatter, FormatStyle}
import java.util.Locale
import scala.util.control.NonFatal

import com.anjunar.jcommander.core.*
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.{Pty, TerminalService}
import com.anjunar.jcommander.state.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.Instance
import com.anjunar.scalaee.json.mapper.annotation.JsonTypeName
import com.anjunar.scalaee.property.{
  ListProperty,
  Property,
  ReadOnlyListProperty,
  ReadOnlyProperty,
  Subscription,
  computed
}
import com.anjunar.scalaee.reflection.annotation.reflect

// --- shared helpers ---------------------------------------------------------------------------------

/** Runs an action on the app thread once `millis` passed without a newer request (§7.4 "treibt"). */
private[presentation] final class Debounce(tasks: Tasks, millis: Long):
  private var pending = Option.empty[CancelToken]

  def apply(action: () => Unit): Unit =
    pending.foreach(_.cancel())
    pending = Some(tasks.run { cancel =>
      val until = System.nanoTime() + millis * 1_000_000L
      while System.nanoTime() < until do
        cancel.check()
        Thread.sleep(15)
      cancel.check()
    } {
      case Right(()) =>
        pending = None
        action()
      case Left(_) => ()
    })

  def cancel(): Unit =
    pending.foreach(_.cancel())
    pending = None

private[presentation] object ViewSupport:
  def javaLocale(store: StateStore): Locale =
    GeneralSettings.formatLocale(store.state.settings.get.general.get.locale.get)

  def formatDate(instant: Instant, locale: Locale): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(locale).withZone(ZoneId.systemDefault()).format(instant)

  def literal(text: String): Message = Message.of("text.literal", "text" -> text)

  def folderItem(location: Location): Item =
    Item(location, Entry(location.path.name.getOrElse(location.displayString), EntryKind.Directory, None, None))

/** The entry under the cursor of the active panel, unless that is the follower's own panel: then the
  * last one stays (§7.4 "folgt").
  */
private[presentation] final class CursorFollower(panel: PanelContext, workspace: () => Workspace):
  private val subjectOf = Property(Option.empty[Item])
  val subject: ReadOnlyProperty[Option[Item]] = subjectOf

  private val followed: ReadOnlyProperty[Option[Item]] = computed {
    val active = workspace().activePanel()
    val other = active.filterNot(_.panelId == panel.panelId)
      .orElse(workspace().targetPanel().filterNot(_.panelId == panel.panelId))
    other.flatMap(_.activeView()).flatMap(_.capability[HasSelection]).flatMap(_.cursor())
  }

  private val subscription: Subscription = followed.onChange { (_, next) =>
    next.foreach(item => if !subjectOf.get.exists(_.location == item.location) then subjectOf.set(Some(item)))
  }
  followed.get.foreach(item => subjectOf.set(Some(item)))

  def close(): Unit = subscription.close()

// --- tree (§7.6) ------------------------------------------------------------------------------------

/** Persistent state of a `tree` tab: the folder under the cursor and whether it drives a list. */
@reflect
@JsonTypeName("tree")
final class FolderTreeState extends ViewState:
  val location = Property[Location](Location.home)
  val drives   = Property[Boolean](true)

/** A folder in the tree; equal by location so a reload keeps the expansion. */
final class FolderNode(val location: Location, val label: String):
  override def equals(other: Any): Boolean = other match
    case node: FolderNode => node.location == location
    case _                => false
  override def hashCode: Int = location.hashCode
  override def toString: String = label

object FolderNode:
  def apply(location: Location, label: String): FolderNode = new FolderNode(location, label)

  def of(location: Location): FolderNode =
    val label = location.path.name match
      case Some(_) => location.name
      case None    => location.displayString
    FolderNode(location, label)

/** View-model of the folder tree (§7.6). Its selection is the folder under the cursor, without marks;
  * as a driving view it navigates the target list shortly after the cursor stops (§7.4).
  */
final class FolderTreeModel(
    val state: FolderTreeState,
    val panel: PanelContext,
    stateStore: StateStore,
    vfs: Vfs,
    tasks: Tasks,
    changeBus: VfsChangeBus,
    workspace: () => Workspace
) extends View, HasLocation, HasSelection, Navigable, TransferTarget, Refreshable:

  private val busyOf     = Property(0)
  private val revisionOf = Property(0L)
  private val changedOf  = Property(Option.empty[Location])
  private val markedOf   = ListProperty[Item]()
  private val drive      = new Debounce(tasks, 220)
  private var closed     = false

  override val kind: ViewKindId                     = ViewKindId.Tree
  override val location: ReadOnlyProperty[Location] = state.location
  override val loading: ReadOnlyProperty[Boolean]   = computed { busyOf() > 0 }
  override val title: ReadOnlyProperty[String]      = computed { state.location().name }
  override val caption: ReadOnlyProperty[Message]   = computed { Message.of("caption.tree", "name" -> state.location().name) }
  override val summary: ReadOnlyProperty[Message]   = computed { ViewSupport.literal(state.location().displayString) }
  override val marked: ReadOnlyListProperty[Item]   = markedOf

  /** The root folder shown; a location on another drive or provider replaces it. */
  val root: ReadOnlyProperty[FolderNode] = computed { FolderNode.of(state.location().rootLocation) }

  /** Increases on refresh: the renderer reloads the loaded folders. */
  val revision: ReadOnlyProperty[Long] = revisionOf

  /** A folder whose children changed (§6.5); the renderer reloads just that node. */
  val changed: ReadOnlyProperty[Option[Location]] = changedOf

  override val cursor: ReadOnlyProperty[Option[Item]] = computed { Some(ViewSupport.folderItem(state.location())) }

  override def effective: Seq[Item] =
    // The root of a drive is no entry that can be copied or deleted.
    cursor.get.filter(_.location.parent.isDefined).toSeq

  override def targetLocation: Location = state.location.get

  /** The path from the root to `location`, for revealing it in the tree. */
  def pathTo(location: Location): Seq[FolderNode] =
    Iterator.iterate(Option(location))(_.flatMap(_.parent)).takeWhile(_.isDefined).flatten.toVector.reverse
      .dropWhile(_ != location.rootLocation).map(FolderNode.of)

  override def navigate(to: Location, focus: Option[String] = None): Unit =
    if !closed && to != state.location.get then
      state.location.set(to)
      stateStore.scheduleSave()

  /** The cursor moved in the tree. */
  def select(node: FolderNode): Unit =
    if !closed && node.location != state.location.get then
      state.location.set(node.location)
      stateStore.scheduleSave()
      if state.drives.get then drive(() => driveTarget(node.location))

  private def driveTarget(to: Location): Unit =
    if !closed && state.location.get == to then
      workspace().targetPanel.get.flatMap(_.activeView.get)
        .filterNot(_.kind == ViewKindId.Tree)
        .flatMap(_.capability[Navigable])
        .foreach(_.navigate(to))

  /** Loads the subfolders of `node`; `deliver` runs on the app thread. A hidden folder on the way to
    * the current location is listed anyway: otherwise the tree could not reveal it and would move
    * the cursor (and a driven list) to the last visible ancestor.
    */
  def children(node: FolderNode)(deliver: Seq[FolderNode] => Unit): Unit =
    val showHidden = stateStore.state.settings.get.panels.get.showHidden.get
    val onTheWay   = pathTo(state.location.get).iterator.map(_.location).toSet
    busyOf.modify(_ + 1)
    tasks.run { cancel =>
      given Cancel = cancel
      vfs.listAll(node.location).iterator
        .filter(entry => entry.isDirectory && (showHidden || !entry.attributes.hidden || onTheWay(node.location / entry.name)))
        .map(entry => FolderNode(node.location / entry.name, entry.name))
        .toVector
        .sortBy(_.label.toLowerCase(Locale.ROOT))
    } { result =>
      busyOf.modify(count => math.max(0, count - 1))
      result match
        case Right(nodes) => deliver(nodes)
        case Left(error) =>
          deliver(Nil)
          if error != VfsError.Cancelled && node.location == state.location.get then panel.reportError(error)
    }

  def isLeaf(node: FolderNode): Boolean = false

  override def refresh(): Unit = if !closed then revisionOf.modify(_ + 1)

  private val changes: AutoCloseable = changeBus.subscribe { event =>
    if !closed then
      event.kind match
        case ChangeKind.Refreshed => changedOf.set(Some(event.location))
        case _                    => event.location.parent.foreach(parent => changedOf.set(Some(parent)))
  }

  override def close(): Unit =
    if !closed then
      closed = true
      drive.cancel()
      changes.close()

@ApplicationScoped
class FolderTreeViewKind(
    stateStore: StateStore,
    vfs: Vfs,
    tasks: Tasks,
    changeBus: VfsChangeBus,
    workspaces: Instance[Workspace]
) extends ViewKind:
  override val id: ViewKindId                    = ViewKindId.Tree
  override val stateClass: Class[? <: ViewState] = classOf[FolderTreeState]

  override def newState(start: Option[Location]): ViewState =
    val state = new FolderTreeState
    start.filterNot(_.root.isInstanceOf[RootRef.Virtual]).foreach(state.location.set)
    state

  override def open(state: ViewState, panel: PanelContext): View =
    new FolderTreeModel(state.asInstanceOf[FolderTreeState], panel, stateStore, vfs, tasks, changeBus, () => workspaces.get)

// --- quick view (§7.2, §10) -------------------------------------------------------------------------

@reflect
@JsonTypeName("quickview")
final class QuickViewState extends ViewState

/** Follows the cursor of the active panel; the renderer embeds the viewer for the file. */
final class QuickViewModel(val panel: PanelContext, workspace: () => Workspace) extends View:
  private val follower = new CursorFollower(panel, workspace)

  val subject: ReadOnlyProperty[Option[Item]] = follower.subject

  override val kind: ViewKindId                   = ViewKindId.QuickView
  override val loading: ReadOnlyProperty[Boolean] = Property(false)
  override val title: ReadOnlyProperty[String]    = computed { subject().fold("")(_.name) }
  override val caption: ReadOnlyProperty[Message] = computed { Message.of("caption.quickView", "name" -> subject().fold("")(_.name)) }
  override val summary: ReadOnlyProperty[Message] = computed { ViewSupport.literal(subject().fold("")(_.location.displayString)) }

  override def close(): Unit = follower.close()

@ApplicationScoped
class QuickViewKind(workspaces: Instance[Workspace]) extends ViewKind:
  override val id: ViewKindId                    = ViewKindId.QuickView
  override val stateClass: Class[? <: ViewState] = classOf[QuickViewState]
  override def newState(start: Option[Location]): ViewState = new QuickViewState
  override def open(state: ViewState, panel: PanelContext): View = new QuickViewModel(panel, () => workspaces.get)

// --- info (§7.2) ------------------------------------------------------------------------------------

@reflect
@JsonTypeName("info")
final class InfoState extends ViewState

/** One line of the info view: what it is (`id`) and its value. */
final case class InfoFact(id: String, value: Message)

/** Properties, sizes and the volume of the entry under the cursor of the active panel. A folder's
  * size is counted in the background and shown while it grows.
  */
final class InfoModel(
    val panel: PanelContext,
    workspace: () => Workspace,
    vfs: Vfs,
    tasks: Tasks,
    stateStore: StateStore
) extends View:
  private val follower = new CursorFollower(panel, workspace)
  private val factsOf  = Property(Seq.empty[InfoFact])
  private val busyOf   = Property(false)
  private var running  = Option.empty[CancelToken]
  private var closed   = false

  val subject: ReadOnlyProperty[Option[Item]] = follower.subject
  val facts: ReadOnlyProperty[Seq[InfoFact]]  = factsOf

  override val kind: ViewKindId                   = ViewKindId.Info
  override val loading: ReadOnlyProperty[Boolean] = busyOf
  override val title: ReadOnlyProperty[String]    = computed { subject().fold("")(_.name) }
  override val caption: ReadOnlyProperty[Message] = computed { Message.of("caption.info", "name" -> subject().fold("")(_.name)) }
  override val summary: ReadOnlyProperty[Message] = computed { ViewSupport.literal(subject().fold("")(_.location.displayString)) }

  private final case class Counted(files: Long, folders: Long, bytes: Long, done: Boolean)

  private val subscription = subject.onChange((_, next) => load(next))
  load(subject.get)

  private def load(target: Option[Item]): Unit =
    running.foreach(_.cancel())
    running = None
    target match
      case None => factsOf.set(Nil)
      case Some(item) =>
        val locale = ViewSupport.javaLocale(stateStore)
        val location = item.location
        busyOf.set(true)
        running = Some(tasks.runReporting[Seq[InfoFact], Seq[InfoFact]] { (cancel, emit) =>
          given Cancel = cancel
          val entry =
            if item.isParentLink || location.path.isEmpty then ViewSupport.folderItem(location).entry
            else
              try vfs.stat(location)
              catch case NonFatal(_) => item.entry
          val base = describe(location, entry, locale)
          val volume = volumeFacts(location, locale)
          if entry.isDirectory then
            var counted = Counted(0, 0, 0, done = false)
            var last = 0L
            def report(force: Boolean): Unit =
              val now = System.nanoTime()
              if force || now - last > 150_000_000L then
                last = now
                emit(base ++ sizeFacts(counted, locale) ++ volume)
            def walk(folder: Location): Unit =
              val entries =
                try vfs.listAll(folder)
                catch
                  case error: VfsException if error.error == VfsError.Cancelled => throw error
                  case NonFatal(_) => Vector.empty
              entries.foreach { child =>
                cancel.check()
                if child.kind == EntryKind.Directory then
                  counted = counted.copy(folders = counted.folders + 1)
                  walk(folder / child.name)
                else if child.kind != EntryKind.Symlink || !child.isDirectory then
                  counted = counted.copy(files = counted.files + 1, bytes = counted.bytes + child.size.getOrElse(0L))
              }
              report(force = false)
            report(force = true)
            walk(location)
            counted = counted.copy(done = true)
            base ++ sizeFacts(counted, locale) ++ volume
          else base ++ volume
        }(
          partial => if !closed then factsOf.set(partial),
          {
            case Right(all) if !closed =>
              running = None
              Property.batch {
                factsOf.set(all)
                busyOf.set(false)
              }
            case Left(error) if !closed && error != VfsError.Cancelled =>
              running = None
              Property.batch {
                factsOf.set(Seq(InfoFact("error", error.toMessage)))
                busyOf.set(false)
              }
            case _ => ()
          }
        ))

  private def describe(location: Location, entry: Entry, locale: Locale): Seq[InfoFact] =
    val kind =
      if entry.kind == EntryKind.Symlink then Message.of("info.type.link")
      else if entry.isDirectory then Message.of("info.type.folder")
      else if entry.extension.isEmpty then Message.of("info.type.file")
      else Message.of("info.type.fileOf", "extension" -> entry.extension.toUpperCase(Locale.ROOT))
    val size =
      if entry.isDirectory then Nil
      else entry.size.toSeq.map(bytes => InfoFact("size", ViewSupport.literal(bytesText(bytes, locale))))
    val attributes = entry.attributes.flagsString(entry.kind)
    Seq(
      InfoFact("name", ViewSupport.literal(entry.name)),
      InfoFact("folder", ViewSupport.literal(location.parent.fold("–")(_.displayString))),
      InfoFact("type", kind)
    ) ++ size ++
      entry.modified.toSeq.map(at => InfoFact("modified", ViewSupport.literal(ViewSupport.formatDate(at, locale)))) ++
      Option(attributes).filter(_.nonEmpty).toSeq.map(flags => InfoFact("attributes", ViewSupport.literal(flags))) ++
      entry.attributes.posixPermissions.toSeq.map(perms => InfoFact("permissions", ViewSupport.literal(perms))) ++
      entry.linkTarget.toSeq.map(target => InfoFact("link", ViewSupport.literal(target)))

  private def sizeFacts(counted: Counted, locale: Locale): Seq[InfoFact] =
    Seq(
      InfoFact("size", ViewSupport.literal(bytesText(counted.bytes, locale))),
      InfoFact(
        "contents",
        Message.of(if counted.done then "info.contents" else "info.counting", "files" -> counted.files, "folders" -> counted.folders)
      )
    )

  private def volumeFacts(location: Location, locale: Locale): Seq[InfoFact] =
    vfs.localPath(location).flatMap { path =>
      try
        val store = Files.getFileStore(path)
        val total = store.getTotalSpace
        val free  = store.getUsableSpace
        val name  = Option(store.name()).filter(_.nonEmpty).getOrElse(store.toString)
        Some(Seq(
          InfoFact("volume", ViewSupport.literal(s"$name (${store.`type`()})")),
          InfoFact(
            "free",
            Message.of(
              "info.free",
              "free" -> RowFormatting.formatBytes(free, locale),
              "total" -> RowFormatting.formatBytes(total, locale),
              "percent" -> (if total > 0 then math.round(free * 100.0 / total) else 0L)
            )
          )
        ))
      catch case NonFatal(_) => None
    }.getOrElse(Nil)

  private def bytesText(bytes: Long, locale: Locale): String =
    val exact = java.text.NumberFormat.getIntegerInstance(locale).format(bytes)
    if bytes < 1024 then s"$exact B" else s"${RowFormatting.formatBytes(bytes, locale)} ($exact B)"

  override def close(): Unit =
    if !closed then
      closed = true
      running.foreach(_.cancel())
      subscription.close()
      follower.close()

@ApplicationScoped
class InfoViewKind(workspaces: Instance[Workspace], vfs: Vfs, tasks: Tasks, stateStore: StateStore) extends ViewKind:
  override val id: ViewKindId                    = ViewKindId.Info
  override val stateClass: Class[? <: ViewState] = classOf[InfoState]
  override def newState(start: Option[Location]): ViewState = new InfoState
  override def open(state: ViewState, panel: PanelContext): View =
    new InfoModel(panel, () => workspaces.get, vfs, tasks, stateStore)

// --- jobs (§7.2, §6.1) ------------------------------------------------------------------------------

@reflect
@JsonTypeName("jobs")
final class JobsState extends ViewState

/** Running and finished jobs as a tab; the renderer shows the job list of the job bar. */
final class JobsModel(val panel: PanelContext, val jobs: JobManager) extends View:
  override val kind: ViewKindId                   = ViewKindId.Jobs
  override val loading: ReadOnlyProperty[Boolean] = jobs.active
  override val title: ReadOnlyProperty[String]    = Property("jobs")
  override val caption: ReadOnlyProperty[Message] = Property(Message.of("caption.jobs"))
  override val summary: ReadOnlyProperty[Message] = computed { Message.of("jobs.count", "count" -> jobs.jobs().size) }
  override def close(): Unit = ()

@ApplicationScoped
class JobsViewKind(jobs: JobManager) extends ViewKind:
  override val id: ViewKindId                    = ViewKindId.Jobs
  override val stateClass: Class[? <: ViewState] = classOf[JobsState]
  override def newState(start: Option[Location]): ViewState = new JobsState
  override def open(state: ViewState, panel: PanelContext): View = new JobsModel(panel, jobs)

// --- terminal (§11) ---------------------------------------------------------------------------------

/** Persistent state of a `terminal` tab: its folder and whether it follows the active panel. */
@reflect
@JsonTypeName("terminal")
final class TerminalState extends ViewState:
  val location = Property[Location](Location.home)
  val follow   = Property[Boolean](true)

enum TerminalStatus:
  case Idle
  case Starting
  case Running(pty: Pty)
  case Failed(message: Message)
  case Exited(code: Option[Int])

/** View-model of the embedded terminal (§11): owns the shell's pseudo terminal. With `follow` the
  * shell changes into the folder of the active panel.
  */
final class TerminalModel(
    val state: TerminalState,
    val panel: PanelContext,
    terminals: TerminalService,
    vfs: Vfs,
    tasks: Tasks,
    stateStore: StateStore,
    workspace: () => Workspace
) extends View, HasLocation, Navigable, Refreshable:

  private val statusOf = Property[TerminalStatus](TerminalStatus.Idle)
  private var closed   = false

  val status: ReadOnlyProperty[TerminalStatus] = statusOf

  override val kind: ViewKindId                      = ViewKindId.Terminal
  override val location: ReadOnlyProperty[Location]  = state.location
  override val loading: ReadOnlyProperty[Boolean]    = computed { statusOf() == TerminalStatus.Starting }
  override val title: ReadOnlyProperty[String]       = computed { state.location().name }
  override val caption: ReadOnlyProperty[Message]    = computed { Message.of("caption.terminal", "name" -> state.location().name) }
  override val summary: ReadOnlyProperty[Message]    = computed { ViewSupport.literal(state.location().displayString) }

  /** Starts the shell unless one runs; the renderer calls it with its size in cells. */
  def start(columns: Int, rows: Int): Unit =
    statusOf.get match
      case TerminalStatus.Idle | TerminalStatus.Exited(_) | TerminalStatus.Failed(_) if !closed =>
        statusOf.set(TerminalStatus.Starting)
        val folder = vfs.localPath(state.location.get).orElse(vfs.localPath(Location.home))
        tasks.run { _ =>
          folder.filter(_ => terminals.supported).flatMap(directory => terminals.openPty(directory, columns, rows))
        } {
          case Right(Some(pty)) =>
            if closed then pty.close() else statusOf.set(TerminalStatus.Running(pty))
          case Right(None) =>
            statusOf.set(TerminalStatus.Failed(VfsError.Unsupported("terminal").toMessage))
          case Left(error) =>
            statusOf.set(TerminalStatus.Failed(error.toMessage))
        }
      case _ => ()

  /** The shell ended (the renderer's reader saw the end of its output). */
  def exited(): Unit =
    statusOf.get match
      case TerminalStatus.Running(pty) =>
        val code = pty.exitCode
        pty.close()
        statusOf.set(TerminalStatus.Exited(code))
      case _ => ()

  override def refresh(): Unit =
    statusOf.get match
      case TerminalStatus.Running(_) => ()
      case _                         => start(120, 30)

  override def navigate(to: Location, focus: Option[String] = None): Unit =
    if !closed && to != state.location.get && vfs.localPath(to).isDefined then
      state.location.set(to)
      stateStore.scheduleSave()
      statusOf.get match
        case TerminalStatus.Running(pty) =>
          vfs.localPath(to).foreach(path => send(pty, TerminalModel.changeDirectory(path.toString)))
        case _ => ()

  private def send(pty: Pty, text: String): Unit =
    try
      pty.input.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      pty.input.flush()
    catch case NonFatal(_) => ()

  private val followed: ReadOnlyProperty[Option[Location]] = computed {
    workspace().activePanel().filterNot(_.panelId == panel.panelId)
      .flatMap(_.activeView())
      .filterNot(_.kind == ViewKindId.Terminal)
      .flatMap(_.capability[HasLocation])
      .map(_.location())
  }

  private val followSubscription = followed.onChange { (_, next) =>
    if state.follow.get then next.foreach(navigate(_))
  }

  override def close(): Unit =
    if !closed then
      closed = true
      followSubscription.close()
      statusOf.get match
        case TerminalStatus.Running(pty) => pty.close()
        case _                           => ()

object TerminalModel:
  private val windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")

  /** The shell command that changes into `directory` (cmd.exe on Windows, a POSIX shell elsewhere). */
  def changeDirectory(directory: String): String =
    if windows then s"cd /d \"$directory\"\r"
    else s"cd '${directory.replace("'", "'\\''")}'\n"

@ApplicationScoped
class TerminalViewKind(
    terminals: TerminalService,
    vfs: Vfs,
    tasks: Tasks,
    stateStore: StateStore,
    workspaces: Instance[Workspace]
) extends ViewKind:
  override val id: ViewKindId                    = ViewKindId.Terminal
  override val stateClass: Class[? <: ViewState] = classOf[TerminalState]

  override def newState(start: Option[Location]): ViewState =
    val state = new TerminalState
    start.filter(location => vfs.localPath(location).isDefined).foreach(state.location.set)
    state

  override def open(state: ViewState, panel: PanelContext): View =
    new TerminalModel(state.asInstanceOf[TerminalState], panel, terminals, vfs, tasks, stateStore, () => workspaces.get)
