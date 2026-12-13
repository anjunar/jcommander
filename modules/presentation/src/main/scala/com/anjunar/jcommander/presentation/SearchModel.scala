package com.anjunar.jcommander.presentation

import java.time.ZonedDateTime

import com.anjunar.jcommander.core.*
import com.anjunar.jcommander.domain.*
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

/** Formatted hit of the search dialog (§11): name, folder relative to the search root, size, date. */
final class SearchRow(
    val item: Item,
    val name: String,
    val place: String,
    val sizeText: String,
    val dateText: String,
    val iconKey: IconKey
)

/** Unit of the size filter's bounds; binary multiples as the file list shows sizes. */
enum SizeUnit(val bytes: Long):
  case B   extends SizeUnit(1L)
  case KiB extends SizeUnit(1024L)
  case MiB extends SizeUnit(1024L * 1024L)
  case GiB extends SizeUnit(1024L * 1024L * 1024L)

/** Choices of the date filter, counted back from the moment the search starts. */
enum ModifiedRange:
  case Anytime, Today, Week, Month, Year, OlderThanYear

/** Everything the dialog's form holds, as typed. */
final case class SearchForm(
    folder: String,
    pattern: String,
    syntax: PatternSyntax = PatternSyntax.Glob,
    excludes: String = "",
    recursive: Boolean = true,
    depth: Option[Int] = None,
    caseSensitive: Boolean = false,
    content: String = "",
    sizeMin: String = "",
    sizeMax: String = "",
    sizeUnit: SizeUnit = SizeUnit.KiB,
    modified: ModifiedRange = ModifiedRange.Anytime
)

/** View-model of the search dialog (§11): the form, the running search and its streamed hits,
  * without JavaFX. Results live in `search:<id>`; "open as tab" shows that location in `panel`, which
  * keeps the results beyond the dialog until the last tab showing them closes.
  */
