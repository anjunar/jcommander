package com.anjunar.jcommander.core

import com.anjunar.jcommander.domain.*
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.ReadOnlyProperty
import com.anjunar.scalaee.reflection.annotation.reflect

/** UI port of the multi-rename dialog ("Mehrfach-Umbenennen"). `renamed` gets the new name of the
  * first renamed entry once the job is done, to put the cursor on it.
  */
@reflect
trait MultiRenameDialog:
  def open(folder: Location, items: Vector[Item], renamed: String => Unit): Unit

@Singleton
class MultiRenameCommands(dialog: MultiRenameDialog) extends CommandSet:
  override def applicable(id: String, workspace: Workspace): Option[ReadOnlyProperty[Boolean]] =
    Option.when(id == "file.multiRename")(Applicable.entries(workspace))

  /** Renames the marked entries (or the one under the cursor) with a pattern. They have to share
    * their folder: the names they may not take are those of that folder.
    */
  @Command("file.multiRename")
  def multiRename(selection: HasSelection, workspace: Workspace): Unit =
    val items   = selection.effective.filterNot(_.isParentLink).toVector
    val parents = items.map(_.location.parent)
    parents.distinct match
      case Vector(Some(folder)) if !folder.root.isInstanceOf[RootRef.Virtual] =>
        val view = workspace.activeView.get
        dialog.open(folder, items, name => focus(view, folder, name))
      case Vector() => ()
      case _        => workspace.postNotice(Message.of("rename.oneFolder"))

  private def focus(view: Option[View], folder: Location, name: String): Unit =
    for
      shown    <- view
      location <- shown.capability[HasLocation]
      if location.location.get == folder
      nav <- shown.capability[Navigable]
    do nav.navigate(folder, Some(name))
