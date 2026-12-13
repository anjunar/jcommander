package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.javafx.fx.ownFx
import java.util.UUID
import scala.annotation.tailrec

import javafx.css.PseudoClass
import javafx.scene.Node
import javafx.scene.control.{TableRow, TextInputControl}
import javafx.scene.input.{DragEvent, TransferMode}
import javafx.scene.input.TransferMode.{COPY, MOVE}

import com.anjunar.jcommander.core.{CommandRegistry, PanelHandle, TransferInput}
import com.anjunar.jcommander.domain.{EntryKind, Location}
import com.anjunar.jcommander.presentation.{FileListModel, FileRow}
import com.anjunar.scalaee.ui.javafx.control.data.TableView
import com.anjunar.scalaee.ui.javafx.dsl.DragAndDrop.{dragSource, dropTarget}
import com.anjunar.scalaee.ui.javafx.dsl.EventDsl.on
import com.anjunar.scalaee.ui.javafx.dsl.PseudoClassDsl.pseudoClass

private[ui] object FileListDragAndDrop:
  private val origin = UUID.randomUUID().toString
  private lazy val format = FxFilePayload.format("application/x-jcommander-file-drag")
  private val dropTargetStyle = "file-drop-target"

  /** What a drag currently points at: a folder row, or the listed folder itself (the whole table). */
  private enum DropSpot:
    case Nowhere
    case Table
    case Row(row: TableRow[FileRow])

  def install(model: FileListModel, panel: PanelHandle, commands: CommandRegistry)(using table: TableView[FileRow]): Unit =
    var highlighted: DropSpot = DropSpot.Nowhere

    def mark(spot: DropSpot, on: Boolean): Unit = spot match
      case DropSpot.Nowhere  => ()
      case DropSpot.Table    => pseudoClass(dropTargetStyle, on)
      case DropSpot.Row(row) => row.pseudoClassStateChanged(PseudoClass.getPseudoClass(dropTargetStyle), on)

    def highlight(target: DropSpot): Unit =
      if target != highlighted then
        mark(highlighted, false)
        mark(target, true)
        highlighted = target

    def folderAt(row: TableRow[FileRow]): Option[Location] =
      Option(row.getItem).filter(entry => entry.isParentLink || entry.item.entry.kind == EntryKind.Directory)
        .map(_.item.location)

    def allowed(event: DragEvent): Seq[TransferMode] =
      if !event.getDragboard.hasFiles || model.renameLocation.get.isDefined then Seq.empty
      else if event.getGestureSource != null && origin == event.getDragboard.getContent(format) then Seq(COPY, MOVE)
      else Seq(COPY)

    dragSource(COPY, MOVE) { event =>
      val picked = event.getPickResult.getIntersectedNode
      pickedRow(picked).flatMap { row =>
        Option(row.getItem).filterNot(_.isParentLink).flatMap { entry =>
          val selection = if entry.marked then model.marked.snapshot else Vector(entry.item)
          FxFilePayload.content(selection.map(_.location)).map { payload =>
            payload.put(format, origin)
            payload
          }
        }
      }
    }

    dropTarget { event =>
      val modes = allowed(event)
      if event.getEventType == DragEvent.DRAG_OVER && modes.nonEmpty then
        val folderRow = pickedRow(event.getPickResult.getIntersectedNode).filter(row => folderAt(row).isDefined)
        highlight(folderRow.fold(DropSpot.Table)(DropSpot.Row(_)))
      else highlight(DropSpot.Nowhere)
      modes
    } { event =>
      val destination = pickedRow(event.getPickResult.getIntersectedNode).flatMap(folderAt).getOrElse(model.targetLocation)
      val sources = FxFilePayload.locations(event.getDragboard).distinct
      val valid = sources.nonEmpty && sources.forall { source =>
        !source.isRoot && source != destination && !source.parent.contains(destination) &&
          (source.root != destination.root || !destination.path.startsWith(source.path))
      }
      if valid then
        panel.activate()
        val command = if event.getTransferMode == MOVE then "file.move" else "file.copy"
        commands.executeTransfer(command, TransferInput(sources, destination, promptForDestination = false))
      else false
    }

    on(DragEvent.DRAG_EXITED)(_ => highlight(DropSpot.Nowhere))
    on(DragEvent.DRAG_DONE)(_ => highlight(DropSpot.Nowhere))
    // Rows are recycled cells: on disposal only they still need their marker removed.
    table.ownFx(() => if highlighted.isInstanceOf[DropSpot.Row] then highlight(DropSpot.Nowhere))

  @tailrec
  private def pickedRow(node: Node | Null): Option[TableRow[FileRow]] = node match
    case null | _: TextInputControl => None
    case row: TableRow[?] if row.getItem.isInstanceOf[FileRow] => Some(row.asInstanceOf[TableRow[FileRow]])
    case node => pickedRow(node.getParent)
