package com.anjunar.jcommander.core

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.Interaction
import com.anjunar.jcommander.state.StateStore
import com.anjunar.scalaee.cdi.inject.Singleton

@Singleton
class OperationCommands(operations: OperationService, interaction: Interaction, store: StateStore) extends CommandSet:
  @Command("file.copy")
  def copy(input: TransferInput): Unit =
    transfer("file.copy", input, move = false)

  @Command("file.copyAs")
  def copyAs(selection: HasSelection, @target target: TransferTarget): Unit =
    selection.cursor.get.filterNot(_.isParentLink).foreach { item =>
      askName("file.copyAs", item.name).foreach { name =>
        val input = TransferInput(Vector(item.location), target.targetLocation, promptForDestination = true)
        transfer("file.copyAs", input, move = false, Some(name))
      }
    }

  @Command("file.move")
  def move(input: TransferInput): Unit =
    transfer("file.move", input, move = true)

  @Command("file.rename")
  def rename(selection: HasSelection, workspace: Workspace): Unit =
    selection.cursor.get.filterNot(_.isParentLink).foreach { item =>
      def commit(name: String): Unit =
        if name != item.name && validName(name) then operations.submit(OperationRequest.Rename(item.location, name))
      workspace.activeView.get.flatMap(_.capability[InlineRename]) match
        case Some(editor) => editor.beginRename(item, commit)
        case None         => interaction.askText(title("file.rename"), Message.of("operation.name"), item.name).foreach(commit)
    }

  @Command("file.makeDirectory")
  def makeDirectory(current: HasLocation): Unit =
    askName("file.makeDirectory", "").foreach(name => operations.submit(OperationRequest.Create(current.location.get, name, true)))

  @Command("file.newFile")
  def newFile(current: HasLocation): Unit =
    askName("file.newFile", "").foreach(name => operations.submit(OperationRequest.Create(current.location.get, name, false)))

  @Command("file.trash")
  def trash(selection: HasSelection): Unit =
    remove(selection, store.state.settings.get.operations.get.useTrash.get)

  @Command("file.delete")
  def delete(selection: HasSelection): Unit =
    remove(selection, trash = false)

  private def transfer(
      id: String,
      input: TransferInput,
      move: Boolean,
      asName: Option[String] = None
  ): Unit =
    if input.sources.nonEmpty then
      def submit(directory: Location): Unit =
        operations.submit(OperationRequest.Transfer(input.sources, directory, move, asName))
      if input.promptForDestination then
        interaction.chooseDestination(title(id), input.sources, input.destination).foreach { raw =>
          Location.resolveUserInput(raw, Some(input.destination)) match
            case Right(directory) => submit(directory)
            case Left(_) => report(VfsError.InvalidName(raw))
        }
      else submit(input.destination)

  private def remove(selection: HasSelection, trash: Boolean): Unit =
    val sources = selection.effective.iterator.filterNot(_.isParentLink).map(_.location).toVector
    if sources.nonEmpty then
      val request = OperationRequest.Remove(sources, trash)
      val confirm = store.state.settings.get.operations.get.confirmDelete.get
      val prompt = Message.of(if trash then "operation.confirmTrash" else "operation.confirmDelete", "count" -> sources.size)
      if !confirm || interaction.confirm(title(request.commandId), prompt) then operations.submit(request)

  private def askName(id: String, initial: String): Option[String] =
    interaction.askText(title(id), Message.of("operation.name"), initial).filter(validName)

  private def validName(name: String): Boolean =
    try
      OperationRequest.child(Location.home, name)
      true
    catch
      case error: VfsException =>
        report(error.error)
        false

  private def title(id: String): Message = Message.of(s"command.$id")

  private def report(error: VfsError): Unit =
    interaction.showError(Message.of("dialog.error.title"), error.toMessage)
