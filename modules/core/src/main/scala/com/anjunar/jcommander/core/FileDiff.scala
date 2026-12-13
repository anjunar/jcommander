package com.anjunar.jcommander.core

import com.anjunar.jcommander.domain.*
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.ReadOnlyProperty
import com.anjunar.scalaee.reflection.annotation.reflect

/** UI port of the side-by-side comparison of two text files. */
@reflect
trait FileDiffLauncher:
  def compare(left: Location, right: Location): Unit

@Singleton
class FileDiffCommands(launcher: FileDiffLauncher) extends CommandSet:
  override def applicable(id: String, workspace: Workspace): Option[ReadOnlyProperty[Boolean]] =
    Option.when(id == "file.compare")(Applicable.twoFiles(workspace))

  /** Compares two text files: the two marked in the active panel, or the file under the cursor with
    * the one under the cursor of the other panel. Is the cursor there on no file, the file of the
    * same name in the other panel's folder is taken.
    */
  @Command("file.compare")
  def compareFiles(selection: HasSelection, workspace: Workspace): Unit =
    val target = workspace.targetView.get
    FileDiffCommands.pick(
      selection.effective,
      target.flatMap(_.capability[HasSelection]).flatMap(_.cursor.get),
      target.flatMap(_.capability[ListsItems]).map(_.items).getOrElse(Nil)
    ) match
      case Some((left, right)) => launcher.compare(left, right)
      case None                => workspace.postNotice(Message.of("diff.choose"))

object FileDiffCommands:
  private def isFile(item: Item): Boolean = !item.isParentLink && !item.isDirectory

  /** The two files to compare, the active side first. */
  def pick(active: Seq[Item], otherCursor: Option[Item], otherItems: Seq[Item]): Option[(Location, Location)] =
    active.filter(isFile) match
      case Seq(first, second) => Some(first.location -> second.location)
      case Seq(only) =>
        otherCursor.filter(isFile)
          .orElse(otherItems.find(item => isFile(item) && item.name.equalsIgnoreCase(only.name)))
          .filterNot(_.location == only.location)
          .map(other => only.location -> other.location)
      case _ => None
