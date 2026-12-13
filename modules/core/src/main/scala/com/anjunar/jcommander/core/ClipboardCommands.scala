package com.anjunar.jcommander.core

import com.anjunar.jcommander.domain.{Message, OperationRequest}
import com.anjunar.jcommander.spi.{ClipboardFiles, FileClipboard, Interaction}
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.ReadOnlyProperty

@Singleton
class ClipboardCommands(clipboard: FileClipboard, operations: OperationService, interaction: Interaction) extends CommandSet:
  override def applicable(id: String, workspace: Workspace): Option[ReadOnlyProperty[Boolean]] =
    Option.when(id == "clipboard.copy" || id == "clipboard.cut")(Applicable.entries(workspace))

  @Command("clipboard.copy")
  def copy(selection: HasSelection): Unit = write(selection, move = false)

  @Command("clipboard.cut")
  def cut(selection: HasSelection): Unit = write(selection, move = true)

  @Command("clipboard.paste")
  def paste(target: TransferTarget): Unit =
    clipboard.read().foreach { files =>
      operations.submit(OperationRequest.Transfer(files.locations, target.targetLocation, files.move))
    }

  private def write(selection: HasSelection, move: Boolean): Unit =
    val locations = selection.effective.iterator.filterNot(_.isParentLink).map(_.location).toVector
    if locations.nonEmpty && !clipboard.write(ClipboardFiles(locations, move)) then
      interaction.showError(Message.of("dialog.error.title"), Message.of("clipboard.unavailable"))
