package com.anjunar.jcommander.core

import java.util.concurrent.{ConcurrentHashMap, Executors}
import java.util.concurrent.atomic.AtomicLong
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.{AppThread, ReadChannel, VfsCapability, VfsProvider, VfsSession, WriteChannel, WriteMode}
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.{Instance, Singleton}
import com.anjunar.scalaee.property.{Equality, ListProperty, Property, ReadOnlyListProperty, ReadOnlyProperty, Subscription, computed}
import com.anjunar.scalaee.reflection.annotation.reflect

/** One search over the virtual file system (§11). Hits stream into [[hits]] and into the virtual
  * location `search:<id>`, which an ordinary list view shows. Properties change on the `AppThread`.
  */
final class SearchJob private[core] (val id: String, val request: SearchRequest) extends Job:
  val location: Location = SearchJob.locationOf(id)

  private[core] val stateProperty   = Property(JobState.Running)
  private[core] val hitsList        = ListProperty.from[Item](Nil, Equality.reference)
  private[core] val folderProperty  = Property(Option.empty[Location])
  private[core] val foldersProperty = Property(0L)
  private[core] val errorProperty   = Property(Option.empty[VfsError])
  private[core] val token           = new CancelToken
  private[core] var lastAnnounced   = 0L

  /** Hits for readers off the `AppThread` (the `search` provider); replaced together with [[hits]]. */
  @volatile private[core] var published: Vector[Item] = Vector.empty

  override val state: ReadOnlyProperty[JobState]          = stateProperty
  val hits: ReadOnlyListProperty[Item]                    = hitsList
  /** Folder the search is listing right now; empty once it ended. */
  val folder: ReadOnlyProperty[Option[Location]]          = folderProperty
  /** Folders listed so far. */
  val folders: ReadOnlyProperty[Long]                     = foldersProperty
  override val error: ReadOnlyProperty[Option[VfsError]]  = errorProperty

  /** Short name of the search, also the title of its result tab: `*.scala in jcommander`. */
  def label: String =
    val pattern = request.pattern.trim
    s"${if pattern.isEmpty then "*" else pattern} in ${request.root.name}"

  override private[core] def stop(): Unit = token.cancel()

  private[core] def append(found: Vector[Item], current: Option[Location], listed: Long): Unit =
    Property.batch {
      if found.nonEmpty then
        published = published ++ found
        hitsList.addAll(found)
      if state.get == JobState.Running then folderProperty.set(current)
      foldersProperty.set(listed)
    }

  /** Applies re-read hits: `None` drops one that no longer exists, an item replaces it (also at a
    * new location after a rename or move).
    */
  private[core] def revise(updates: Map[Location, Option[Item]]): Boolean =
    val seen = mutable.HashSet.empty[Location]
    val next = published
      .flatMap(hit => updates.getOrElse(hit.location, Some(hit)))
      .filter(hit => seen.add(hit.location))
    val changed = next.size != published.size ||
      next.zip(published).exists((a, b) => a.location != b.location || a.entry != b.entry)
    if changed then
      published = next
      hitsList.setAll(next)
    changed

  private[core] def finish(outcome: JobState, failure: Option[VfsError]): Unit =
    Property.batch {
      folderProperty.set(None)
      errorProperty.set(failure)
      stateProperty.set(outcome)
    }

object SearchJob:
  final val Scheme = "search"

  def locationOf(id: String): Location = Location(RootRef.Virtual(Scheme, id), VfsPath.Root)

  def idOf(location: Location): Option[String] = location.root match
    case RootRef.Virtual(Scheme, id) => Some(id)
    case _                           => None

/** Runs searches as background walks over [[Vfs]] and keeps their results for the session (§11). */
@reflect
trait SearchService:
  /** Starts a search and shows it in the job strip; `Left` names an invalid pattern. */
  def start(request: SearchRequest): Either[String, SearchJob]
  def find(id: String): Option[SearchJob]
  def stop(job: SearchJob): Unit

  /** Keeps the search while its holder (the search dialog) shows it. Once no hold is left and no
    * tab shows `search:<id>`, the search is released; so it is when the last such tab closes or
    * moves on while nothing holds it.
    */
  def hold(job: SearchJob): AutoCloseable

  /** Stops the search and forgets its results; views on `search:<id>` then find nothing. */
  def release(job: SearchJob): Unit

  /** Folder a new search starts in when opened from `location`: a search result list searches its
    * original folder again.
    */
  def startFolder(location: Location): Location
  def close(): Unit

