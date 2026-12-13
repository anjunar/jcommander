package com.anjunar.jcommander.presentation

import scala.collection.mutable

import com.anjunar.jcommander.core.*
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.Interaction
import com.anjunar.jcommander.state.StateStore
import com.anjunar.scalaee.property.{
  Equality,
  ListProperty,
  Property,
  ReadOnlyListProperty,
  ReadOnlyProperty,
  Subscription,
  computed
}

/** Formatted row of the compare dialog: the path, both sides' size and date, the status and what
  * synchronizing does with it.
  */
final class CompareLine(
    val row: CompareRow,
    val action: SyncAction,
    /** Folder of the entry relative to the compared roots, empty at the top. */
    val folderText: String,
    val leftSize: String,
    val leftDate: String,
    val rightSize: String,
    val rightDate: String,
    val iconKey: IconKey
):
  def name: String         = row.name
  def status: CompareStatus = row.status

/** How many rows of the last comparison have which status, for the filter buttons. */
final case class CompareCounts(equal: Int, different: Int, leftOnly: Int, rightOnly: Int)

object CompareCounts:
  val empty: CompareCounts = CompareCounts(0, 0, 0, 0)

  def of(rows: Seq[CompareRow]): CompareCounts =
    rows.foldLeft(empty) { (counts, row) =>
      row.status match
        case CompareStatus.Equal     => counts.copy(equal = counts.equal + 1)
        case CompareStatus.LeftOnly  => counts.copy(leftOnly = counts.leftOnly + 1)
        case CompareStatus.RightOnly => counts.copy(rightOnly = counts.rightOnly + 1)
        case _                       => counts.copy(different = counts.different + 1)
    }

/** View-model of the compare-and-synchronize dialog, without JavaFX. It compares two folder trees
  * in the background, shows the rows the filters let through and turns the chosen actions into one
  * synchronization job.
  */
