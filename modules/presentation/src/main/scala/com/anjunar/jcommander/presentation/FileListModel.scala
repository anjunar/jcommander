package com.anjunar.jcommander.presentation

import java.text.NumberFormat
import java.time.{Instant, ZoneId}
import java.time.format.{DateTimeFormatter, FormatStyle}
import java.util.Locale
import scala.collection.mutable

import com.anjunar.jcommander.core.*
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.DirectoryWatcher
import com.anjunar.jcommander.state.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.json.mapper.annotation.JsonTypeName
import com.anjunar.scalaee.property.{
  Equality,
  ListProperty,
  MapProperty,
  Property,
  ReadOnlyListProperty,
  ReadOnlyProperty,
  Subscription,
  computed
}
import com.anjunar.scalaee.reflection.annotation.reflect

/** Persistent state of a `list` tab (`"kind": "list"` in `config.json`, §7.7, §9.1). */
@reflect
@JsonTypeName("list")
final class FileListState extends ViewState:
  val location     = Property[Location](Location.home)
  val sort         = Property[SortState](SortState())
  val cursor       = Property[Option[String]](None)
  val columnWidths = MapProperty[String, Double]()
  val columnOrder  = ListProperty[String]()
  /** `full`, `brief` or `thumbnails` (§7.2): one model, three renderers. */
  val display      = Property[String](DisplayMode.Full)

enum IconKey:
  case Parent, Folder, Symlink, File

/** Pre-formatted, immutable row value (§7.5 #2). Compared by reference identity (`Equality.reference`)
  * in `ListProperty` so `setAll` on 100k rows avoids structural equality overhead (§7.5 #7).
  *
  * @param placeText folder of an entry that lives elsewhere (search results), empty otherwise.
  * @param gitText   the Git mark of the entry (`M`, `?` …), empty outside a repository or for a clean entry.
  */
final class FileRow(
    val item: Item,
    val displayName: String,
    val kindText: String,
    val sizeText: String,
    val dateText: String,
    val attributesText: String,
    val iconKey: IconKey,
    val marked: Boolean,
    val cut: Boolean,
    val hidden: Boolean,
    val placeText: String = "",
    val gitText: String = ""
):
  def name: String          = item.name
  def isParentLink: Boolean = item.isParentLink
  def isDirectory: Boolean  = item.isDirectory

  /** Identity of the row for cursor and marks: the name, or the real location of a foreign entry. */
  def key: String = FileRow.keyOf(item)

  def withMarked(nextMarked: Boolean): FileRow =
    if marked == nextMarked then this
    else
      new FileRow(
        item = item,
        displayName = displayName,
        kindText = kindText,
        sizeText = sizeText,
        dateText = dateText,
        attributesText = attributesText,
        iconKey = iconKey,
        marked = nextMarked,
        cut = cut,
        hidden = hidden,
        placeText = placeText,
        gitText = gitText
      )

  def withGit(text: String): FileRow =
    if gitText == text then this
    else
      new FileRow(item, displayName, kindText, sizeText, dateText, attributesText, iconKey, marked, cut, hidden, placeText, text)

object FileRow:
  /** Names are unique within a folder; entries of virtual lists (search results) may share a name
    * and are told apart by their real location.
    */
  def keyOf(entry: Entry): String = entry.origin.fold(entry.name)(_.toUri)

  def keyOf(item: Item): String = keyOf(item.entry)

  /** Going up to `to` from `from` (a folder below it, also inside an archive below it): the name
    * of the entry in `to` that leads back down, so the cursor lands where the user came from.
    */
  def childToward(to: Location, from: Location): Option[String] =
    // Leave archives until `from` is on the same root as `to`; the container is then the way back.
    val onRoot = Iterator.iterate(Option(from))(_.flatMap { location =>
      location.root match
        case RootRef.Archive(container) if location.root != to.root => Some(container)
        case _                                                      => None
    }).takeWhile(_.isDefined).flatten.find(_.root == to.root)
    onRoot.flatMap { location =>
      val below = location.path.segments
      val above = to.path.segments
      Option.when(below.length > above.length && location.path.startsWith(to.path))(below(above.length))
    }