@ApplicationScoped
class DefaultSearchService(
    vfs: Vfs,
    mounts: MountManager,
    appThread: AppThread,
    changes: VfsChangeBus,
    jobs: JobManager,
    workspace: Instance[Workspace]
) extends SearchService:
  private val searches = new ConcurrentHashMap[String, SearchJob]()
  private val counter  = new AtomicLong(0)
  private val executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("jcommander-search-", 0).factory())

  // What keeps a search: holds by id and the ids open tabs show; both on the `AppThread`.
  private val holds    = mutable.HashMap.empty[String, Int]
  private var shown    = Set.empty[String]
  private var tabWatch = Option.empty[Subscription]

  /** Renames and moves of the file operation that just ended; read and written on the `AppThread`. */
  private val pendingMoves = mutable.ArrayBuffer.empty[(Location, Location)]

  // A finished rename or move tells where hits went; its changes follow on the bus right after.
  private val finishedSubscription = jobs.onFinished { job =>
    val moves = SearchMoves.of(job.request)
    if moves.nonEmpty then
      pendingMoves ++= moves
      appThread.execute(() => pendingMoves --= moves)
  }

  // Hits follow copies, moves and deletions made by jobs (§6.5), also after the search ended.
  private val changeSubscription = changes.subscribe { event =>
    if SearchJob.idOf(event.location).isEmpty then revalidate(event.location)
  }

  override def start(request: SearchRequest): Either[String, SearchJob] =
    SearchMatcher.compile(request).map { matcher =>
      val job = new SearchJob(counter.incrementAndGet().toString, request)
      searches.put(job.id, job)
      watchTabs()
      jobs.show(job)
      executor.execute(() => walk(job, matcher))
      job
    }

  override def find(id: String): Option[SearchJob] = Option(searches.get(id))

  override def stop(job: SearchJob): Unit = job.token.cancel()

  override def hold(job: SearchJob): AutoCloseable =
    watchTabs()
    holds.updateWith(job.id)(count => Some(count.getOrElse(0) + 1))
    var open = true
    () =>
      if open then
        open = false
        holds.updateWith(job.id)(_.map(_ - 1).filter(_ > 0))
        releaseUnused(job)

  override def release(job: SearchJob): Unit =
    stop(job)
    searches.remove(job.id, job)
    holds.remove(job.id)
    jobs.hide(job)

  private def releaseUnused(job: SearchJob): Unit =
    if !holds.contains(job.id) && !shown.contains(job.id) then release(job)

  /** Follows which searches the tabs of all panels show; a search no tab shows any more is
    * released unless something holds it.
    */
  private def watchTabs(): Unit =
    if tabWatch.isEmpty && workspace.isResolvable then
      val panels = workspace.get.panels
      val showing = computed {
        panels().asSeq.iterator
          .flatMap(_.tabs().asSeq)
          .flatMap(_.view.capability[HasLocation])
          .flatMap(view => SearchJob.idOf(view.location()))
          .toSet
      }
      shown = showing.get
      tabWatch = Some(showing.onChange { (_, now) =>
        val gone = shown -- now
        shown = now
        gone.iterator.flatMap(find).foreach(releaseUnused)
      })

  override def startFolder(location: Location): Location =
    SearchJob.idOf(location).flatMap(find).map(_.request.root).getOrElse(location)

  override def close(): Unit =
    tabWatch.foreach(_.close())
    tabWatch = None
    finishedSubscription.close()
    changeSubscription.close()
    searches.values.forEach(_.token.cancel())
    executor.shutdownNow()

  private def walk(job: SearchJob, matcher: SearchMatcher): Unit =
    given Cancel = job.token
    val root    = job.request.root
    val pending = new java.util.ArrayDeque[(Location, Int)]()
    val buffer  = mutable.ArrayBuffer.empty[Item]
    var current = Option(root)
    var listed  = 0L
    var lastFlush = 0L

    def flush(force: Boolean): Unit =
      val now = System.nanoTime()
      if force || now - lastFlush >= SearchTiming.FlushNanos || buffer.size >= SearchTiming.FlushHits then
        lastFlush = now
        val chunk  = buffer.toVector
        val folder = current
        val count  = listed
        buffer.clear()
        appThread.execute { () =>
          job.append(chunk, folder, count)
          announce(job, force = false)
        }

    val (outcome, failure) =
      try
        pending.push(root -> 0)
        while !pending.isEmpty do
          job.token.check()
          val (directory, depth) = pending.pop()
          current = Some(directory)
          flush(force = false)
          val subfolders = mutable.ArrayBuffer.empty[Location]
          val candidates = mutable.ArrayBuffer.empty[Item]
          try
            vfs.listBatches(directory) { batch =>
              batch.foreach { entry =>
                if !matcher.excluded(entry.name) then
                  val location = directory / entry.name
                  if matcher.matches(entry) then
                    if !matcher.readsContent then buffer += Item(location, entry)
                    else candidates += Item(location, entry)
                  if entry.kind == EntryKind.Directory && matcher.descends(depth + 1) then subfolders += location
              }
              flush(force = false)
            }
            listed += 1
          catch
            // Unreadable subfolders are skipped; only the start folder fails the search.
            case e: VfsException if e.error != VfsError.Cancelled && directory != root => ()
          // Contents are read after the listing, so a provider never lists and reads at once.
          candidates.foreach { candidate =>
            if contains(candidate.location, matcher) then
              buffer += candidate
              flush(force = false)
          }
          subfolders.reverseIterator.foreach(folder => pending.push(folder -> (depth + 1)))
        JobState.Finished -> None
      catch
        case e: VfsException if e.error == VfsError.Cancelled => JobState.Cancelled -> None
        case _: InterruptedException                         => JobState.Cancelled -> None
        case e: VfsException                                 => JobState.Failed -> Some(e.error)
        case NonFatal(e) =>
          JobState.Failed -> Some(VfsError.IoFailure(Option(e.getMessage).getOrElse(e.getClass.getSimpleName)))

    current = None
    flush(force = true)
    appThread.execute { () =>
      job.finish(outcome, failure)
      announce(job, force = true)
    }

  /** Whether the file's text contains the content filter's text; unreadable files do not, and neither do
    * encrypted ones whose password is not known yet.
    */
  private def contains(file: Location, matcher: SearchMatcher)(using cancel: Cancel): Boolean =
    given Cancel = Cancel.unattended(cancel)
    matcher.contentFinder.exists { finder =>
      try
        mounts.withSession(file.root) { session =>
          Using.resource(session.read(file.path))(channel => finder.find(buffer => channel.read(buffer)))
        }
      catch
        case e: VfsException if e.error == VfsError.Cancelled => throw e
        case _: InterruptedException                         => throw VfsException(VfsError.Cancelled)
        case NonFatal(_)                                     => false
    }

  /** Tells list views on `search:<id>` to reload; throttled while hits stream in. */
  private def announce(job: SearchJob, force: Boolean): Unit =
    val now = System.nanoTime()
    if force || now - job.lastAnnounced >= SearchTiming.AnnounceNanos then
      job.lastAnnounced = now
      changes.publish(VfsChanged(job.location, ChangeKind.Refreshed))

  /** Re-reads hits a change may have touched; on the `AppThread`. */
  private def revalidate(changed: Location): Unit =
    val folder = changed.parent.getOrElse(changed)
    def affects(hit: Location): Boolean =
      hit == changed || hit.parent.contains(folder) ||
        (hit.root == changed.root && hit.path.startsWith(changed.path) && hit.path != changed.path)
    searches.values.asScala.foreach { job =>
      val affected = job.published.filter(hit => affects(hit.location)).map(hit => hit -> relocated(hit.location))
      if affected.nonEmpty then
        executor.execute { () =>
          val updates = affected.map((hit, target) => hit.location -> reread(hit, target)).toMap
          appThread.execute { () =>
            if job.revise(updates) then announce(job, force = true)
          }
        }
    }

  /** Where a hit went by a rename or move that just ended. */
  private def relocated(hit: Location): Option[Location] =
    pendingMoves.reverseIterator.collectFirst {
      case (from, to) if hit == from => to
      case (from, to) if hit.root == from.root && hit.path.startsWith(from.path) && hit.path != from.path =>
        Location(to.root, VfsPath(to.path.segments ++ hit.path.segments.drop(from.path.segments.size)))
    }

  /** The hit as it is now: at its new location, still where it was, or gone (`None`). */
  private def reread(hit: Item, target: Option[Location]): Option[Item] =
    given Cancel = Cancel.Uncancelled
    // Some(None): gone; None: unknown, so the hit stays as it is.
    def look(at: Location): Option[Option[Entry]] =
      try Some(Some(vfs.stat(at)))
      catch
        case e: VfsException if e.error.isInstanceOf[VfsError.NotFound] => Some(None)
        case NonFatal(_)                                                => None
    target.flatMap(to => look(to).flatten.map(entry => Item(to, entry.copy(name = to.name)))) match
      case moved @ Some(_) => moved
      case None =>
        look(hit.location) match
          case Some(Some(entry)) => Some(Item(hit.location, entry.copy(name = hit.entry.name)))
          case Some(None)        => None
          case None              => Some(hit)

