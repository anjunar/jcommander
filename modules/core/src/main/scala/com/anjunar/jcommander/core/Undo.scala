package com.anjunar.jcommander.core

import java.time.Instant
import scala.collection.mutable

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.TrashService
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.{ListProperty, ReadOnlyProperty, computed}
import com.anjunar.scalaee.reflection.annotation.reflect

/** One step `edit.undo` takes back. */
enum UndoStep:
  /** Entries `command` (`file.rename`, `file.move`, `file.multiRename`) put somewhere else: `from` → `to`. */
  case Moved(command: String, moves: Vector[(Location, Location)])

  /** Entries `file.trash` put in the trash, each with the time it went there. */
  case Trashed(entries: Vector[(Location, Instant)])

  def count: Int = this match
    case Moved(_, moves)  => moves.size
    case Trashed(entries) => entries.size

enum UndoResult:
  case NothingToUndo
  case Started(step: UndoStep)

  /** The step was taken from the history, but the trash of this system cannot give entries back. */
  case TrashNotRestorable

/** The renames, moves and trashings of this session, newest last, and taking the newest back. Only what an
  * operation really did is recorded: entries it skipped stay out, and so do folders merged into one found at
  * the target. Taking a step back runs as a file operation of its own, which is not recorded again.
  */
@reflect
trait UndoHistory:
  def last: ReadOnlyProperty[Option[UndoStep]]
  def undo(): UndoResult

@Singleton
class DefaultUndoHistory(jobs: JobManager, operations: OperationService, trash: TrashService) extends UndoHistory:
  private val steps = ListProperty[UndoStep]()
  // The requests this history submitted itself; identity, since two requests may be equal.
  private val own = mutable.ArrayBuffer.empty[OperationRequest]

  override val last: ReadOnlyProperty[Option[UndoStep]] = computed { steps().asSeq.lastOption }

  jobs.onFinished(record)

  private def record(job: OperationJob): Unit =
    val index = own.indexWhere(_ eq job.request)
    if index >= 0 then own.remove(index)
    else
      UndoHistory.stepOf(job.request, job.outcome).foreach { step =>
        steps.add(step)
        if steps.size > UndoHistory.Limit then steps.removeAt(0)
      }

  override def undo(): UndoResult =
    steps.snapshot.lastOption match
      case None => UndoResult.NothingToUndo
      case Some(step) =>
        steps.removeAt(steps.size - 1)
        step match
          case UndoStep.Trashed(_) if !trash.restorable => UndoResult.TrashNotRestorable
          case _ =>
            UndoHistory.reverse(step).foreach { request =>
              own += request
              operations.submit(request)
            }
            UndoResult.Started(step)

object UndoHistory:
  /** Steps kept; older ones are dropped. */
  final val Limit = 50

  /** The step a finished operation adds to the history, from what it did. */
  def stepOf(request: OperationRequest, outcome: OperationOutcome): Option[UndoStep] = request match
    case OperationRequest.Transfer(_, _, true, _) | OperationRequest.Rename(_, _) |
        OperationRequest.Relocate(_, "file.multiRename") =>
      Option.when(outcome.relocated.nonEmpty)(UndoStep.Moved(request.commandId, outcome.relocated))
    case OperationRequest.Remove(_, true) =>
      Option.when(outcome.trashed.nonEmpty)(UndoStep.Trashed(outcome.trashed))
    case _ => None

  /** The operations that take `step` back. Renames within a folder go back as one batch, so swapped names
    * swap back. Moves go back the way they came, across volumes and servers, the name changed on a conflict
    * changed back; one operation per folder they came from.
    */
  def reverse(step: UndoStep): Vector[OperationRequest] = step match
    case UndoStep.Moved(_, moves) =>
      val (renames, moved) = moves.partition((from, to) => from.root == to.root && from.parent == to.parent)
      val (sameName, otherName) = moved.partition((from, to) => from.name == to.name)
      val back = Vector.newBuilder[OperationRequest]
      if renames.nonEmpty then back += OperationRequest.Relocate(renames.map(_.swap), "edit.undo")
      sameName.flatMap(_._1.parent).distinct.foreach { directory =>
        back += OperationRequest.Transfer(sameName.collect { case (from, to) if from.parent.contains(directory) => to }, directory, move = true)
      }
      otherName.foreach { (from, to) =>
        from.parent.foreach(directory => back += OperationRequest.Transfer(Vector(to), directory, move = true, Some(from.name)))
      }
      back.result()
    case UndoStep.Trashed(entries) => Vector(OperationRequest.Restore(entries))

@Singleton
class UndoCommands(history: UndoHistory) extends CommandSet:
  private val possible: ReadOnlyProperty[Boolean] = computed { history.last().isDefined }

  override def available(id: String): Option[ReadOnlyProperty[Boolean]] =
    Option.when(id == "edit.undo")(possible)

  /** Takes the newest rename, move or trashing back. */
  @Command("edit.undo")
  def undo(workspace: Workspace): Unit =
    history.undo() match
      case UndoResult.NothingToUndo      => workspace.postNotice(Message.of("undo.nothing"))
      case UndoResult.TrashNotRestorable => workspace.postNotice(Message.of("undo.trashUnsupported"))
      case UndoResult.Started(step)      => workspace.postNotice(Message.of("undo.started", "count" -> step.count))
