package com.anjunar.jcommander.domain

import java.time.Instant
import java.util.Locale
import scala.collection.mutable

/** How the two sides of one relative path compare ("Verzeichnisse vergleichen"). */
enum CompareStatus:
  /** Same size and date (with the content compare: same bytes). */
  case Equal

  /** Both sides exist, the left one was changed later. */
  case LeftNewer

  /** Both sides exist, the right one was changed later. */
  case RightNewer

  /** Both sides exist with the same date but different size or content. */
  case Different
  case LeftOnly, RightOnly

  /** A file on one side, a folder on the other. */
  case Mismatch

/** What synchronizing does with one compared path. */
enum SyncAction:
  case Skip, CopyRight, CopyLeft, DeleteLeft, DeleteRight

/** Which way synchronizing goes: both ways (the newer side wins), or one way only. */
enum SyncDirection:
  case Both, LeftToRight, RightToLeft

/** @param byContent        compare the bytes of files of the same size, so a copy with a new date counts as equal
  * @param ignoreDate       only size (and content) decide; then there is no "newer"
  * @param toleranceSeconds dates closer than this are the same: FAT keeps two seconds, many servers whole seconds
  */
final case class CompareOptions(
    recursive: Boolean = true,
    byContent: Boolean = false,
    ignoreDate: Boolean = false,
    toleranceSeconds: Long = 2L
)

/** One compared path below both roots. `leftPath` and `rightPath` are relative to their roots and
  * differ only where names were paired regardless of case; a one-sided entry has the path its copy
  * would get on the other side. Folders that exist on both sides are no rows of their own while
  * comparing recursively: their contents are.
  */
final case class CompareRow(
    leftPath: VfsPath,
    rightPath: VfsPath,
    left: Option[Entry],
    right: Option[Entry],
    status: CompareStatus
):
  /** The path to show: the left one where the left side exists. */
  def path: VfsPath = if left.isDefined then leftPath else rightPath

  def name: String = path.name.getOrElse("")

  def isDirectory: Boolean = left.orElse(right).exists(_.isDirectory)

  /** The actions that make sense here: a one-sided entry is copied over or deleted, a two-sided
    * one is copied either way, a file facing a folder is left alone.
    */
  def allowedActions: Vector[SyncAction] = status match
    case CompareStatus.LeftOnly  => Vector(SyncAction.CopyRight, SyncAction.DeleteLeft, SyncAction.Skip)
    case CompareStatus.RightOnly => Vector(SyncAction.CopyLeft, SyncAction.DeleteRight, SyncAction.Skip)
    case CompareStatus.Mismatch  => Vector(SyncAction.Skip)
    case _                       => Vector(SyncAction.CopyRight, SyncAction.CopyLeft, SyncAction.Skip)

object CompareRow:
  /** A row whose path is the same on both sides. */
  def at(path: VfsPath, left: Option[Entry], right: Option[Entry], status: CompareStatus): CompareRow =
    CompareRow(path, path, left, right, status)

/** What a synchronization does: copies onto an exact target path (replacing files, merging folders)
  * and removals.
  */
final case class SyncPlan(copies: Vector[(Location, Location)], removals: Vector[Location]):
  def isEmpty: Boolean = copies.isEmpty && removals.isEmpty

object SyncPlan:
  /** The plan of `rows` with their actions between the roots `left` and `right`. */
  def of(left: Location, right: Location, rows: Seq[(CompareRow, SyncAction)]): SyncPlan =
    def at(root: Location, path: VfsPath): Location = path.segments.foldLeft(root)(_ / _)
    val copies   = Vector.newBuilder[(Location, Location)]
    val removals = Vector.newBuilder[Location]
    rows.foreach { (row, action) =>
      if row.allowedActions.contains(action) then
        action match
          case SyncAction.CopyRight   => copies += at(left, row.leftPath) -> at(right, row.rightPath)
          case SyncAction.CopyLeft    => copies += at(right, row.rightPath) -> at(left, row.leftPath)
          case SyncAction.DeleteLeft  => removals += at(left, row.leftPath)
          case SyncAction.DeleteRight => removals += at(right, row.rightPath)
          case SyncAction.Skip        => ()
    }
    SyncPlan(copies.result(), removals.result())