object RowFormatting:
  private val sizeUnits = Vector("B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB")

  def formatRow(
      item: Item,
      localeCode: String,
      marked: Boolean,
      cut: Boolean = false
  ): FileRow =
    val jLoc   = javaLocale(localeCode)
    val entry  = item.entry
    val parent = item.isParentLink

    val icon =
      if parent then IconKey.Parent
      else if entry.kind == EntryKind.Symlink then IconKey.Symlink
      else if item.isDirectory then IconKey.Folder
      else IconKey.File

    // Folders and files without an extension have no type of their own: the UI names them in its language.
    val kindStr =
      if parent || item.isDirectory then ""
      else entry.extension.toUpperCase(Locale.ROOT)

    val sizeStr =
      if parent || item.isDirectory then "–"
      else entry.size.fold("–")(bytes => formatBytes(bytes, jLoc))

    val dateStr = if parent then "–" else formatDate(entry.modified, localeCode)

    val flagsStr =
      if parent then "↑"
      else entry.attributes.flagsString(entry.kind)

    new FileRow(
      item = item,
      displayName = entry.name,
      kindText = kindStr,
      sizeText = sizeStr,
      dateText = dateStr,
      attributesText = flagsStr,
      iconKey = icon,
      marked = marked,
      cut = cut,
      hidden = !parent && entry.attributes.hidden,
      placeText = entry.origin.flatMap(_.parent).fold("")(_.displayString)
    )

  /** Java locale for dates and numbers under the language setting ("de", "zh-CN", "system"). */
  def javaLocale(localeCode: String): Locale = GeneralSettings.formatLocale(localeCode)

  /** Short date and time in the language of the settings; `–` when unknown. */
  def formatDate(instant: Option[Instant], localeCode: String): String =
    instant.fold("–") { inst =>
      DateTimeFormatter
        .ofLocalizedDateTime(FormatStyle.SHORT)
        .withLocale(javaLocale(localeCode))
        .withZone(ZoneId.systemDefault())
        .format(inst)
    }

  def formatBytes(bytes: Long, locale: Locale): String =
    val safe = math.max(0L, bytes)
    var unit = sizeUnits.length - 1
    while unit > 0 && safe < math.pow(1024.0, unit) do unit -= 1
    val fmt = NumberFormat.getNumberInstance(locale)
    fmt.setMaximumFractionDigits(if unit == 0 then 0 else 1)
    s"${fmt.format(safe / math.pow(1024.0, unit))} ${sizeUnits(unit)}"

