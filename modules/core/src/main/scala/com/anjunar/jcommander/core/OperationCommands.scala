package com.anjunar.jcommander.core

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.Interaction
import com.anjunar.jcommander.state.StateStore
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.ReadOnlyProperty

@Singleton
class OperationCommands(operations: OperationService, interaction: Interaction, store: StateStore) extends CommandSet:
  override def applicable(id: String, workspace: Workspace): Option[ReadOnlyProperty[Boolean]] = id match
    case "file.copy" | "file.move" | "file.trash" | "file.delete" => Some(Applicable.entries(workspace))
    case "file.copyAs" | "file.rename"                            => Some(Applicable.entryAtCursor(workspace))
    case _                                                        => None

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
      val view = workspace.activeView.get
      def commit(name: String): Unit =
        if name != item.name && validName(name) then
          operations.submitThen(OperationRequest.Rename(item.location, name)) { () =>
            focusAfter(view, item.location.parent, name)
          }
      view.flatMap(_.capability[InlineRename]) match
        case Some(editor) => editor.beginRename(item, commit)
        case None         => interaction.askText(title("file.rename"), Message.of("operation.name"), item.name).foreach(commit)
    }

  @Command("file.makeDirectory")
  def makeDirectory(current: HasLocation, workspace: Workspace): Unit =
    create("file.makeDirectory", current, workspace, folder = true)

  @Command("file.newFile")
  def newFile(current: HasLocation, workspace: Workspace): Unit =
    create("file.newFile", current, workspace, folder = false)

  /** Creates the entry and puts the cursor on it, as long as the view still shows that folder. */
  private def create(id: String, current: HasLocation, workspace: Workspace, folder: Boolean): Unit =
    askName(id, "").foreach { name =>
      val directory = current.location.get
      val view = workspace.activeView.get
      operations.submitThen(OperationRequest.Create(directory, name, folder)) { () =>
        focusAfter(view, Some(directory), name)
      }
    }

  /** Puts the cursor of `view` on `name`, as long as the view still shows `directory`. */
  private def focusAfter(view: Option[View], directory: Option[Location], name: String): Unit =
    for
      shown <- view
      dir <- directory
      location <- shown.capability[HasLocation]
      if location.location.get == dir
      nav <- shown.capability[Navigable]
    do nav.navigate(dir, Some(name))

  @Command("file.trash")
  def trash(selection: HasSelection): Unit =
    remove(selection, store.state.settings.get.operations.get.useTrash.get)

  @Command("file.delete")
  def delete(selection: HasSelection): Unit =
    remove(selection, useTrash = false)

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

  private def remove(selection: HasSelection, useTrash: Boolean): Unit =
    val sources = selection.effective.iterator.filterNot(_.isParentLink).map(_.location).toVector
    // Only local files have a trash; on a server or inside an archive deleting is final.
    val trash = useTrash && sources.forall(_.root == RootRef.Local)
    if sources.nonEmpty then
      val request = OperationRequest.Remove(sources, trash)
      val confirm = store.state.settings.get.operations.get.confirmDelete.get
      val key = if trash then "operation.confirmTrash" else "operation.confirmDelete"
      val prompt = sources match
        case Vector(single) => Message.of(s"${key}One", "name" -> single.name)
        case _              => Message.of(key, "count" -> sources.size)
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
