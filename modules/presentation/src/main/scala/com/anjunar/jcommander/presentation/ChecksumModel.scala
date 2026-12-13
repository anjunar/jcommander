package com.anjunar.jcommander.presentation

import java.nio.charset.StandardCharsets.UTF_8
import scala.util.Using
import scala.util.control.NonFatal

import com.anjunar.jcommander.core.*
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.Interaction
import com.anjunar.scalaee.property.{ListProperty, Property, ReadOnlyListProperty, ReadOnlyProperty, Subscription, computed}

/** How a file of the checksum dialog stands. */
enum ChecksumState:
  /** Not hashed yet. */
  case Waiting

  /** Hashed, with nothing to compare it with. */
  case Done
  case Match, Mismatch

  /** The checksum file lists it, but there is no such file. */
  case Missing
  case Failed

/** A file of the checksum dialog. `expected` is the hash a checksum file lists for it. */
final case class ChecksumRow(
    name: String,
    location: Location,
    size: Long,
    algorithm: Option[HashAlgorithm],
    expected: Option[String] = None,
    hex: Option[String] = None,
    problem: Option[Message] = None,
    missing: Boolean = false
):
  /** Whether it still has to be hashed. */
  def todo: Boolean = !missing && problem.isEmpty && algorithm.isDefined

final case class ChecksumProgress(files: Int, totalFiles: Int, bytes: Long, totalBytes: Long):
  def fraction: Double =
    if totalBytes > 0 then math.min(1.0, bytes.toDouble / totalBytes)
    else if totalFiles > 0 then files.toDouble / totalFiles
    else 0.0

/** What the checksum dialog works on: entries of a panel, or the list of a checksum file. */
enum ChecksumSource:
  case Files(folder: Location, items: Seq[Item])
  case Listing(file: Location)

/** View-model of the checksum dialog, without JavaFX. Hashes files in the background with one
  * algorithm, compares them with a pasted hash or checks what a checksum file lists, and writes the
  * results as a checksum file.
  */