/** Pure `scala-ee-property` View-Model of the file list view — zero JavaFX on classpath (§7.5, §7.7). */
final class FileListModel(
    val state: FileListState,
    val panel: PanelContext,
    stateStore: StateStore,
    vfs: Vfs,
    tasks: Tasks,
    changeBus: VfsChangeBus,
    watcher: Option[DirectoryWatcher] = None,
    git: Option[GitStatusService] = None
) extends View,
      HasLocation,
      HasSelection,
      InlineRename,
      Navigable,
      HasHistory,
      Markable,
      Sortable,
      QuickSearchable,
      Refreshable,
      TransferTarget,
      HasDisplayMode,
      ListsItems:

  private val rowsOf      = ListProperty.from[FileRow](Nil, Equality.reference)

  override def items: Seq[Item] = rowsOf.snapshot.map(_.item)
  private val markedOf    = ListProperty[Item]()
  private val busyProp    = Property[Boolean](false)
  private val titleProp   = Property[String](state.location.get.name)
  private final case class PendingRename(location: Location, commit: String => Unit)
  private val pendingRename = Property(Option.empty[PendingRename])
  val renameLocation: ReadOnlyProperty[Option[Location]] = computed { pendingRename().map(_.location) }

  private var rawEntries: Vector[Entry]      = Vector.empty
  // A virtual root's own name (a search's label), shown as title instead of the location's name.
  private var listedTitle: Option[String]    = None
  private val markedNames                    = mutable.LinkedHashSet.empty[String]
  private var activeLoad: Option[CancelToken] = None
  private var activeSort: Option[CancelToken] = None
  // Back and forward (§ history): the folders before and after this one, with the entry that had the cursor.
  private val backStack    = mutable.ArrayBuffer.empty[(Location, Option[String])]
  private val forwardStack = mutable.ArrayBuffer.empty[(Location, Option[String])]
  private var pendingMove  = FileListModel.HistoryMove.New
  private val canBackProp    = Property(false)
  private val canForwardProp = Property(false)
  private var watched: Option[(Location, CancelToken)] = None
  // The Git marks of the folder shown, by name; none outside a repository.
  private var gitMarks: Option[(Location, Map[String, GitMark])] = None
  private var activeGit: Option[CancelToken] = None
  private val inRepositoryProp = Property(false)
  private var changedWhileLoading = false
  private var quickBuffer: String            = ""
  private var lastQuickNanos: Long           = 0L
  private var closed                         = false

  // Writable properties bound two-way by controls via the bridge (§3.1 Rule 3, §7.7)
  val cursorIndex: Property[Int]     = Property[Int](0)
  val filter: Property[String]       = Property[String]("")
  val addressInput: Property[String] = Property[String](state.location.get.displayString)
  val columnOrder: Property[Seq[String]] = Property(state.columnOrder.snapshot)
  private val columnWidths = mutable.Map.empty[String, Property[Double]]
  private val columnSubscriptions = mutable.ArrayBuffer(
    columnOrder.onChange { (_, order) =>
      state.columnOrder.setAll(order)
      stateStore.scheduleSave()
    }
  )

  def columnWidth(id: String, default: Double): Property[Double] =
    columnWidths.getOrElseUpdate(id, {
      val width = Property(state.columnWidths.get(id).getOrElse(default))
      columnSubscriptions += width.onChange { (_, value) =>
        state.columnWidths.put(id, value)
        stateStore.scheduleSave()
      }
      width
    })

  override val kind: ViewKindId                     = ViewKindId.List
  override val location: ReadOnlyProperty[Location] = state.location
  override val loading: ReadOnlyProperty[Boolean]   = busyProp
  override val title: ReadOnlyProperty[String]      = titleProp
  val rows: ReadOnlyListProperty[FileRow]           = rowsOf
  override val marked: ReadOnlyListProperty[Item]   = markedOf

  /** Whether the folder shown lies in a Git repository: the Git column shows then. */
  val inRepository: ReadOnlyProperty[Boolean] = inRepositoryProp

  override val sort: ReadOnlyProperty[SortSpec] =
    computed {
      val ff = stateStore.state.settings().panels().foldersFirst()
      state.sort().toSpec(ff)
    }

  override val cursor: ReadOnlyProperty[Option[Item]] =
    computed {
      val list = rowsOf()
      val idx  = cursorIndex()
      if idx >= 0 && idx < list.size then Some(list(idx).item)
      else None
    }

  override val summary: ReadOnlyProperty[Message] =
    computed {
      val list       = rowsOf()
      val entryCount = if list.size > 0 && list(0).isParentLink then list.size - 1 else list.size
      val markedItems = markedOf()
      val markCount   = markedItems.size
      val markedBytes = markedItems.iterator.filterNot(_.isDirectory).flatMap(_.entry.size).sum
      if markedBytes > 0 then
        val locale = RowFormatting.javaLocale(stateStore.state.settings().general().locale())
        val size = RowFormatting.formatBytes(markedBytes, locale)
        Message.of("panel.entryCountSize", "count" -> entryCount, "marked" -> markCount, "size" -> size)
      else Message.of("panel.entryCount", "count" -> entryCount, "marked" -> markCount)
    }

  override def effective: Seq[Item] =
    if !markedOf.isEmpty then markedOf.snapshot
    else cursor.get.filterNot(_.isParentLink).toVector

  override def targetLocation: Location = state.location.get

  override val display: ReadOnlyProperty[String] = state.display

  /** The real file of a row when it is local (thumbnails, system icons). */
  def localFile(item: Item): Option[java.nio.file.Path] = vfs.localPath(item.location)

  override def showAs(mode: String): Unit =
    if state.display.get != mode then
      state.display.set(mode)
      stateStore.scheduleSave()

  override def beginRename(item: Item, commit: String => Unit): Unit =
    val listed = item.location.parent.contains(location.get) || item.entry.origin.isDefined
    if !closed && !item.isParentLink && listed then
      pendingRename.set(Some(PendingRename(item.location, commit)))

  def finishRename(location: Location, name: Option[String]): Unit =
    pendingRename.get.filter(_.location == location).foreach { edit =>
      pendingRename.set(None)
      name.foreach(edit.commit)
    }

  private val cursorSyncSub: Subscription = cursorIndex.onChange { (_, idx) =>
    if idx >= 0 && idx < rowsOf.size then
      val row = rowsOf(idx)
      val persisted = if row.isParentLink then None else Some(row.key)
      if state.cursor.get != persisted then
        state.cursor.set(persisted)
        stateStore.scheduleSave()
  }

  private val filterSub: Subscription = filter.onChange { (_, _) =>
    if !closed then recomputeRowsAsync(preserveFocus = state.cursor.get)
  }

  private val localeSub: Subscription =
    stateStore.state.settings.get.general.get.locale.onChange { (_, _) =>
      if !closed then recomputeRowsAsync(preserveFocus = cursor.get.filterNot(_.isParentLink).map(FileRow.keyOf))
    }

  private val changeBusSub: AutoCloseable = changeBus.subscribe { evt =>
    if !closed then
      val cur = state.location.get
      if evt.location == cur || evt.location.parent.contains(cur) then directoryChanged()
  }

  private def directoryChanged(): Unit =
    if busyProp.get then changedWhileLoading = true
    else refresh()

  private def watchDirectory(directory: Location): Unit =
    if !watched.exists(_._1 == directory) then
      watched.foreach(_._2.cancel())
      watched = watcher.map { backend =>
        val task = tasks.runReporting[Unit, Unit] { (cancel, emit) =>
          backend.watch(directory)(() => emit(()))(using cancel)
        }(
          _ => if state.location.get == directory then directoryChanged(),
          _ => ()
        )
        directory -> task
      }

  // Kick off initial directory load
  navigate(state.location.get, state.cursor.get)

  override def navigate(to: Location, focus: Option[String] = None): Unit =
    if closed then return
    activeLoad.foreach(_.cancel())
    activeSort.foreach(_.cancel())

    val prevLocation = state.location.get
    val changingDir  = prevLocation != to
    val settings     = stateStore.state.settings.get
    val savedSort    = stateStore.state.folderSorts.get(to.toUri).getOrElse(state.sort.get)
    val showHidden   = settings.panels.get.showHidden.get
    val sortSpec     = savedSort.toSpec(settings.panels.get.foldersFirst.get)
    val localeCode   = settings.general.get.locale.get
    val filterQuery  = if changingDir then "" else filter.get
    val wantedCursor = focus.orElse(
      if !changingDir then state.cursor.get else FileRow.childToward(to, prevLocation)
    )
    val marksAtStart = if changingDir then Set.empty[String] else markedNames.toSet
    val move = pendingMove
    pendingMove = FileListModel.HistoryMove.New
    val leaving = (prevLocation, state.cursor.get)
    var published = false
    var partialCursor = Option.empty[String]
    changedWhileLoading = false

    Property.batch {
      if changingDir then pendingRename.set(None)
      if !changingDir then state.sort.set(savedSort)
      busyProp.set(true)
      addressInput.set(to.displayString)
      if changingDir && filter.get.nonEmpty then filter.set("")
    }

    def publish(entries: Vector[Entry], rows: Vector[FileRow], title: Option[String], done: Boolean): Unit =
      val retainCursor = if published && state.cursor.get != partialCursor then state.cursor.get else wantedCursor
      if !published && changingDir then record(move, leaving, to)
      if !published && changingDir then markedNames.clear()
      if done && markedNames.nonEmpty then
        val available = entries.iterator.map(FileRow.keyOf).toSet
        markedNames.filterInPlace(available)
      rawEntries = entries
      listedTitle = title
      Property.batch {
        if !published && changingDir then state.sort.set(savedSort)
        applyPublishedRows(to, reconcileMarks(rows, marksAtStart), retainCursor, done)
      }
      if !published then partialCursor = state.cursor.get
      published = true

    type Listing = (Vector[Entry], Vector[FileRow], Option[String])
    val task = tasks.runReporting[Listing, Listing] { (cancel, emit) =>
      given Cancel = cancel
      val entries = Vector.newBuilder[Entry]
      var first = true
      // Virtual roots name themselves: a search result list is titled after its search.
      val title = Option.when(to.path.isEmpty && to.root.isInstanceOf[RootRef.Virtual])(vfs.stat(to).name)
      def format(snapshot: Vector[Entry]): Listing =
        (snapshot, buildRowsSnapshot(to, snapshot, showHidden, filterQuery, sortSpec, localeCode, marksAtStart), title)

      vfs.listBatches(to) { batch =>
        cancel.check()
        entries ++= batch
        if first then
          emit(format(batch.toVector))
          first = false
      }
      cancel.check()
      format(entries.result())
    }(
      { case (entries, rows, title) => publish(entries, rows, title, done = false) },
      {
        case Right((entries, rows, title)) =>
          activeLoad = None
          publish(entries, rows, title, done = true)
          watchDirectory(to)
          refreshGit(to)
          if sort.get != sortSpec || filter.get != filterQuery || settings.general.get.locale.get != localeCode ||
              settings.panels.get.showHidden.get != showHidden
          then recomputeRowsAsync(state.cursor.get)
          stateStore.scheduleSave()
          if changedWhileLoading then refresh()
        case Left(error) =>
          activeLoad = None
          Property.batch {
            busyProp.set(false)
            addressInput.set(state.location.get.displayString)
          }
          panel.reportError(error)
      }
    )
    activeLoad = Some(task)

  private def applyPublishedRows(
      dir: Location,
      unmarked: Vector[FileRow],
      wantedCursor: Option[String],
      doneLoading: Boolean
  ): Unit =
    val builtRows = withGitMarks(dir, unmarked)
    // When the focused entry vanished from the same folder (deleted, moved away), the cursor
    // stays at its place and so lands on the neighbour instead of jumping to the top.
    val keptPlace =
      if dir == state.location.get && cursorIndex.get >= 0 then math.min(cursorIndex.get, builtRows.length - 1) else 0
    val focusIdx = wantedCursor
      .map(key => builtRows.indexWhere(r => !r.isParentLink && r.key == key))
      .filter(_ >= 0)
      .getOrElse(if builtRows.nonEmpty then keptPlace else -1)

    val newMarkedItems = builtRows.iterator.filter(_.marked).map(_.item).toVector
    val persistedCursor =
      if focusIdx >= 0 && focusIdx < builtRows.length && !builtRows(focusIdx).isParentLink then
        Some(builtRows(focusIdx).key)
      else None

    Property.batch {
      if doneLoading then busyProp.set(false)
      state.location.set(dir)
      titleProp.set(listedTitle.getOrElse(dir.name))
      if doneLoading then addressInput.set(dir.displayString)
      rowsOf.setAll(builtRows)
      markedOf.setAll(newMarkedItems)
      cursorIndex.set(focusIdx)
      state.cursor.set(persistedCursor)
    }

  /** The rows with the Git marks known for `dir`; other folders' marks do not apply. */
  private def withGitMarks(dir: Location, rows: Vector[FileRow]): Vector[FileRow] =
    gitMarks match
      case Some((folder, marks)) if folder == dir =>
        rows.map(row => if row.isParentLink then row else row.withGit(marks.get(row.name).fold("")(_.letter)))
      case _ => rows

  /** Asks Git about the entries of `dir` once it is listed; outside a repository the Git column hides. */
  private def refreshGit(dir: Location): Unit =
    activeGit.foreach(_.cancel())
    activeGit = None
    (git, vfs.localPath(dir)) match
      case (Some(service), Some(folder)) =>
        val task = tasks.run(cancel => service.statusOf(folder)(using cancel)) { result =>
          if !closed && state.location.get == dir then
            val marks = result.toOption.flatten
            gitMarks = marks.map(dir -> _)
            val current = rowsOf.snapshot
            val updated = current.map { row =>
              if row.isParentLink then row else row.withGit(marks.flatMap(_.get(row.name)).fold("")(_.letter))
            }
            Property.batch {
              inRepositoryProp.set(marks.isDefined)
              if !updated.corresponds(current)(_ eq _) then rowsOf.setAll(updated)
            }
        }
        activeGit = Some(task)
      case _ =>
        gitMarks = None
        inRepositoryProp.set(false)

  def commitAddressInput(): Unit =
    Location.resolveUserInput(addressInput.get, Some(state.location.get)) match
      case Right(dest) => navigate(dest)
      case Left(_)     => panel.reportError(VfsError.InvalidName(addressInput.get))

  override def refresh(): Unit =
    if !closed then
      val currentFocus = cursor.get.filterNot(_.isParentLink).map(FileRow.keyOf).orElse(state.cursor.get)
      navigate(state.location.get, currentFocus)

  override val canGoBack: ReadOnlyProperty[Boolean]    = canBackProp
  override val canGoForward: ReadOnlyProperty[Boolean] = canForwardProp

  /** Back to the folder shown before, with the cursor where it was. */
  override def goBack(): Unit =
    backStack.lastOption.foreach { (location, focus) =>
      pendingMove = FileListModel.HistoryMove.Back
      navigate(location, focus)
    }

  override def goForward(): Unit =
    forwardStack.lastOption.foreach { (location, focus) =>
      pendingMove = FileListModel.HistoryMove.Forward
      navigate(location, focus)
    }

  /** Once a navigation shows its folder: where it came from goes on the stack it did not take. */
  private def record(move: FileListModel.HistoryMove, leaving: (Location, Option[String]), to: Location): Unit =
    import FileListModel.HistoryMove
    def push(stack: mutable.ArrayBuffer[(Location, Option[String])]): Unit =
      if !stack.lastOption.exists(_._1 == leaving._1) then stack += leaving
      if stack.size > FileListModel.HistoryLimit then stack.remove(0)
    move match
      case HistoryMove.Back if backStack.lastOption.exists(_._1 == to) =>
        backStack.remove(backStack.size - 1)
        push(forwardStack)
      case HistoryMove.Forward if forwardStack.lastOption.exists(_._1 == to) =>
        forwardStack.remove(forwardStack.size - 1)
        push(backStack)
      case _ =>
        push(backStack)
        forwardStack.clear()
    Property.batch {
      canBackProp.set(backStack.nonEmpty)
      canForwardProp.set(forwardStack.nonEmpty)
    }

  override def sortBy(spec: SortSpec): Unit =
    if !closed then
      val newSortState = SortState.fromSpec(spec)
      val locUri       = state.location.get.toUri
      val focusName    = cursor.get.filterNot(_.isParentLink).map(FileRow.keyOf)
      // Virtual roots such as search results last one session; their ids repeat in the next.
      val remembered = !state.location.get.root.isInstanceOf[RootRef.Virtual]
      Property.batch {
        state.sort.set(newSortState)
        if remembered then stateStore.state.folderSorts.put(locUri, newSortState)
      }
      stateStore.scheduleSave()
      recomputeRowsAsync(preserveFocus = focusName)

  private def recomputeRowsAsync(preserveFocus: Option[String]): Unit =
    if busyProp.get then return
    activeSort.foreach(_.cancel())
    val dir         = state.location.get
    val entriesSnap = rawEntries
    val showHidden  = stateStore.state.settings.get.panels.get.showHidden.get
    val filterQuery = filter.get
    val sortSpec    = sort.get
    val localeCode  = stateStore.state.settings.get.general.get.locale.get
    val marksSnap   = markedNames.toSet

    val tok = tasks.run { cancel =>
      given Cancel = cancel
      buildRowsSnapshot(dir, entriesSnap, showHidden, filterQuery, sortSpec, localeCode, marksSnap)
    } {
      case Right(rebuilt) if !closed =>
        activeSort = None
        applyPublishedRows(dir, reconcileMarks(rebuilt, marksSnap), preserveFocus, doneLoading = false)
      case _ =>
        activeSort = None
    }
    activeSort = Some(tok)

  private def reconcileMarks(rows: Vector[FileRow], original: Set[String]): Vector[FileRow] =
    if markedNames.toSet == original then rows
    else rows.map(row => row.withMarked(!row.isParentLink && markedNames.contains(row.key)))

  override def toggleMark(advance: Boolean): Unit =
    val idx  = cursorIndex.get
    val size = rowsOf.size
    if idx >= 0 && idx < size then
      val currentRow = rowsOf(idx)
      if !currentRow.isParentLink then
        val nextMarked = !markedNames.contains(currentRow.key)
        if nextMarked then markedNames += currentRow.key
        else markedNames -= currentRow.key

        val updatedRow = currentRow.withMarked(nextMarked)
        Property.batch {
          rowsOf.update(idx, updatedRow)
          syncMarkedItemsFromRows()
          if advance && idx + 1 < size then cursorIndex.set(idx + 1)
        }
      else if advance && idx + 1 < size then
        cursorIndex.set(idx + 1)

  override def invertMarks(): Unit =
    val current = rowsOf.snapshot
    val updated = current.map { row =>
      if row.isParentLink then row
      else
        val nowMarked = !markedNames.contains(row.key)
        if nowMarked then markedNames += row.key
        else markedNames -= row.key
        row.withMarked(nowMarked)
    }
    Property.batch {
      rowsOf.setAll(updated)
      syncMarkedItemsFromRows()
    }

  override def markAll(): Unit =
    val current = rowsOf.snapshot
    val updated = current.map { row =>
      if row.isParentLink then row
      else
        markedNames += row.key
        row.withMarked(true)
    }
    Property.batch {
      rowsOf.setAll(updated)
      syncMarkedItemsFromRows()
    }

  override def markWhere(matches: Item => Boolean, mark: Boolean): Int =
    var count = 0
    val updated = rowsOf.snapshot.map { row =>
      if row.isParentLink || !matches(row.item) then row
      else
        count += 1
        if mark then markedNames += row.key else markedNames -= row.key
        row.withMarked(mark)
    }
    if count > 0 then
      Property.batch {
        rowsOf.setAll(updated)
        syncMarkedItemsFromRows()
      }
    count

  override def clearMarks(): Unit =
    if markedNames.nonEmpty then
      markedNames.clear()
      val updated = rowsOf.snapshot.map(_.withMarked(false))
      Property.batch {
        rowsOf.setAll(updated)
        markedOf.clear()
      }

  private def syncMarkedItemsFromRows(): Unit =
    markedOf.setAll(rowsOf.iterator.filter(_.marked).map(_.item).toVector)

  override def quickSearch(text: String): Unit =
    if text == null || text.isEmpty then return
    val now = System.nanoTime()
    if now - lastQuickNanos > 1_200_000_000L then quickBuffer = ""
    lastQuickNanos = now
    quickBuffer += text.toLowerCase(Locale.ROOT)

    val idx = rowsOf.asSeq.indexWhere { row =>
      !row.isParentLink && row.name.toLowerCase(Locale.ROOT).startsWith(quickBuffer)
    }
    if idx >= 0 then cursorIndex.set(idx)

  private def buildRowsSnapshot(
      dir: Location,
      entries: Vector[Entry],
      showHidden: Boolean,
      filterText: String,
      sortSpec: SortSpec,
      localeCode: String,
      marks: Set[String]
  )(using cancel: Cancel): Vector[FileRow] =
    cancel.check()
    val parentItemOpt = dir.parent.map { parentLoc =>
      Item(
        location = parentLoc,
        entry = Entry("..", EntryKind.Directory, None, Some(Instant.EPOCH)),
        isParentLink = true
      )
    }

    val normalizedFilter = filterText.trim.toLowerCase(Locale.ROOT)
    val childItems = entries.iterator
      .filter { entry =>
        cancel.check()
        showHidden || !entry.attributes.hidden
      }
      .filter(e => normalizedFilter.isEmpty || e.name.toLowerCase(Locale.ROOT).contains(normalizedFilter))
      .map(e => Item(e.origin.getOrElse(dir / e.name), e, isParentLink = false))
      .toVector

    val ordering = EntrySorting.ordering(sortSpec)
    val sorted = (parentItemOpt.toVector ++ childItems).sorted(using (first, second) =>
      cancel.check()
      ordering.compare(first, second)
    )
    sorted.map { item =>
      cancel.check()
      RowFormatting.formatRow(item, localeCode, marked = !item.isParentLink && marks.contains(FileRow.keyOf(item)))
    }

  override def close(): Unit =
    if !closed then
      closed = true
      pendingRename.set(None)
      activeLoad.foreach(_.cancel())
      activeSort.foreach(_.cancel())
      watched.foreach(_._2.cancel())
      activeGit.foreach(_.cancel())
      cursorSyncSub.close()
      filterSub.close()
      localeSub.close()
      changeBusSub.close()
      columnSubscriptions.foreach(_.close())

object FileListModel:
  /** How a navigation moves through the history: a new folder, or back or forward along it. */
  enum HistoryMove:
    case New, Back, Forward

  /** Folders a list remembers in each direction. */
  final val HistoryLimit = 50

@ApplicationScoped
class FileListViewKind(
    stateStore: StateStore,
    vfs: Vfs,
    tasks: Tasks,
    changeBus: VfsChangeBus,
    watcher: DirectoryWatcher,
    git: GitStatusService
) extends ViewKind:

  override val id: ViewKindId                    = ViewKindId.List
  override val stateClass: Class[? <: ViewState] = classOf[FileListState]

  override def newState(start: Option[Location]): ViewState =
    val s = new FileListState
    start.foreach(s.location.set)
    s

  override def open(state: ViewState, panel: PanelContext): View =
    new FileListModel(
      state = state.asInstanceOf[FileListState],
      panel = panel,
      stateStore = stateStore,
      vfs = vfs,
      tasks = tasks,
      changeBus = changeBus,
      watcher = Some(watcher),
      git = Some(git)
    )