final class SearchModel(initial: Location, panel: PanelHandle, searches: SearchService, stateStore: StateStore):
  private val history = stateStore.state.history.get

  // Form, bound two-way by the dialog.
  val folder: Property[String]             = Property(initial.displayString)
  val pattern: Property[String]            = Property(history.searchPatterns.asSeq.headOption.getOrElse("*"))
  val syntax: Property[PatternSyntax]      = Property(PatternSyntax.Glob)
  val excludes: Property[String]           = Property(history.searchExcludes.get)
  val recursive: Property[Boolean]         = Property(true)
  val depth: Property[Option[Int]]         = Property(Option.empty[Int])
  val caseSensitive: Property[Boolean]     = Property(false)
  // Further filters (§11): text inside files, size bounds in one unit, date of the last change.
  val content: Property[String]            = Property("")
  val sizeMin: Property[String]            = Property("")
  val sizeMax: Property[String]            = Property("")
  val sizeUnit: Property[SizeUnit]         = Property(SizeUnit.KiB)
  val modified: Property[ModifiedRange]    = Property(ModifiedRange.Anytime)
  /** Index of the selected hit in [[rows]], `-1` for none. */
  val selected: Property[Int]              = Property(-1)

  private val form: ReadOnlyProperty[SearchForm] =
    computed {
      SearchForm(
        folder(),
        pattern(),
        syntax(),
        excludes(),
        recursive(),
        depth(),
        caseSensitive(),
        content(),
        sizeMin(),
        sizeMax(),
        sizeUnit(),
        modified()
      )
    }

  private val jobProp = Property(Option.empty[SearchJob])
  private val rowsOf  = ListProperty.from[SearchRow](Nil, Equality.reference)
  private var jobSubscription: Subscription = Subscription.empty
  // The dialog keeps its search while it shows it; a result tab keeps it on its own (§11).
  private var jobHold: AutoCloseable = () => ()
  private var closed = false

  val job: ReadOnlyProperty[Option[SearchJob]] = jobProp
  val rows: ReadOnlyListProperty[SearchRow]    = rowsOf

  /** The request the form describes, or why it cannot run. Dates count from now; [[start]] takes
    * the moment it starts.
    */
  val request: ReadOnlyProperty[Either[Message, SearchRequest]] =
    computed { SearchModel.requestFrom(initial, form(), ZonedDateTime.now()) }

  /** How many of the further filters are set; the dialog shows it while they are folded away. */
  val activeFilters: ReadOnlyProperty[Int] =
    computed {
      Seq(
        content().trim.nonEmpty,
        sizeMin().trim.nonEmpty || sizeMax().trim.nonEmpty,
        modified() != ModifiedRange.Anytime
      ).count(identity)
    }

  val running: ReadOnlyProperty[Boolean] = computed { jobProp().exists(_.state().active) }

  val canStart: ReadOnlyProperty[Boolean] = computed { request().isRight }

  val hasSelection: ReadOnlyProperty[Boolean] = computed {
    val index = selected()
    index >= 0 && index < rowsOf().size
  }

  /** Bold part of the status line: the hit count, or what keeps the search from starting. */
  val headline: ReadOnlyProperty[Message] =
    computed {
      jobProp() match
        case Some(job) => Message.of("search.hits", "count" -> job.hits().size)
        case None =>
          request() match
            case Left(_)  => Message.of("search.invalid")
            case Right(_) => Message.of("search.ready")
    }

  /** Muted part of the status line: where the search is, how it ended, or the form's problem. */
  val detail: ReadOnlyProperty[Message] =
    computed {
      jobProp() match
        case None => request().left.getOrElse(Message.of("search.hint"))
        case Some(job) =>
          job.state() match
            case JobState.Finished  => Message.of("search.done")
            case JobState.Cancelled => Message.of("search.stopped")
            case JobState.Failed    => job.error().fold(Message.of("search.failed"))(_.toMessage)
            case _ =>
              job.folder() match
                case Some(at) => Message.of("search.searching", "folder" -> SearchMatcher.relativeFolder(job.request.root, at))
                case None     => Message.of("search.searching", "folder" -> ".")
    }

  /** Starts a search for the current form; a previous search ends unless a tab shows it. */
  def start(): Boolean =
    if closed then false
    else
      SearchModel.requestFrom(initial, form.get, ZonedDateTime.now()) match
        case Left(_) => false
        case Right(next) =>
          searches.start(next) match
            case Left(_) => false
            case Right(job) =>
              detach()
              remember(next)
              attach(job)
              true

  def stop(): Unit = jobProp.get.foreach(searches.stop)

  /** Shows the results as list tab of the panel the search was opened from. */
  def openAsTab(): Boolean =
    jobProp.get.exists { job =>
      panel.activate()
      panel.newTab(Some(job.location))
      true
    }

  /** Moves the panel's current view to the selected hit's folder with the cursor on it. A tab that
    * shows search results keeps them: the folder then opens in a new tab.
    */
  def goToFile(): Boolean =
    selectedRow.exists { row =>
      val item = row.item
      item.location.parent.exists { parent =>
        val onResults = panel.activeView.get
          .flatMap(_.capability[HasLocation])
          .exists(view => SearchJob.idOf(view.location.get).isDefined)
        if onResults then panel.newTab(Some(parent))
        panel.activeView.get.flatMap(_.capability[Navigable]).exists { view =>
          panel.activate()
          view.navigate(parent, Some(item.name))
          panel.requestFocus()
          true
        }
      }
    }

  def selectedRow: Option[SearchRow] = rowsOf.asSeq.lift(selected.get)

  /** Ends the dialog: a search no tab shows stops and forgets its results. */
  def close(): Unit =
    if !closed then
      closed = true
      detach()

  private def attach(job: SearchJob): Unit =
    val locale = stateStore.state.settings.get.general.get.locale.get
    def format(item: Item): SearchRow =
      val row = RowFormatting.formatRow(item, locale, marked = false)
      new SearchRow(item, item.name, SearchMatcher.place(job.request.root, item.location), row.sizeText, row.dateText, row.iconKey)
    def sync(): Unit =
      val hits = job.hits
      val shown = rowsOf.size
      val appended = shown <= hits.size && (0 until shown).forall(i => rowsOf(i).item eq hits(i))
      if appended then rowsOf.addAll((shown until hits.size).iterator.map(i => format(hits(i))).toVector)
      else
        val previous = selectedRow.map(_.item.location)
        Property.batch {
          rowsOf.setAll(hits.iterator.map(format).toVector)
          selected.set(previous.map(at => rowsOf.asSeq.indexWhere(_.item.location == at)).getOrElse(-1))
        }
    jobHold = searches.hold(job)
    Property.batch {
      jobProp.set(Some(job))
      selected.set(-1)
      rowsOf.clear()
      sync()
    }
    jobSubscription = job.hits.onChange(_ => sync())

  private def detach(): Unit =
    jobSubscription.close()
    jobSubscription = Subscription.empty
    jobHold.close()
    jobHold = () => ()

  private def remember(request: SearchRequest): Unit =
    val patterns = history.searchPatterns
    val existing = patterns.snapshot.indexOf(request.pattern)
    Property.batch {
      if existing >= 0 then patterns.removeAt(existing)
      patterns.insert(0, request.pattern)
      if patterns.size > SearchModel.HistorySize then patterns.removeRange(SearchModel.HistorySize, patterns.size)
      history.searchExcludes.set(request.excludes.mkString(", "))
    }
    stateStore.scheduleSave()