final class ChecksumModel(
    val source: ChecksumSource,
    service: ChecksumService,
    content: ContentService,
    tasks: Tasks,
    interaction: Interaction,
    initial: HashAlgorithm = HashAlgorithm.Sha256
):
  import ChecksumModel.*

  val verifying: Boolean = source match
    case _: ChecksumSource.Listing => true
    case _                         => false

  /** The folder names are relative to; a new checksum file goes here. */
  val folder: Location = source match
    case ChecksumSource.Files(at, _)  => at
    case ChecksumSource.Listing(file) => file.parent.getOrElse(file)

  /** The hash function when calculating; changing it calculates again. */
  val algorithm: Property[HashAlgorithm] = Property(initial)

  /** A hash to compare with, as typed or pasted; one of another length switches the algorithm. */
  val expected: Property[String] = Property("")
  val pasted: ReadOnlyProperty[Option[String]] = computed(Checksums.parseHash(expected()))

  private val rowsProp     = ListProperty[ChecksumRow]()
  private val runningProp  = Property(false)
  private val progressProp = Property(ChecksumProgress(0, 0, 0L, 0L))
  private val problemProp  = Property(Option.empty[Message])
  private val stoppedProp  = Property(false)
  private val savedProp    = Property(Option.empty[String])
  private var task         = Option.empty[CancelToken]
  private var started      = false

  val rows: ReadOnlyListProperty[ChecksumRow]       = rowsProp
  val running: ReadOnlyProperty[Boolean]            = runningProp
  val progress: ReadOnlyProperty[ChecksumProgress]  = progressProp
  val problem: ReadOnlyProperty[Option[Message]]    = problemProp

  /** Whether the hashes can be saved as a checksum file in [[folder]]. */
  val canSave: ReadOnlyProperty[Boolean] = computed {
    !verifying && !runningProp() && !folder.root.isInstanceOf[RootRef.Virtual] && rowsProp().asSeq.exists(_.hex.isDefined)
  }

  val status: ReadOnlyProperty[Message] = computed {
    val all = rowsProp().asSeq
    def count(state: ChecksumState) = all.count(row => stateOf(row, pasted(), all.size) == state)
    problemProp() match
      case Some(message) => message
      case None if runningProp() =>
        val now = progressProp()
        Message.of("checksum.running", "done" -> now.files, "total" -> now.totalFiles)
      case None if stoppedProp() => Message.of("checksum.stopped")
      case None if savedProp().isDefined => Message.of("checksum.saved", "name" -> savedProp().get)
      case None if verifying =>
        val (good, bad, missing, failed) =
          (count(ChecksumState.Match), count(ChecksumState.Mismatch), count(ChecksumState.Missing), count(ChecksumState.Failed))
        if all.isEmpty then Message.of("checksum.emptyList")
        else if good == all.size then Message.of("checksum.allGood", "count" -> good)
        else Message.of("checksum.verified", "good" -> good, "bad" -> (bad + failed), "missing" -> missing)
      case None =>
        val hashed = all.count(_.hex.isDefined)
        val failed = count(ChecksumState.Failed)
        if expected().trim.nonEmpty then
          pasted() match
            case None => Message.of("checksum.invalidHash")
            case Some(hex) =>
              all.find(_.hex.contains(hex)) match
                case Some(row) => Message.of("checksum.match", "name" -> row.name)
                case None      => Message.of("checksum.noMatch")
        else if failed > 0 then Message.of("checksum.someFailed", "count" -> hashed, "failed" -> failed)
        else Message.of("checksum.done", "count" -> hashed, "algorithm" -> algorithm().title)
  }

  private val subscriptions: Seq[Subscription] = Seq(
    pasted.onChange { (_, now) =>
      savedProp.set(None)
      if !verifying then
        now.flatMap(hex => HashAlgorithm.ofLength(hex.length)).filter(_ != algorithm.get).foreach(algorithm.set)
    },
    algorithm.onChange((_, _) => if started && !verifying then start())
  )

  /** How `row` stands; a pasted hash marks the file it matches (a single file also when it does not). */
  def stateOf(row: ChecksumRow): ChecksumState = stateOf(row, pasted.get, rowsProp.size)

  private def stateOf(row: ChecksumRow, pastedHash: Option[String], count: Int): ChecksumState =
    if row.missing then ChecksumState.Missing
    else if row.problem.isDefined then ChecksumState.Failed
    else
      row.hex match
        case None => ChecksumState.Waiting
        case Some(hex) =>
          row.expected match
            case Some(want) => if want == hex then ChecksumState.Match else ChecksumState.Mismatch
            case None =>
              pastedHash match
                case Some(want) if want == hex => ChecksumState.Match
                case Some(_) if count == 1     => ChecksumState.Mismatch
                case _                         => ChecksumState.Done

  /** Hashes everything (again); a calculation still running stops first. */
  def start(): Unit =
    task.foreach(_.cancel())
    started = true
    val chosen = algorithm.get
    Property.batch {
      rowsProp.clear()
      progressProp.set(ChecksumProgress(0, 0, 0L, 0L))
      problemProp.set(None)
      stoppedProp.set(false)
      savedProp.set(None)
      runningProp.set(true)
    }
    task = Some(
      tasks.runReporting[Step, Vector[Hashed]]((cancel, report) => work(chosen, report)(using cancel))(apply, finish)
    )

  def stop(): Unit =
    if runningProp.get then
      task.foreach(_.cancel())
      task = None
      Property.batch {
        runningProp.set(false)
        stoppedProp.set(true)
      }

  /** What "Copy" puts on the clipboard: the hash of one file, or checksum-file lines for several.
    * `selected` empty means all rows.
    */
  def copyText(selected: Seq[ChecksumRow]): Option[String] =
    (if selected.nonEmpty then selected else rowsProp.snapshot).filter(_.hex.isDefined) match
      case Seq()    => None
      case Seq(one) => one.hex
      case many     => Some(ChecksumFile.render(many.map(row => row.name -> row.hex.get)))

  /** The hashes as a checksum file, one `hash *name` line per hashed file. */
  def listing: String = ChecksumFile.render(rowsProp.snapshot.flatMap(row => row.hex.map(row.name -> _)))

  /** Name of a new checksum file: the file's name for one file, else the folder's. */
  def suggestedName: String =
    val base = rowsProp.snapshot match
      case Seq(one)              => one.name.split('/').last
      case _ if folder.isRoot    => "checksums"
      case _                     => folder.name
    s"$base.${algorithm.get.extension}"

  /** Asks for a name and writes [[listing]] into [[folder]]; an existing file is replaced on request. */
  def save(): Unit =
    if canSave.get then
      interaction
        .askText(Message.of("checksum.saveTitle"), Message.of("checksum.saveName"), suggestedName)
        .map(_.trim)
        .filter(_.nonEmpty)
        .foreach { name =>
          val target = folder / name
          val text   = listing
          tasks.run(cancel => service.find(target)(using cancel).isDefined) {
            case Right(true) if !interaction.confirm(Message.of("checksum.saveTitle"), Message.of("checksum.replace", "name" -> name)) => ()
            case Right(_)    => write(target, name, text)
            case Left(error) => interaction.showError(Message.of("checksum.saveTitle"), error.toMessage)
          }
        }

  private def write(target: Location, name: String, text: String): Unit =
    tasks.run(cancel => content.save(target, text.getBytes(UTF_8))(using cancel)) {
      case Right(_)    => savedProp.set(Some(name))
      case Left(error) => interaction.showError(Message.of("checksum.saveTitle"), error.toMessage)
    }

  def close(): Unit =
    task.foreach(_.cancel())
    subscriptions.foreach(_.close())

  // --- background work -----------------------------------------------------------------------------

  private def work(chosen: HashAlgorithm, report: Step => Unit)(using cancel: Cancel): Vector[Hashed] =
    val listed = source match
      case ChecksumSource.Files(at, items) =>
        service.collect(at, items).map(target => ChecksumRow(target.name, target.location, target.size, Some(chosen)))
      case ChecksumSource.Listing(file) =>
        val text     = Using.resource(content.open(file))(_.readText(ListLimit))
        val fallback = HashAlgorithm.ofFileName(file.name)
        ChecksumFile.parse(text).map { entry =>
          val location = ChecksumFile.resolve(folder, entry.name)
          // A BSD line names its algorithm; otherwise the name of the checksum file decides before the length.
          val kind =
            if entry.tag.isDefined then entry.algorithm
            else fallback.filter(_.hexLength == entry.hex.length).orElse(entry.algorithm)
          val size = service.find(location)
          ChecksumRow(
            entry.name,
            location,
            size.getOrElse(0L),
            kind,
            expected = Some(entry.hex),
            problem = Option.when(kind.isEmpty)(Message.of("checksum.unknownAlgorithm")),
            missing = size.isEmpty
          )
        }
    val todo  = listed.indices.filter(i => listed(i).todo)
    var now   = ChecksumProgress(0, todo.size, 0L, todo.iterator.map(listed(_).size).sum)
    val ready = Vector.newBuilder[Hashed]
    var last  = System.nanoTime()
    report(Step.Listed(listed, now))

    def flush(force: Boolean): Unit =
      val time = System.nanoTime()
      if force || time - last >= ReportNanos then
        last = time
        report(Step.Progress(ready.result(), now))
        ready.clear()

    todo.foreach { index =>
      val row    = listed(index)
      val before = now.bytes
      val outcome =
        try
          Right(service.hash(row.location, row.algorithm.get) { read =>
            now = now.copy(bytes = before + read)
            flush(force = false)
          })
        catch
          case e: VfsException if e.error != VfsError.Cancelled => Left(e.error)
          case e: InterruptedException                         => throw e
          case NonFatal(e) if !cancel.isCancelled =>
            Left(VfsError.IoFailure(Option(e.getMessage).getOrElse(e.getClass.getSimpleName)))
      cancel.check()
      now = now.copy(files = now.files + 1)
      ready += index -> outcome
      flush(force = false)
    }
    ready.result()

  private def apply(step: Step): Unit = step match
    case Step.Listed(listed, now) =>
      Property.batch {
        rowsProp.setAll(listed)
        progressProp.set(now)
      }
    case Step.Progress(results, now) =>
      Property.batch {
        store(results)
        progressProp.set(now)
      }

  private def finish(outcome: Either[VfsError, Vector[Hashed]]): Unit =
    task = None
    Property.batch {
      outcome match
        case Right(results) =>
          store(results)
          progressProp.set(progressProp.get.copy(files = progressProp.get.totalFiles, bytes = progressProp.get.totalBytes))
        case Left(VfsError.Cancelled) => ()
        case Left(error)              => problemProp.set(Some(error.toMessage))
      runningProp.set(false)
    }

  private def store(results: Vector[Hashed]): Unit =
    results.foreach { (index, outcome) =>
      if index < rowsProp.size then
        val row = rowsProp(index)
        rowsProp.update(index, outcome.fold(error => row.copy(problem = Some(error.toMessage)), hex => row.copy(hex = Some(hex))))
    }

object ChecksumModel:
  /** A checksum file larger than this is not read. */
  final val ListLimit: Long = 16L << 20

  private final val ReportNanos = 100_000_000L

  private type Hashed = (Int, Either[VfsError, String])

  private enum Step:
    case Listed(rows: Vector[ChecksumRow], progress: ChecksumProgress)
    case Progress(results: Vector[Hashed], progress: ChecksumProgress)