/** Pure rules of comparing two folders: pairing entries, judging a pair, the default action. */
object DirectoryComparison:

  /** The entries of one folder level in pairs: exact names first, then names that differ only in
    * case (file systems such as NTFS do not tell them apart) when that pairing is unique. Folders come
    * first, then natural name order.
    */
  def pair(left: Seq[Entry], right: Seq[Entry]): Vector[(Option[Entry], Option[Entry])] =
    val rightByName = mutable.LinkedHashMap.from(right.map(entry => entry.name -> entry))
    val pairs       = mutable.ArrayBuffer.empty[(Option[Entry], Option[Entry])]
    val unmatched   = mutable.ArrayBuffer.empty[Entry]
    left.foreach { entry =>
      rightByName.remove(entry.name) match
        case Some(other) => pairs += Some(entry) -> Some(other)
        case None        => unmatched += entry
    }
    def folded(name: String) = name.toLowerCase(Locale.ROOT)
    val rightByFolded = rightByName.values.toVector.groupBy(entry => folded(entry.name))
    val leftByFolded  = unmatched.toVector.groupBy(entry => folded(entry.name))
    unmatched.foreach { entry =>
      val key = folded(entry.name)
      (rightByFolded.get(key), leftByFolded.get(key)) match
        case (Some(Vector(other)), Some(Vector(_))) =>
          rightByName.remove(other.name)
          pairs += Some(entry) -> Some(other)
        case _ => pairs += Some(entry) -> None
    }
    rightByName.values.foreach(entry => pairs += None -> Some(entry))
    pairs.toVector.sortWith { (a, b) =>
      val first  = a._1.orElse(a._2).get
      val second = b._1.orElse(b._2).get
      if first.isDirectory != second.isDirectory then first.isDirectory
      else EntrySorting.compareNames(first.name, second.name) < 0
    }

  /** Compares two dates in whole seconds within the tolerance: positive when `left` is later, `0`
    * when one is unknown.
    */
  def compareDates(left: Option[Instant], right: Option[Instant], toleranceSeconds: Long): Int =
    (left, right) match
      case (Some(a), Some(b)) =>
        val delta = a.getEpochSecond - b.getEpochSecond
        if math.abs(delta) <= math.max(0L, toleranceSeconds) then 0 else java.lang.Long.signum(delta)
      case _ => 0

  /** The status of a pair present on both sides. `sameContent` is asked only when the content
    * compare decides: same size, and either the same date or a date that does not count.
    */
  def judge(left: Entry, right: Entry, options: CompareOptions, sameContent: => Boolean): CompareStatus =
    if left.isDirectory != right.isDirectory then CompareStatus.Mismatch
    else if left.isDirectory then CompareStatus.Equal
    else
      val sameSize = left.size == right.size
      val dates    = if options.ignoreDate then 0 else compareDates(left.modified, right.modified, options.toleranceSeconds)
      if sameSize && options.byContent then
        if sameContent then CompareStatus.Equal
        else if dates > 0 then CompareStatus.LeftNewer
        else if dates < 0 then CompareStatus.RightNewer
        else CompareStatus.Different
      else if sameSize && dates == 0 then CompareStatus.Equal
      else if dates > 0 then CompareStatus.LeftNewer
      else if dates < 0 then CompareStatus.RightNewer
      else CompareStatus.Different

  /** What synchronizing does by default. Both ways, the newer side and the one-sided entries win;
    * a difference without a newer side waits for a decision. One way, the source side wins where it is
    * newer or alone; `mirror` makes the target an exact copy, so it also overwrites newer targets and
    * deletes what only the target has.
    */
  def defaultAction(status: CompareStatus, direction: SyncDirection, mirror: Boolean): SyncAction =
    import CompareStatus.*
    import SyncAction.*
    direction match
      case SyncDirection.Both =>
        status match
          case LeftOnly | LeftNewer   => CopyRight
          case RightOnly | RightNewer => CopyLeft
          case _                      => Skip
      case SyncDirection.LeftToRight =>
        status match
          case LeftOnly | LeftNewer                     => CopyRight
          case RightNewer | Different if mirror         => CopyRight
          case RightOnly if mirror                      => DeleteRight
          case _                                        => Skip
      case SyncDirection.RightToLeft =>
        status match
          case RightOnly | RightNewer                   => CopyLeft
          case LeftNewer | Different if mirror          => CopyLeft
          case LeftOnly if mirror                       => DeleteLeft
          case _                                        => Skip

  /** Names on one folder level that differ from the other side: alone there, newer there, or of
    * different size or kind (the quick compare of two panels, which marks them).
    */
  def differing(left: Seq[Entry], right: Seq[Entry], options: CompareOptions): (Set[String], Set[String]) =
    val leftNames  = Set.newBuilder[String]
    val rightNames = Set.newBuilder[String]
    pair(left, right).foreach {
      case (Some(l), None) => leftNames += l.name
      case (None, Some(r)) => rightNames += r.name
      case (Some(l), Some(r)) =>
        judge(l, r, options, sameContent = true) match
          case CompareStatus.LeftNewer  => leftNames += l.name
          case CompareStatus.RightNewer => rightNames += r.name
          case CompareStatus.Different | CompareStatus.Mismatch =>
            leftNames += l.name
            rightNames += r.name
          case _ => ()
      case (None, None) => ()
    }
    (leftNames.result(), rightNames.result())