final class CompareModel(
    initialLeft: Location,
    initialRight: Location,
    comparer: DirectoryComparer,
    operations: OperationService,
    jobs: JobManager,
    interaction: Interaction,
    tasks: Tasks,
    stateStore: StateStore
):
  // Form, bound two-way by the dialog.
  val leftFolder: Property[String]       = Property(initialLeft.displayString)
  val rightFolder: Property[String]      = Property(initialRight.displayString)
  val recursive: Property[Boolean]       = Property(true)
  val byContent: Property[Boolean]       = Property(false)
  val ignoreDate: Property[Boolean]      = Property(false)
  val direction: Property[SyncDirection] = Property(SyncDirection.Both)
  /** One way only: make the target an exact copy (overwrite newer files, delete extra ones). */
  val mirror: Property[Boolean]          = Property(false)

  // Which rows the table shows.
  val showEqual: Property[Boolean]     = Property(false)
  val showDifferent: Property[Boolean] = Property(true)
  val showLeftOnly: Property[Boolean]  = Property(true)
  val showRightOnly: Property[Boolean] = Property(true)

  private val linesList   = ListProperty.from[CompareLine](Nil, Equality.reference)
  private val runningProp = Property(false)
  private val statusProp  = Property(Message.of("compare.hint"))
  private val resultProp  = Property(Vector.empty[CompareRow])
  private val rootsProp   = Property(Option.empty[(Location, Location)])
  private val overrides   = mutable.HashMap.empty[CompareRow, SyncAction]
  private val revision    = Property(0L)
  private val syncingProp = Property(false)
  private var activeTask  = Option.empty[CancelToken]
  private var syncWatch   = Option.empty[AutoCloseable]
  private var closed      = false

  val lines: ReadOnlyListProperty[CompareLine] = linesList
  val running: ReadOnlyProperty[Boolean]       = runningProp
  /** A synchronization job of this dialog is queued or running. */
  val syncing: ReadOnlyProperty[Boolean]       = syncingProp
  /** What the comparison is doing or found: a hint, progress, the result or an error. */
  val status: ReadOnlyProperty[Message]        = statusProp
  /** The roots the rows belong to, once a comparison finished. */
  val compared: ReadOnlyProperty[Option[(Location, Location)]] = rootsProp

  /** Rows of the last comparison by status, the hidden ones included. */
  val counts: ReadOnlyProperty[CompareCounts] = computed { CompareCounts.of(resultProp()) }

  /** The action of every row of the last comparison, also those the filters hide. */
  private val actions: ReadOnlyProperty[Vector[(CompareRow, SyncAction)]] =
    computed {
      revision()
      val way    = direction()
      val mirrored = mirror()
      resultProp().map(row => row -> overrides.getOrElse(row, DirectoryComparison.defaultAction(row.status, way, mirrored)))
    }

  /** What synchronizing would do now. */
  val plan: ReadOnlyProperty[SyncPlan] =
    computed {
      rootsProp() match
        case Some((left, right)) => SyncPlan.of(left, right, actions())
        case None                => SyncPlan(Vector.empty, Vector.empty)
    }

  /** Counts for the footer: to the right, to the left, deletions, and the status counts. */
  val summary: ReadOnlyProperty[Message] =
    computed {
      val chosen = actions()
      def count(action: SyncAction) = chosen.count(_._2 == action)
      def bytes(action: SyncAction, side: CompareRow => Option[Entry]) =
        chosen.iterator.filter(_._2 == action).flatMap((row, _) => side(row)).filterNot(_.isDirectory).flatMap(_.size).sum
      val locale = RowFormatting.javaLocale(stateStore.state.settings().general().locale())
      val rows   = resultProp()
      Message.of(
        "compare.summary",
        "right"      -> count(SyncAction.CopyRight),
        "rightBytes" -> RowFormatting.formatBytes(bytes(SyncAction.CopyRight, _.left), locale),
        "left"       -> count(SyncAction.CopyLeft),
        "leftBytes"  -> RowFormatting.formatBytes(bytes(SyncAction.CopyLeft, _.right), locale),
        "delete"     -> (count(SyncAction.DeleteLeft) + count(SyncAction.DeleteRight)),
        "equal"      -> rows.count(_.status == CompareStatus.Equal),
        "total"      -> rows.size
      )
    }

  val canSynchronize: ReadOnlyProperty[Boolean] = computed { !runningProp() && !syncingProp() && !plan().isEmpty }

  private val subscriptions: Seq[Subscription] =
    Seq(showEqual, showDifferent, showLeftOnly, showRightOnly).map(_.onChange((_, _) => rebuild())) ++
      Seq(
        direction.onChange { (_, _) => resetActions() },
        mirror.onChange { (_, _) => resetActions() },
        stateStore.state.settings.get.general.get.locale.onChange((_, _) => rebuild())
      )

  /** Starts comparing the two folders of the form; `false` when one is no valid folder. */
  def compare(): Boolean =
    if closed then return false
    val resolved =
      for
        left  <- Location.resolveUserInput(leftFolder.get, Some(initialLeft))
        right <- Location.resolveUserInput(rightFolder.get, Some(initialRight))
      yield (left, right)
    resolved match
      case Left(_) =>
        statusProp.set(Message.of("compare.invalidFolder"))
        false
      case Right((left, right)) if left == right =>
        statusProp.set(Message.of("compare.sameFolder"))
        false
      case Right((left, right)) =>
        activeTask.foreach(_.cancel())
        val options = CompareOptions(recursive.get, byContent.get, ignoreDate.get)
        Property.batch {
          runningProp.set(true)
          statusProp.set(Message.of("compare.running", "folders" -> 0, "folder" -> left.displayString))
        }
        activeTask = Some(tasks.runReporting[CompareProgress, Vector[CompareRow]] { (cancel, emit) =>
          given Cancel = cancel
          var last = 0L
          comparer.compare(left, right, options) { progress =>
            val now = System.nanoTime()
            if now - last > 100_000_000L then
              last = now
              emit(progress)
          }
        }(
          progress =>
            statusProp.set(
              Message.of("compare.running", "folders" -> progress.folders, "folder" -> Compare.at(left, progress.current).displayString)
            ),
          {
            case Right(rows) =>
              activeTask = None
              overrides.clear()
              Property.batch {
                runningProp.set(false)
                rootsProp.set(Some(left -> right))
                resultProp.set(rows)
                val differences = rows.count(_.status != CompareStatus.Equal)
                statusProp.set(
                  if differences == 0 then Message.of("compare.identical", "count" -> rows.size)
                  else Message.of("compare.done", "count" -> rows.size, "differences" -> differences)
                )
                revision.modify(_ + 1)
              }
              rebuild()
            case Left(error) =>
              activeTask = None
              Property.batch {
                runningProp.set(false)
                statusProp.set(if error == VfsError.Cancelled then Message.of("compare.stopped") else error.toMessage)
              }
          }
        ))
        true

  def stop(): Unit =
    activeTask.foreach(_.cancel())
    activeTask = None
    if runningProp.get then
      Property.batch {
        runningProp.set(false)
        statusProp.set(Message.of("compare.stopped"))
      }

  /** Exchanges the two folders and compares again when there was a result. */
  def swap(): Unit =
    val left = leftFolder.get
    Property.batch {
      leftFolder.set(rightFolder.get)
      rightFolder.set(left)
    }
    if rootsProp.get.isDefined then compare()

  /** Gives `chosen` lines `action` where it is allowed for them; the others keep theirs. */
  def setAction(chosen: Seq[CompareLine], action: SyncAction): Unit =
    choose(chosen.map(_ -> action))

  /** Deletes the one-sided lines among `chosen` on the side where they exist. */
  def delete(chosen: Seq[CompareLine]): Unit =
    choose(chosen.collect {
      case line if line.status == CompareStatus.LeftOnly  => line -> SyncAction.DeleteLeft
      case line if line.status == CompareStatus.RightOnly => line -> SyncAction.DeleteRight
    })

  private def choose(changes: Seq[(CompareLine, SyncAction)]): Unit =
    val allowed = changes.filter((line, action) => line.row.allowedActions.contains(action))
    if allowed.nonEmpty then
      allowed.foreach((line, action) => overrides.update(line.row, action))
      revision.modify(_ + 1)
      rebuild()

  /** The next allowed action of a line (clicking its action cycles through them). */
  def cycle(line: CompareLine): Unit =
    val allowed = line.row.allowedActions
    val next    = allowed((allowed.indexOf(line.action) + 1) % allowed.size)
    setAction(Seq(line), next)

  /** Runs the plan as one job (after asking when it deletes) and compares again once the job ended,
    * also when it failed or was cancelled, so the table shows what is left. `false` when there is
    * nothing to do or the question was declined.
    */
  def synchronize(): Boolean =
    val todo = plan.get
    if closed || !canSynchronize.get then false
    else
      val settings = stateStore.state.settings.get.operations.get
      val trash    = settings.useTrash.get && todo.removals.forall(_.root == RootRef.Local)
      val asked =
        todo.removals.isEmpty || !settings.confirmDelete.get ||
          interaction.confirm(
            Message.of("command.compare.sync"),
            Message.of(if trash then "compare.confirmTrash" else "compare.confirmDelete", "count" -> todo.removals.size)
          )
      if asked then
        val request = OperationRequest.Sync(todo.copies, todo.removals, trash)
        lazy val watch: AutoCloseable = jobs.onFinished { job =>
          if job.request eq request then
            watch.close()
            syncWatch = None
            syncingProp.set(false)
            if !closed then compare()
        }
        syncWatch = Some(watch)
        Property.batch {
          syncingProp.set(true)
          statusProp.set(Message.of("compare.syncing"))
        }
        operations.submit(request)
      asked

  private def resetActions(): Unit =
    overrides.clear()
    revision.modify(_ + 1)
    rebuild()

  private def shown(status: CompareStatus): Boolean = status match
    case CompareStatus.Equal     => showEqual.get
    case CompareStatus.LeftOnly  => showLeftOnly.get
    case CompareStatus.RightOnly => showRightOnly.get
    case _                       => showDifferent.get

  private def rebuild(): Unit =
    if !closed then
      val localeCode = stateStore.state.settings.get.general.get.locale.get
      val locale     = RowFormatting.javaLocale(localeCode)
      def size(entry: Option[Entry]) = entry.fold("") { e =>
        if e.isDirectory then "–" else e.size.fold("–")(RowFormatting.formatBytes(_, locale))
      }
      def date(entry: Option[Entry]) = entry.fold("")(e => RowFormatting.formatDate(e.modified, localeCode))
      val built = actions.get.iterator.filter((row, _) => shown(row.status)).map { (row, action) =>
        new CompareLine(
          row = row,
          action = action,
          folderText = row.path.parent.filter(_.nonEmpty).fold("")(_.segments.mkString("/")),
          leftSize = size(row.left),
          leftDate = date(row.left),
          rightSize = size(row.right),
          rightDate = date(row.right),
          iconKey = if row.isDirectory then IconKey.Folder else IconKey.File
        )
      }.toVector
      linesList.setAll(built)

  def close(): Unit =
    if !closed then
      closed = true
      activeTask.foreach(_.cancel())
      syncWatch.foreach(_.close())
      syncWatch = None
      subscriptions.foreach(_.close())
