package com.anjunar.jcommander.domain

import java.time.Instant

enum OperationRequest:
  case Transfer(sources: Vector[Location], directory: Location, move: Boolean, asName: Option[String] = None)
  case Rename(source: Location, name: String)
  case Create(directory: Location, name: String, folder: Boolean)
  case Remove(sources: Vector[Location], trash: Boolean)

  /** Synchronizing two folders ([[SyncPlan]]): every copy lands on its exact target path, replacing a
    * file and merging into a folder found there without asking; removals go to the trash when `trash`.
    */
  case Sync(copies: Vector[(Location, Location)], removals: Vector[Location], trash: Boolean)

  /** Renames or moves entries within their root to exact new paths, as one job: the multi-rename,
    * and undoing a move. Moves whose target is another moved entry, or only differs from it in case,
    * go through a temporary name, so names can be swapped. `command` is the command it runs for.
    */
  case Relocate(moves: Vector[(Location, Location)], command: String = "file.multiRename")

  /** Takes entries back out of the trash to where they were (`edit.undo`): each the newest the trash holds
    * of its location that went there at the given time or later.
    */
  case Restore(entries: Vector[(Location, Instant)])

  def commandId: String = this match
    case Transfer(_, _, true, _)        => "file.move"
    case Transfer(_, _, false, Some(_)) => "file.copyAs"
    case Transfer(_, _, false, None)    => "file.copy"
    case Rename(_, _)                   => "file.rename"
    case Create(_, _, true)             => "file.makeDirectory"
    case Create(_, _, false)            => "file.newFile"
    case Remove(_, true)                => "file.trash"
    case Remove(_, false)               => "file.delete"
    case Sync(_, _, _)                  => "compare.sync"
    case Relocate(_, command)           => command
    case Restore(_)                     => "edit.undo"

object OperationRequest:
  def child(directory: Location, name: String): Location =
    if name.isEmpty || name == "." || name == ".." ||
        name.exists(c => c == '/' || c == '\\' || c == '\u0000')
    then throw VfsException(VfsError.InvalidName(name))
    directory / name

enum OperationAction:
  case Replace, ReplaceOlder, Merge, Rename, Skip, Retry, Abort

enum DecisionScope:
  case Entry, Similar, All

final case class OperationDecision(
    action: OperationAction,
    scope: DecisionScope = DecisionScope.Entry,
    name: Option[String] = None
)

enum OperationQuestion:
  case Conflict(source: Location, destination: Location, incoming: Entry, existing: Entry, mergeAllowed: Boolean = true)
  case Failure(location: Location, error: VfsError)

  def actions: Vector[OperationAction] = this match
    case Conflict(_, _, incoming, existing, mergeAllowed) =>
      val replacement = (incoming.kind, existing.kind) match
        case (EntryKind.Directory, EntryKind.Directory) if mergeAllowed => Vector(OperationAction.Merge)
        case (EntryKind.File, EntryKind.File) =>
          if incoming.modified.isDefined && existing.modified.isDefined then
            Vector(OperationAction.Replace, OperationAction.ReplaceOlder)
          else Vector(OperationAction.Replace)
        case _ => Vector.empty
      replacement ++ Vector(OperationAction.Rename, OperationAction.Skip, OperationAction.Abort)
    case Failure(_, _) => Vector(OperationAction.Retry, OperationAction.Skip, OperationAction.Abort)

/** What the scan before an operation has found so far; links count as files. */
final case class OperationCount(files: Long = 0L, folders: Long = 0L, bytes: Long = 0L)

/** Where a trash stands with one entry of a request: Windows looks at everything in a folder first, then moves it
  * in one step that reports nothing and cannot be stopped.
  */
enum TrashProgress:
  case Checking(entries: Long)
  case Moving

/** `trash` is set while a trash works on `current`; `itemsDone` then includes the entries it has checked. */
final case class OperationProgress(
    totalItems: Long = 0L,
    totalBytes: Long = 0L,
    itemsDone: Long = 0L,
    bytesDone: Long = 0L,
    skipped: Long = 0L,
    current: Option[Location] = None,
    trash: Option[TrashProgress] = None
)
