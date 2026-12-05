package com.anjunar.jcommander.domain

enum OperationRequest:
  case Transfer(sources: Vector[Location], directory: Location, move: Boolean, asName: Option[String] = None)
  case Rename(source: Location, name: String)
  case Create(directory: Location, name: String, folder: Boolean)
  case Remove(sources: Vector[Location], trash: Boolean)

  def commandId: String = this match
    case Transfer(_, _, true, _)        => "file.move"
    case Transfer(_, _, false, Some(_)) => "file.copyAs"
    case Transfer(_, _, false, None)    => "file.copy"
    case Rename(_, _)                   => "file.rename"
    case Create(_, _, true)             => "file.makeDirectory"
    case Create(_, _, false)            => "file.newFile"
    case Remove(_, true)                => "file.trash"
    case Remove(_, false)               => "file.delete"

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

final case class OperationProgress(
    totalItems: Long = 0L,
    totalBytes: Long = 0L,
    itemsDone: Long = 0L,
    bytesDone: Long = 0L,
    skipped: Long = 0L,
    current: Option[Location] = None
)
