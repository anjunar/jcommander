package com.anjunar.jcommander.core

import java.nio.ByteBuffer
import scala.util.Using

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.ReadChannel
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.reflection.annotation.reflect

/** Where a running comparison is: folders compared so far and the one it lists now. */
final case class CompareProgress(folders: Long, current: VfsPath)

/** Compares two folder trees over the virtual file system ("Verzeichnisse vergleichen"): local,
  * inside archives and on servers alike.
  */
@reflect
trait DirectoryComparer:
  /** The rows of both trees in walking order; `progress` hears about each folder, on the calling
    * thread.
    */
  def compare(left: Location, right: Location, options: CompareOptions)(progress: CompareProgress => Unit)(using
      Cancel
  ): Vector[CompareRow]

@ApplicationScoped
class DefaultDirectoryComparer(vfs: Vfs, mounts: MountManager) extends DirectoryComparer:

  override def compare(left: Location, right: Location, options: CompareOptions)(progress: CompareProgress => Unit)(using
      cancel: Cancel
  ): Vector[CompareRow] =
    val rows    = Vector.newBuilder[CompareRow]
    var folders = 0L

    // Per level: the files and one-sided entries first, then the folders both sides have.
    def walk(leftPath: VfsPath, rightPath: VfsPath): Unit =
      cancel.check()
      folders += 1
      progress(CompareProgress(folders, leftPath))
      val pairs = DirectoryComparison.pair(vfs.listAll(Compare.at(left, leftPath)), vfs.listAll(Compare.at(right, rightPath)))
      val deeper = Vector.newBuilder[(VfsPath, VfsPath)]
      pairs.foreach {
        case (Some(l), Some(r)) if l.isDirectory && r.isDirectory && options.recursive =>
          deeper += (leftPath / l.name) -> (rightPath / r.name)
        case (Some(l), Some(r)) =>
          val (lp, rp) = (leftPath / l.name, rightPath / r.name)
          val status = DirectoryComparison.judge(l, r, options, sameBytes(Compare.at(left, lp), Compare.at(right, rp)))
          rows += CompareRow(lp, rp, Some(l), Some(r), status)
        case (Some(l), None) =>
          rows += CompareRow(leftPath / l.name, rightPath / l.name, Some(l), None, CompareStatus.LeftOnly)
        case (None, Some(r)) =>
          rows += CompareRow(leftPath / r.name, rightPath / r.name, None, Some(r), CompareStatus.RightOnly)
        case (None, None) => ()
      }
      deeper.result().foreach(walk)

    walk(VfsPath.Root, VfsPath.Root)
    rows.result()

  /** Whether two files hold the same bytes, read side by side in blocks. */
  private def sameBytes(a: Location, b: Location)(using cancel: Cancel): Boolean =
    mounts.withSession(a.root) { first =>
      mounts.withSession(b.root) { second =>
        Using.resources(first.read(a.path), second.read(b.path)) { (one, other) =>
          val x = ByteBuffer.allocate(Compare.BlockSize)
          val y = ByteBuffer.allocate(Compare.BlockSize)
          var same = true
          var done = false
          while same && !done do
            cancel.check()
            val n = Compare.fill(one, x)
            val m = Compare.fill(other, y)
            if n != m then same = false
            else if n == 0 then done = true
            else
              x.flip()
              y.flip()
              same = x == y
              x.clear()
              y.clear()
          same
        }
      }
    }

object Compare:
  final val BlockSize = 64 * 1024

  def at(root: Location, path: VfsPath): Location = path.segments.foldLeft(root)(_ / _)

  /** Reads until `buffer` is full or the channel ends; the number of bytes read. */
  private[core] def fill(channel: ReadChannel, buffer: ByteBuffer)(using Cancel): Int =
    var total = 0
    var eof   = false
    while !eof && buffer.hasRemaining do
      val n = channel.read(buffer)
      if n < 0 then eof = true else total += n
    total

/** UI port of the compare-and-synchronize dialog; the UI renders it, [[DirectoryComparer]] compares. */
@reflect
trait CompareDialog:
  def open(left: Location, right: Location): Unit

/** Comparing the folders of the two panels: marking the differences, or comparing whole trees and
  * synchronizing them.
  */
@Singleton
class CompareCommands(dialog: CompareDialog) extends CommandSet:

  /** The folders of the active and the target panel in the order of the panels in the window. */
  @Command("compare.sync")
  def synchronize(active: HasLocation, @target other: HasLocation, workspace: Workspace): Unit =
    val (left, right) = ordered(workspace, active.location.get, other.location.get)
    if Seq(left, right).exists(_.root.isInstanceOf[RootRef.Virtual]) then workspace.postNotice(Message.of("compare.virtual"))
    else dialog.open(left, right)

  /** Marks what differs between the two lists: entries alone on their side, newer there, or of a
    * different size or kind.
    */
  @Command("compare.mark")
  def markDifferences(
      active: ListsItems,
      marks: Markable,
      @target other: ListsItems,
      @target otherMarks: Markable,
      workspace: Workspace
  ): Unit =
    def entries(list: ListsItems) = list.items.filterNot(_.isParentLink)
    val mine   = entries(active)
    val theirs = entries(other)
    val (here, there) = DirectoryComparison.differing(mine.map(_.entry), theirs.map(_.entry), CompareOptions(recursive = false))
    marks.clearMarks()
    otherMarks.clearMarks()
    val count = marks.markWhere(item => here.contains(item.name)) + otherMarks.markWhere(item => there.contains(item.name))
    workspace.postNotice(if count == 0 then Message.of("compare.same") else Message.of("compare.marked", "count" -> count))

  private def ordered(workspace: Workspace, active: Location, other: Location): (Location, Location) =
    val panels = workspace.panels.asSeq
    val first  = workspace.activePanel.get.map(panel => panels.indexWhere(_ eq panel)).getOrElse(0)
    val second = workspace.targetPanel.get.map(panel => panels.indexWhere(_ eq panel)).getOrElse(first + 1)
    if first <= second then (active, other) else (other, active)
