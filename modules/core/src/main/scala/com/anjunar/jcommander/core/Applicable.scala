package com.anjunar.jcommander.core

import com.anjunar.jcommander.domain.*
import com.anjunar.scalaee.property.{ReadOnlyProperty, Tracking, computed}

/** What a command needs of the moment to be offered (§8.1): menus, the function key bar, context menus and the command
  * palette show a command disabled, or leave it out, while it has nothing to work on. A key still runs it, so that the
  * command can say why it does nothing.
  */
object Applicable:

  /** Something to act on: the marked entries, or the one under the cursor; `..` is none. */
  def entries(workspace: Workspace): ReadOnlyProperty[Boolean] = computed { chosen(workspace).nonEmpty }

  /** A file among the marked entries, or a file under the cursor. */
  def files(workspace: Workspace): ReadOnlyProperty[Boolean] = computed { chosen(workspace).exists(!_.isDirectory) }

  /** An entry under the cursor, `..` included. */
  def anythingAtCursor(workspace: Workspace): ReadOnlyProperty[Boolean] = atCursor(workspace)(_ => true)

  /** An entry under the cursor other than `..`. */
  def entryAtCursor(workspace: Workspace): ReadOnlyProperty[Boolean] = atCursor(workspace)(!_.isParentLink)

  def fileAtCursor(workspace: Workspace): ReadOnlyProperty[Boolean] = atCursor(workspace)(item => !item.isDirectory)

  def folderAtCursor(workspace: Workspace): ReadOnlyProperty[Boolean] =
    atCursor(workspace)(item => item.isDirectory && !item.isParentLink)

  /** A folder above the one shown. */
  def parentFolder(workspace: Workspace): ReadOnlyProperty[Boolean] = computed { location(workspace).exists(_.parent.isDefined) }

  /** The folder shown is not the root of its drive, archive or server. */
  def belowRoot(workspace: Workspace): ReadOnlyProperty[Boolean] = computed { location(workspace).exists(at => at != at.rootLocation) }

  def back(workspace: Workspace): ReadOnlyProperty[Boolean]    = computed { history(workspace).exists(_.canGoBack()) }
  def forward(workspace: Workspace): ReadOnlyProperty[Boolean] = computed { history(workspace).exists(_.canGoForward()) }

  /** The active panel has more than one tab. */
  def severalTabs(workspace: Workspace): ReadOnlyProperty[Boolean] = computed { workspace.activePanel().exists(_.tabs().size > 1) }

  /** The window keeps a panel when the active one closes. */
  def severalPanels(workspace: Workspace): ReadOnlyProperty[Boolean] = computed { workspace.panels().size > 1 }

  /** The folder shown is one of this computer. */
  def localFolder(workspace: Workspace, vfs: Vfs): ReadOnlyProperty[Boolean] =
    computed { location(workspace).exists(at => vfs.localPath(at).isDefined) }

  /** Two files to compare: two marked, or one here and one under the cursor of the other panel or of the same name
    * there (as `file.compare` picks them).
    */
  def twoFiles(workspace: Workspace): ReadOnlyProperty[Boolean] = computed {
    val other = workspace.targetView()
    val otherCursor = other.flatMap(_.capability[HasSelection]).flatMap(_.cursor())
    selection(workspace).exists { here =>
      val _ = here.marked()
      val _ = here.cursor()
      FileDiffCommands.pick(here.effective, otherCursor, other.flatMap(_.capability[ListsItems]).map(_.items).getOrElse(Nil)).isDefined
    }
  }

  private def atCursor(workspace: Workspace)(accept: Item => Boolean): ReadOnlyProperty[Boolean] =
    computed { selection(workspace).flatMap(_.cursor()).exists(accept) }

  private def selection(workspace: Workspace)(using Tracking): Option[HasSelection] =
    workspace.activeView().flatMap(_.capability[HasSelection])

  /** What the selection's commands work on. The view decides that (`effective`); reading marks and cursor makes the
    * answer follow them.
    */
  private def chosen(workspace: Workspace)(using Tracking): Seq[Item] =
    selection(workspace).toSeq.flatMap { here =>
      val _ = here.marked()
      val _ = here.cursor()
      here.effective.filterNot(_.isParentLink)
    }

  private def location(workspace: Workspace)(using Tracking): Option[Location] =
    workspace.activeView().flatMap(_.capability[HasLocation]).map(_.location())

  private def history(workspace: Workspace)(using Tracking): Option[HasHistory] =
    workspace.activeView().flatMap(_.capability[HasHistory])
