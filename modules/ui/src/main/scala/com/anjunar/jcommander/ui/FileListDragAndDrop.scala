package com.anjunar.jcommander.ui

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
import com.anjunar.scala.jfx.control.data.TableView
import com.anjunar.scala.jfx.core.dsl.DragAndDrop.{dragSource, dropTarget}
import com.anjunar.scala.jfx.core.dsl.EventDsl.on

private[ui] object FileListDragAndDrop:
  private val origin = UUID.randomUUID().toString
  private lazy val format = FxFilePayload.format("application/x-jcommander-file-drag")
  private val dropTargetStyle = PseudoClass.getPseudoClass("file-drop-target")

  def install(model: FileListModel, panel: PanelHandle, commands: CommandRegistry)(using table: TableView[FileRow]): Unit =
    val node = table.node
    var highlighted: Option[Node] = None

    def highlight(target: Option[Node]): Unit =
      if target != highlighted then
        highlighted.foreach(_.pseudoClassStateChanged(dropTargetStyle, false))
        target.foreach(_.pseudoClassStateChanged(dropTargetStyle, true))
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
        highlight(folderRow.orElse(Some(node)))
      else highlight(None)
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

    on(DragEvent.DRAG_EXITED)(_ => highlight(None))
    on(DragEvent.DRAG_DONE)(_ => highlight(None))
    table.addSubscription(() => highlight(None))

  @tailrec
  private def pickedRow(node: Node | Null): Option[TableRow[FileRow]] = node match
    case null | _: TextInputControl => None
    case row: TableRow[?] if row.getItem.isInstanceOf[FileRow] => Some(row.asInstanceOf[TableRow[FileRow]])
    case node => pickedRow(node.getParent)