private object SearchTiming:
  final val FlushNanos    = 100_000_000L
  final val FlushHits     = 500
  final val AnnounceNanos = 300_000_000L

/** Old and new locations of what a file operation renames or moves. */
private object SearchMoves:
  def of(request: OperationRequest): Seq[(Location, Location)] = request match
    case OperationRequest.Rename(source, name) => source.parent.map(parent => source -> (parent / name)).toSeq
    case OperationRequest.Transfer(sources, directory, true, asName) =>
      sources.map(source => source -> (directory / asName.getOrElse(source.name)))
    case OperationRequest.Relocate(moves, _) => moves
    case _ => Nil

/** Read-only provider of the virtual `search:<id>` roots (§4.4). Its entries carry their real
  * location in [[Entry.origin]], so every command acts on the files themselves.
  */
@ApplicationScoped
class SearchVfsProvider(searches: SearchService) extends VfsProvider:
  override val scheme: String = SearchJob.Scheme

  override def open(root: RootRef)(using Cancel): VfsSession = root match
    case RootRef.Virtual(SearchJob.Scheme, id) => new SearchSession(id)
    case other                                 => throw VfsException(VfsError.Unsupported(s"scheme '${other.scheme}'"))

  private final class SearchSession(id: String) extends VfsSession:
    private def unsupported: Nothing = throw VfsException(VfsError.Unsupported("search results"))

    private def job(path: VfsPath): SearchJob =
      searches.find(id).filter(_ => path.isEmpty).getOrElse(
        throw VfsException(VfsError.NotFound(Location(RootRef.Virtual(SearchJob.Scheme, id), path).toUri))
      )

    override def capabilities: Set[VfsCapability] = Set.empty

    override def list(dir: VfsPath)(using Cancel): Iterator[Seq[Entry]] =
      job(dir).published.iterator.map(hit => hit.entry.copy(origin = Some(hit.location))).grouped(512)

    /** The root's name is the search's label, which list views show as title. */
    override def stat(path: VfsPath)(using Cancel): Entry =
      Entry(job(path).label, EntryKind.Directory, None, None)

    override def read(path: VfsPath)(using Cancel): ReadChannel                    = unsupported
    override def write(path: VfsPath, mode: WriteMode)(using Cancel): WriteChannel = unsupported
    override def createDirectory(path: VfsPath)(using Cancel): Unit                = unsupported
    override def rename(from: VfsPath, to: VfsPath)(using Cancel): Unit            = unsupported
    override def delete(path: VfsPath)(using Cancel): Unit                         = unsupported
    override def localPath(path: VfsPath): Option[java.nio.file.Path]              = None
    override def close(): Unit                                                     = ()

/** UI port of the search dialog (§11): the UI renders it, the core runs the search. */
@reflect
trait SearchDialog:
  def open(start: Location, panel: PanelHandle): Unit

@Singleton
class SearchCommands(searches: SearchService, dialog: SearchDialog) extends CommandSet:
  @Command("search.open")
  def openSearch(loc: HasLocation, workspace: Workspace): Unit =
    workspace.activePanel.get.foreach(panel => dialog.open(searches.startFolder(loc.location.get), panel))