object SearchModel:
  final val HistorySize = 20

  /** Depth choices of the dialog; `None` searches all subfolder levels. */
  val depthChoices: Seq[Option[Int]] = None +: (1 to 5).map(Some(_))

  /** The request `form` describes when started at `now`, or why it cannot run. */
  def requestFrom(start: Location, form: SearchForm, now: ZonedDateTime): Either[Message, SearchRequest] =
    Location.resolveUserInput(form.folder, Some(start)) match
      case Left(_) => Left(Message.of("search.invalidFolder"))
      case Right(root) if SearchJob.idOf(root).isDefined => Left(Message.of("search.invalidFolder"))
      case Right(root) =>
        filtersOf(form, now).flatMap { filters =>
          val request = SearchRequest(
            root = root,
            pattern = form.pattern.trim,
            syntax = form.syntax,
            excludes = SearchMatcher.splitExcludes(form.excludes),
            recursive = form.recursive,
            maxDepth = if form.recursive then form.depth else None,
            caseSensitive = form.caseSensitive,
            filters = filters
          )
          SearchMatcher.compile(request) match
            case Left(reason) => Left(Message.of("search.invalidPattern", "reason" -> reason))
            case Right(_)     => Right(request)
        }

  private def filtersOf(form: SearchForm, now: ZonedDateTime): Either[Message, Seq[SearchFilter]] =
    for
      min <- sizeOf(form.sizeMin, form.sizeUnit)
      max <- sizeOf(form.sizeMax, form.sizeUnit)
      _   <- Either.cond(min.zip(max).forall(_ <= _), (), Message.of("search.invalidSize"))
    yield
      val size    = Option.when(min.isDefined || max.isDefined)(SearchFilter.Size(min, max))
      val content = Option.when(form.content.trim.nonEmpty)(SearchFilter.Content(form.content))
      size.toSeq ++ modifiedFilter(form.modified, now) ++ content

  /** A bound such as `1,5` in the chosen unit; empty for none. */
  private def sizeOf(text: String, unit: SizeUnit): Either[Message, Option[Long]] =
    val trimmed = text.trim
    if trimmed.isEmpty then Right(None)
    else
      scala.util.Try(BigDecimal(trimmed.replace(',', '.'))).toOption.filter(_ >= 0) match
        case Some(value) => Right(Some((value * unit.bytes).setScale(0, BigDecimal.RoundingMode.HALF_UP).toLong))
        case None        => Left(Message.of("search.invalidSize"))

  private def modifiedFilter(range: ModifiedRange, now: ZonedDateTime): Option[SearchFilter] =
    def after(time: ZonedDateTime) = Some(SearchFilter.Modified(after = Some(time.toInstant)))
    range match
      case ModifiedRange.Anytime           => None
      case ModifiedRange.Today         => after(now.toLocalDate.atStartOfDay(now.getZone))
      case ModifiedRange.Week          => after(now.minusDays(7))
      case ModifiedRange.Month         => after(now.minusDays(30))
      case ModifiedRange.Year          => after(now.minusYears(1))
      case ModifiedRange.OlderThanYear => Some(SearchFilter.Modified(before = Some(now.minusYears(1).toInstant)))
