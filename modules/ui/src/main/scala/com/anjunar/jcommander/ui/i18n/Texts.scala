package com.anjunar.jcommander.ui.i18n

import com.anjunar.scalaee.ui.i18n.{I18n, I18nRuntime, RuntimeMessage, i18n, i18nc}
import com.anjunar.jcommander.core.JobState
import com.anjunar.jcommander.domain.{
  CaseChange,
  CompareStatus,
  DecisionScope,
  Message,
  OperationAction,
  PlatformMode,
  RenameProblem,
  SyncAction,
  SyncDirection,
  VolumeKind
}
import com.anjunar.jcommander.presentation.{ChecksumState, FileRow, ModifiedRange}
import com.anjunar.scalaee.ui.i18n.I18n.named
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.resolveNow

/** UI texts that the UI does not write itself: messages from the domain and core modules (which know no
  * JavaFX and send a key with arguments), command titles by command ID and the names of enum values.
  * Everything else is written as `i18n"..."` where it is shown.
  */
object Texts:

  /** A message of the domain or core modules. An unknown key is shown as it is. */
  def of(message: Message): RuntimeMessage =
    val args = message.args.toMap
    def arg(name: String): Any = args.getOrElse(name, "")
    message.key match
      case "error.notFound"      => i18n"Path not found: ${named("path", arg("path"))}"
      case "error.accessDenied"  => i18n"Access denied: ${named("path", arg("path"))}"
      case "error.alreadyExists" => i18n"Already exists: ${named("path", arg("path"))}"
      case "error.notDirectory"  => i18n"Not a folder: ${named("path", arg("path"))}"
      case "error.notEmpty"      => i18n"Directory is not empty: ${named("path", arg("path"))}"
      case "error.noSpace"       => i18n"Insufficient disk space: ${named("path", arg("path"))}"
      case "error.inUse"         => i18n"File is in use: ${named("path", arg("path"))}"
      case "error.invalidName"   => i18n"Invalid name or path: ${named("name", arg("name"))}"
      case "error.sameFile"      => i18n"Source and target are identical: ${named("path", arg("path"))}"
      case "error.withinSource"  => i18n"Cannot place a folder inside itself: ${named("path", arg("path"))}"
      case "error.connectionLost" => i18n"Connection lost: ${named("detail", arg("detail"))}"
      case "error.authFailed"    => i18n"Authentication failed: ${named("detail", arg("detail"))}"
      case "error.unsupported"   => unsupported(arg("operation").toString)
      case "error.openFailed"    => i18n"Could not open: ${named("path", arg("path"))}"
      case "error.cancelled"     => i18n"Operation cancelled"
      case "error.io"            => i18n"I/O error: ${named("detail", arg("detail"))}"

      case "panel.entryCount" =>
        i18n"Entries: ${named("count", arg("count"))} · marked: ${named("marked", arg("marked"))}"
      case "panel.entryCountSize" =>
        i18n"Entries: ${named("count", arg("count"))} · marked: ${named("marked", arg("marked"))} · ${named("size", arg("size"))}"

      case "search.hits"           => i18n"${named("count", arg("count"))} hits"
      case "search.ready"          => i18n"Ready"
      case "search.invalid"        => i18n"Cannot search"
      case "search.hint"           => i18n"Enter starts the search"
      case "search.searching"      => i18n"still searching in ${named("folder", arg("folder"))} …"
      case "search.done"           => i18n"finished"
      case "search.stopped"        => i18n"stopped"
      case "search.failed"         => i18n"failed"
      case "search.invalidFolder"  => i18n"This is not a folder that can be searched"
      case "search.invalidPattern" => i18n"Invalid pattern: ${named("reason", arg("reason"))}"
      case "search.invalidSize"    => i18n"Sizes are numbers, the lower one first"

      case "compare.hint"          => i18n"Enter compares the two folders"
      case "compare.running" =>
        i18n"Comparing … ${named("folders", arg("folders"))} folders so far, now ${named("folder", arg("folder"))}"
      case "compare.done" =>
        i18n"${named("count", arg("count"))} entries compared, ${named("differences", arg("differences"))} differ"
      case "compare.identical"     => i18n"Both folders are equal (${named("count", arg("count"))} entries)"
      case "compare.stopped"       => i18n"Comparison stopped"
      case "compare.syncing"       => i18n"Synchronizing – the job list shows the progress"
      case "compare.invalidFolder" => i18n"Both sides need a valid folder"
      case "compare.sameFolder"    => i18n"Left and right are the same folder"
      case "compare.summary" =>
        i18n"${named("right", arg("right"))} to the right (${named("rightBytes", arg("rightBytes"))}) · ${named("left", arg("left"))} to the left (${named("leftBytes", arg("leftBytes"))}) · ${named("delete", arg("delete"))} to delete"
      case "compare.confirmTrash" =>
        i18n"Synchronizing moves ${named("count", arg("count"))} entries to the trash. Continue?"
      case "compare.confirmDelete" =>
        i18n"Synchronizing permanently deletes ${named("count", arg("count"))} entries. Continue?"
      case "compare.virtual" => i18n"Search results cannot be compared; open a folder in both panels"
      case "compare.same"    => i18n"No differences"
      case "compare.marked"  => i18n"${named("count", arg("count"))} differing entries marked"

      case "rename.oneFolder"      => i18n"The entries to rename have to be in one folder"
      case "rename.unclosed"       => i18n"A “[” is not closed; “[[” writes a bracket"
      case "rename.unknownPlaceholder" =>
        i18n"Unknown placeholder ${named("placeholder", arg("placeholder"))}"
      case "rename.invalidRegex"   => i18n"Invalid regular expression: ${named("reason", arg("reason"))}"
      case "rename.invalidCounter" => i18n"The counter needs whole numbers and 1 to 18 digits"
      case "rename.loading"        => i18n"Reading the folder …"
      case "rename.problems"       => i18n"${named("count", arg("count"))} new names cannot be used"
      case "rename.summary" =>
        i18n"${named("count", arg("count"))} of ${named("total", arg("total"))} names change"

      case "mark.byPatternTitle"        => i18n"Mark by pattern"
      case "mark.unmarkByPatternTitle"  => i18n"Unmark by pattern"
      case "mark.patternPrompt"         => i18n"Names such as *.jpg;*.png – folders end in /, after | what to leave out"
      case "mark.emptyPattern"          => i18n"The pattern is empty"
      case "mark.invalidPattern"        => i18n"Invalid pattern: ${named("reason", arg("reason"))}"
      case "mark.noMatch"               => i18n"No entry matches ${named("pattern", arg("pattern"))}"

      case "diff.loading"   => i18n"Reading the files …"
      case "diff.identical" => i18n"No differences"
      case "diff.summary" =>
        i18n"${named("blocks", arg("blocks"))} differences: ${named("changed", arg("changed"))} changed, ${named("deleted", arg("deleted"))} removed, ${named("inserted", arg("inserted"))} added lines"
      case "diff.tooLarge" =>
        i18n"${named("name", arg("name"))} is larger than ${named("limit", arg("limit"))} MB and is not compared"
      case "diff.binary" => i18n"${named("name", arg("name"))} is not a text file"
      case "diff.choose" => i18n"Mark two files, or put the cursor on a file in both panels"

      case "checksum.nothing"          => i18n"Choose the files to hash"
      case "checksum.chooseList"       => i18n"Put the cursor on a checksum file such as .sha256 or .md5"
      case "checksum.running" =>
        i18n"Hashing ${named("done", arg("done"))} of ${named("total", arg("total"))} files …"
      case "checksum.stopped"          => i18n"Stopped"
      case "checksum.saved"            => i18n"Saved as ${named("name", arg("name"))}"
      case "checksum.emptyList"        => i18n"The file lists no checksums"
      case "checksum.allGood"          => i18n"All ${named("count", arg("count"))} files are intact"
      case "checksum.verified" =>
        i18n"${named("good", arg("good"))} intact, ${named("bad", arg("bad"))} damaged, ${named("missing", arg("missing"))} missing"
      case "checksum.invalidHash"      => i18n"Not a hash: MD5, SHA-1, SHA-256 or SHA-512 in hex digits"
      case "checksum.match"            => i18n"Matches ${named("name", arg("name"))}"
      case "checksum.noMatch"          => i18n"Matches no file"
      case "checksum.someFailed" =>
        i18n"${named("count", arg("count"))} files hashed, ${named("failed", arg("failed"))} could not be read"
      case "checksum.done" =>
        i18n"${named("count", arg("count"))} files hashed with ${named("algorithm", arg("algorithm"))}"
      case "checksum.unknownAlgorithm" => i18n"Unknown kind of hash"
      case "checksum.saveTitle"        => i18n"Save checksum file"
      case "checksum.saveName"         => i18n"File name"
      case "checksum.replace"          => i18n"${named("name", arg("name"))} exists already. Replace it?"

      case "tool.noProgram"    => i18n"The tool names no program"
      case "tool.unclosedQuote" => i18n"A quotation mark in the arguments is not closed"
      case "tool.notLocal"     => i18n"${named("placeholder", arg("placeholder"))} needs a local folder"
      case "tool.notLocalFile" => i18n"${named("name", arg("name"))} is not a local file"
      case "tool.noFile"       => i18n"Put the cursor on a file"
      case "tool.started"      => i18n"Started ${named("name", arg("name"))}"
      case "tool.failed"       => i18n"${named("name", arg("name"))} could not start: ${named("detail", arg("detail"))}"
      case "tool.none"         => i18n"No tool chosen"
      case "tool.noName"       => i18n"Every tool needs a name"
      case "tool.noProgramFor" => i18n"${named("name", arg("name"))} needs a program"
      case "tool.sameKey"      => i18n"Two tools share the key ${named("key", arg("key"))}"

      case "undo.nothing"          => i18n"Nothing to undo"
      case "undo.trashUnsupported" => i18n"The trash of this system cannot give entries back"
      case "undo.started"          => i18n"Undo: ${named("count", arg("count"))} entries"

      case "operation.name"          => i18n"Name"
      case "operation.destination"   => i18n"Destination folder for ${named("count", arg("count"))} entries"
      case "operation.confirmTrash"  => i18n"Move ${named("count", arg("count"))} entries to the trash?"
      case "operation.confirmDelete" => i18n"Permanently delete ${named("count", arg("count"))} entries?"
      case "operation.confirmTrashOne"  => i18n"Move “${named("name", arg("name"))}” to the trash?"
      case "operation.confirmDeleteOne" => i18n"Permanently delete “${named("name", arg("name"))}”?"

      case "dialog.error.title" => i18n"Error"
      case "dialog.roots.title" => i18n"Choose a drive or root"
      case "dialog.properties.details" =>
        i18n"${named("path", arg("path"))}\n\nLast modified: ${named("date", arg("date"))}\nSize: ${named("size", arg("size"))}\nAttributes: ${named("flags", arg("flags"))}"
      case "clipboard.unavailable"        => i18n"Could not write these files to the system clipboard."
      case "notice.favoriteAdded"         => i18n"Favorite added"
      case "notice.favoriteRemoved"       => i18n"Favorite removed"
      case "notice.operationDone"         => i18n"Finished"
      case "notice.unsupportedRemoteOpen" =>
        i18n"${named("path", arg("path"))} is not a local file: F3 views it, F4 edits it, F5 copies it here."
      case "state.corruptConfig" =>
        i18n"Corrupt configuration moved aside to ${named("path", arg("path"))}; defaults loaded."
      case "state.secondInstance" =>
        i18n"JCommander is already running. This window does not save its session."
      case "jobs.quit" => i18n"Cancel active jobs and quit?"
      case "text.literal" => I18n.literal(arg("text").toString)
      case "caption.tree" => i18n"Tree · ${named("name", arg("name"))}"
      case "caption.quickView" =>
        if arg("name").toString.isEmpty then i18n"Quick view" else i18n"Quick view · ${named("name", arg("name"))}"
      case "caption.info" =>
        if arg("name").toString.isEmpty then i18n"Info" else i18n"Info · ${named("name", arg("name"))}"
      case "caption.jobs"     => i18n"Jobs"
      case "caption.terminal" => i18n"Terminal · ${named("name", arg("name"))}"
      case "info.type.folder" => i18n"Folder"
      case "info.type.file"   => i18n"File"
      case "info.type.link"   => i18n"Symbolic link"
      case "info.type.fileOf" => i18n"${named("extension", arg("extension"))} file"
      case "info.contents" =>
        i18n"${named("files", arg("files"))} files in ${named("folders", arg("folders"))} folders"
      case "info.counting" =>
        i18n"${named("files", arg("files"))} files in ${named("folders", arg("folders"))} folders so far …"
      case "info.free" =>
        i18n"${named("free", arg("free"))} free of ${named("total", arg("total"))} (${named("percent", arg("percent"))} %)"
      case "jobs.count"           => i18n"${named("count", arg("count"))} jobs"
      case "notice.detachLastTab" => i18n"The last tab of a panel stays in its window"
      case "archive.name"         => i18n"Name of the new archive (.zip, .7z, .rar, .tar, .tar.gz)"
      case "remote.title"         => i18n"Connect to a server"
      case "secret.password" =>
        i18n"Password for ${named("user", arg("user"))}@${named("host", arg("host"))}"
      case "secret.passphrase" => i18n"Passphrase of the key for ${named("host", arg("host"))}"
      case "secret.archive" => i18n"Password for the archive ${named("name", arg("name"))}"
      case "hostKey.unknown" =>
        i18n"The server ${named("host", arg("host"))} is not known yet. Its ${named("keyType", arg("type"))} key has this fingerprint:"
      case "hostKey.changed" =>
        i18n"The key of ${named("host", arg("host"))} has CHANGED. Someone may be intercepting the connection."
      case "secret.accessKey" =>
        i18n"Secret access key for ${named("user", arg("user"))}@${named("host", arg("host"))}"
      case "certificate.unknown" =>
        i18n"This system does not trust the certificate of ${named("host", arg("host"))} (self-signed or from an unknown authority). Trust it only if this is the fingerprint of the server:"
      case "certificate.changed" =>
        i18n"The certificate of ${named("host", arg("host"))} has CHANGED. Someone may be intercepting the connection."
      case "elevation.ask" => i18n"Access denied. Repeat the operation with administrator rights?"
      case "editor.discardTitle" => i18n"Unsaved changes"
      case "editor.discard"      => i18n"Discard the changes to ${named("name", arg("name"))}?"
      case "document.lossTitle"    => i18n"Not everything can be saved"
      case "document.loss"         => i18n"Saving ${named("name", arg("name"))} as a Word file would lose this:"
      case "document.loss.content"   => i18n"Content: ${named("what", arg("what"))}"
      case "document.loss.format"    => i18n"Formatting: ${named("what", arg("what"))}"
      case "document.loss.part"      => i18n"Part of the file: ${named("what", arg("what"))}"
      case "document.loss.reference" => i18n"Reference without a target: ${named("what", arg("what"))}"
      case "document.saveAnyway"   => i18n"Save anyway"
      case "document.saveCopy"     => i18n"Save as a copy"
      case "document.copyName"     => i18n"File name of the copy"
      case "document.replaceTitle" => i18n"Replace file"
      case "document.replace"      => i18n"${named("name", arg("name"))} already exists. Replace it?"

      case key if key.startsWith("command.") => command(key.stripPrefix("command."))
      case key                               => I18n.literal(key)

  /** Why an operation is not possible (`VfsError.Unsupported`): the operations the adapters name, in words of the
    * language; any other stays as the adapter wrote it.
    */
  def unsupported(operation: String): RuntimeMessage =
    val SizeLimit     = """files above (\d+) (MiB|bytes)""".r
    val Scheme        = "scheme '(.+)'".r
    val ArchiveFormat = "archive format of (.+)".r
    val Encrypted     = "encrypted entry (.+)".r
    val Locked        = "password of (.+)".r
    val ZipMethod     = "zip compression method (.+)".r
    val MoveAcross    = "rename (.+) → (.+)".r
    val Rename        = "rename (.+)".r
    val ReadOnly      = "(write|create directory|rename|delete) in (.+)".r
    operation match
      case "trash"                             => i18n"The trash is not available here"
      case "trash on this volume"              => i18n"This drive has no trash"
      case "terminal"                          => i18n"No terminal is available"
      case "context menu"                      => i18n"The system context menu is not available here"
      case "elevation"                         => i18n"Administrator rights are not available on this system"
      case "search results"                    => i18n"Search results cannot be changed"
      case "write archive"                     => i18n"Archives of this format cannot be written"
      case "write compressed tar"              => i18n"Compressed tar archives cannot be written"
      case "password of the archive"           => i18n"The archive is encrypted. Open it to enter the password."
      case "encrypted 7z archive"              => i18n"Encrypted 7z archives cannot be opened"
      case "encrypted 7z entry"                => i18n"Encrypted 7z entries cannot be read"
      case "copy link" | "copy directory link" => i18n"Links cannot be copied here"
      case "copy special file"                 => i18n"Special files such as devices and pipes cannot be copied"
      case "operation through a directory link" => i18n"Not possible through a link to a folder"
      case "rename root" | "operate on a root directory" | "trash a root" => i18n"Not possible on a root folder"
      case "replace"                           => i18n"Existing entries cannot be replaced here"
      case SizeLimit(amount, unit) =>
        val size = if unit == "MiB" then s"$amount MiB" else Texts.megabytes(amount.toLong)
        i18n"Files larger than $size cannot be opened here"
      case Scheme(scheme)        => i18n"Addresses of the type “$scheme” are not supported"
      case ArchiveFormat(name)   => i18n"The archive format of $name is not supported"
      case Encrypted(name)       => i18n"$name is encrypted and cannot be read"
      case Locked(name)          => i18n"$name is encrypted. Open it to enter the password."
      case ZipMethod(method)     => i18n"The zip compression method $method is not supported"
      case MoveAcross(from, to)  => i18n"$from cannot be moved to $to: they lie on different shares"
      case ReadOnly(_, archive)  => i18n"$archive cannot be changed: this archive format is read-only"
      case Rename(name)          => i18n"$name cannot be renamed here"
      case other                 => i18n"Operation not supported: ${named("operation", other)}"

  private def megabytes(bytes: Long): String =
    if bytes >= (1L << 20) && bytes % (1L << 20) == 0 then s"${bytes >> 20} MiB" else s"$bytes B"

  /** Text of the type column for entries without an extension of their own: the parent link, folders and files. */
  def entryType(row: FileRow)(using I18nRuntime): String =
    if row.isParentLink then i18nc"Parent"("entry type").resolveNow
    else if row.isDirectory then i18n"Folder".resolveNow
    else if row.kindText.isEmpty then i18n"File".resolveNow
    else row.kindText

  /** A remaining time: seconds, minutes or hours. */
  def duration(seconds: Long): RuntimeMessage =
    if seconds < 60 then i18n"$seconds s"
    else if seconds < 3600 then
      val minutes = f"${seconds / 60}%d:${seconds % 60}%02d"
      i18n"$minutes min"
    else
      val hours = f"${seconds / 3600}%d:${seconds % 3600 / 60}%02d"
      i18n"$hours h"

  /** A keymap key ("Ctrl+Shift+F2") with the modifier names of the language ("Strg+Umschalt+F2"). */
  def keyLabel(key: String)(using I18nRuntime): String =
    key.split('+').iterator.map {
      case "Ctrl"  => i18n"Ctrl".resolveNow
      case "Shift" => i18n"Shift".resolveNow
      case "Alt"   => i18n"Alt".resolveNow
      case "Backspace"   => i18nc"Backspace"("key").resolveNow
      case "Delete"      => i18nc"Delete"("key").resolveNow
      case "Insert"      => i18nc"Insert"("key").resolveNow
      case "Enter"       => i18nc"Enter"("key").resolveNow
      case "Space"       => i18nc"Space"("key").resolveNow
      case "PageUp"      => i18nc"PageUp"("key").resolveNow
      case "PageDown"    => i18nc"PageDown"("key").resolveNow
      case "Home"        => i18nc"Home"("key").resolveNow
      case "End"         => i18nc"End"("key").resolveNow
      case "Escape"      => i18nc"Esc"("key").resolveNow
      case "ContextMenu" => i18nc"Menu key"("key").resolveNow
      case "Left"        => "←"
      case "Right"       => "→"
      case "Up"          => "↑"
      case "Down"        => "↓"
      case "Add"         => "Num +"
      case "Subtract"    => "Num −"
      case other   => other
    }.mkString("+")

  def command(id: String): RuntimeMessage =
    commandTitle(id).getOrElse(I18n.literal(id))

  /** Full title of every known command ID (§12.5: each `@Command` has one). */
  def commandTitle(id: String): Option[RuntimeMessage] = id match
    case "app.settings"             => Some(i18n"Settings")
    case "app.quit"                 => Some(i18n"Quit")
    case "app.commandPalette"       => Some(i18n"Command palette …")
    case "entry.open"               => Some(i18n"Open")
    case "entry.enterFolder"        => Some(i18n"Enter folder")
    case "nav.parent"               => Some(i18n"Parent folder")
    case "nav.root"                 => Some(i18n"Root folder")
    case "nav.back"                 => Some(i18n"Back")
    case "nav.forward"              => Some(i18n"Forward")
    case "panel.roots.left"         => Some(i18n"Choose left root")
    case "panel.roots.right"        => Some(i18n"Choose right root")
    case "panel.roots.active"       => Some(i18n"Choose root")
    case "panel.switch"             => Some(i18n"Switch panel")
    case "panel.swap"               => Some(i18n"Swap panels")
    case "panel.close"              => Some(i18n"Close panel")
    case "layout.splitHorizontal"   => Some(i18n"Split horizontally")
    case "layout.splitVertical"     => Some(i18n"Split vertically")
    case "tab.new"                  => Some(i18n"New tab")
    case "tab.close"                => Some(i18n"Close tab")
    case "tab.next"                 => Some(i18n"Next tab")
    case "tab.prev"                 => Some(i18n"Previous tab")
    case "view.refresh"             => Some(i18n"Refresh")
    case "view.toggleHidden"        => Some(i18n"Show hidden files")
    case "sort.name"                => Some(i18n"Sort by name")
    case "sort.extension"           => Some(i18n"Sort by type")
    case "sort.date"                => Some(i18n"Sort by date")
    case "sort.size"                => Some(i18n"Sort by size")
    case "mark.toggle"              => Some(i18n"Toggle mark")
    case "mark.toggleAndMeasure"    => Some(i18n"Mark entry")
    case "mark.invert"              => Some(i18n"Invert marks")
    case "mark.all"                 => Some(i18n"Mark all")
    case "mark.byPattern"           => Some(i18n"Mark by pattern …")
    case "mark.unmarkByPattern"     => Some(i18n"Unmark by pattern …")
    case "favorites.show"           => Some(i18n"Favorites")
    case "favorites.toggle"         => Some(i18n"Add or remove favorite")
    case "terminal.open"            => Some(i18n"Terminal")
    case "terminal.focus"           => Some(i18n"Focus terminal")
    case "terminal.external"        => Some(i18n"External terminal")
    case "file.properties"          => Some(i18n"Properties")
    case "file.rename"              => Some(i18n"Rename")
    case "file.view"                => Some(i18n"View")
    case "file.edit"                => Some(i18n"Edit")
    case "file.compare"             => Some(i18n"Compare files")
    case "file.checksum"            => Some(i18n"Checksums …")
    case "file.verifyChecksums"     => Some(i18n"Verify checksums")
    case "tool.run"                 => Some(i18n"Run tool …")
    case "tool.configure"           => Some(i18n"Own tools …")
    case "edit.undo"                => Some(i18n"Undo")
    case "file.copy"                => Some(i18n"Copy")
    case "file.copyAs"              => Some(i18n"Copy as…")
    case "file.move"                => Some(i18n"Move")
    case "file.makeDirectory"       => Some(i18n"New folder")
    case "file.newFile"             => Some(i18n"New file")
    case "file.trash"               => Some(i18n"Delete")
    case "file.delete"              => Some(i18n"Delete permanently")
    case "remote.connect"           => Some(i18n"Connect remote")
    case "view.quickView"           => Some(i18n"Quick view")
    case "view.info"                => Some(i18n"Info")
    case "view.tree"                => Some(i18n"Folder tree")
    case "view.brief"               => Some(i18n"Brief list")
    case "view.thumbnails"          => Some(i18n"Thumbnails")
    case "view.full"                => Some(i18n"Full list")
    case "jobs.show"                => Some(i18n"Jobs")
    case "window.new"               => Some(i18n"New window")
    case "tab.detach"               => Some(i18n"Move tab to a new window")
    case "archive.pack"             => Some(i18n"Pack into archive")
    case "archive.unpack"           => Some(i18n"Unpack archive")
    case "file.contextMenu"         => Some(i18n"System context menu")
    case "search.open"              => Some(i18n"Find files")
    case "compare.sync"             => Some(i18n"Compare and synchronize folders")
    case "compare.mark"             => Some(i18n"Mark differences")
    case "file.multiRename"         => Some(i18n"Multi-rename")
    case "clipboard.copy"           => Some(i18n"Copy to clipboard")
    case "clipboard.cut"            => Some(i18n"Cut to clipboard")
    case "clipboard.paste"          => Some(i18n"Paste files")
    case _                          => None

  /** Short title for the command bar, where the full title is too long. */
  def bar(id: String): RuntimeMessage = id match
    case "panel.roots.left"  => i18n"Left"
    case "panel.roots.right" => i18n"Right"
    case "search.open"       => i18n"Find"
    case "compare.sync"      => i18n"Compare"
    case "compare.mark"      => i18n"Differences"
    case "file.delete"       => i18n"Erase"
    case "archive.pack"      => i18n"Pack"
    case "archive.unpack"    => i18n"Unpack"
    case "view.quickView"    => i18n"Quick"
    case "view.tree"         => i18n"Tree"
    case "sort.name"         => i18n"By name"
    case "sort.extension"    => i18n"By type"
    case "sort.date"         => i18n"By date"
    case "sort.size"         => i18n"By size"
    case _                   => command(id)

  /** Header of a file list column by its ID. */
  def column(id: String): RuntimeMessage = id match
    case "name"       => i18n"Name"
    case "extension"  => i18n"Type"
    case "date"       => i18n"Modified"
    case "size"       => i18n"Size"
    case "attributes" => i18n"Attributes"
    case "git"        => i18n"Git"
    case "location"   => i18n"Location"
    case other        => I18n.literal(other)

  /** Name of a virtual root such as the results of a search, for the drive button. */
  def virtualRoot(kind: String): RuntimeMessage = kind match
    case "search" => i18nc"Search"("root")
    case other    => I18n.literal(other)

  def jobState(state: JobState): RuntimeMessage = state match
    case JobState.Queued    => i18n"Queued"
    case JobState.Scanning  => i18n"Scanning"
    case JobState.Running   => i18n"Running"
    case JobState.Paused    => i18n"Paused"
    case JobState.Waiting   => i18n"Waiting for a decision"
    case JobState.Finished  => i18n"Finished"
    case JobState.Cancelled => i18n"Cancelled"
    case JobState.Failed    => i18n"Failed"

  def volumeKind(kind: VolumeKind): RuntimeMessage = kind match
    case VolumeKind.Home      => i18n"Home folder"
    case VolumeKind.Fixed     => i18n"Local disk"
    case VolumeKind.Removable => i18n"Removable disk"
    case VolumeKind.Network   => i18n"Network drive"
    case VolumeKind.Optical   => i18n"Optical drive"
    case VolumeKind.Other     => i18n"Drive"

  def modifiedRange(range: ModifiedRange): RuntimeMessage = range match
    case ModifiedRange.Anytime       => i18n"any time"
    case ModifiedRange.Today         => i18n"today"
    case ModifiedRange.Week          => i18n"in the last 7 days"
    case ModifiedRange.Month         => i18n"in the last 30 days"
    case ModifiedRange.Year          => i18n"in the last 12 months"
    case ModifiedRange.OlderThanYear => i18n"more than a year ago"

  /** Name of a theme setting ("system", "light", "dark"). */
  def theme(id: String): RuntimeMessage = id match
    case "system" => i18n"System"
    case "light"  => i18n"Light"
    case "dark"   => i18n"Dark"
    case other    => I18n.literal(other)

  def platformMode(mode: PlatformMode): RuntimeMessage = mode match
    case PlatformMode.Auto     => i18n"Automatic: native where available"
    case PlatformMode.Portable => i18n"Portable: Java implementations only"
    case PlatformMode.Strict   => i18n"Strict: native backends required"

  def operationAction(action: OperationAction): RuntimeMessage = action match
    case OperationAction.Replace      => i18n"Replace"
    case OperationAction.ReplaceOlder => i18n"Replace if newer"
    case OperationAction.Merge        => i18n"Merge folders"
    case OperationAction.Rename       => i18n"Use a different name"
    case OperationAction.Skip         => i18n"Skip"
    case OperationAction.Retry        => i18n"Retry"
    case OperationAction.Abort        => i18n"Cancel job"

  def decisionScope(scope: DecisionScope): RuntimeMessage = scope match
    case DecisionScope.Entry   => i18n"This entry"
    case DecisionScope.Similar => i18n"Similar cases"
    case DecisionScope.All     => i18n"All applicable cases"

  /** How the two sides of a compared entry relate, as the compare dialog's status column shows it. */
  def compareStatus(status: CompareStatus): RuntimeMessage = status match
    case CompareStatus.Equal      => i18n"equal"
    case CompareStatus.LeftNewer  => i18n"left newer"
    case CompareStatus.RightNewer => i18n"right newer"
    case CompareStatus.Different  => i18n"different"
    case CompareStatus.LeftOnly   => i18n"only left"
    case CompareStatus.RightOnly  => i18n"only right"
    case CompareStatus.Mismatch   => i18n"file vs. folder"

  def checksumState(state: ChecksumState): RuntimeMessage = state match
    case ChecksumState.Waiting  => i18n"Waiting"
    case ChecksumState.Done     => i18n"Hashed"
    case ChecksumState.Match    => i18n"OK"
    case ChecksumState.Mismatch => i18n"Different"
    case ChecksumState.Missing  => i18n"Missing"
    case ChecksumState.Failed   => i18n"Error"

  def syncAction(action: SyncAction): RuntimeMessage = action match
    case SyncAction.CopyRight   => i18n"Copy to the right"
    case SyncAction.CopyLeft    => i18n"Copy to the left"
    case SyncAction.DeleteLeft  => i18n"Delete on the left"
    case SyncAction.DeleteRight => i18n"Delete on the right"
    case SyncAction.Skip        => i18n"Leave alone"

  def syncDirection(direction: SyncDirection): RuntimeMessage = direction match
    case SyncDirection.Both        => i18n"Both ways"
    case SyncDirection.LeftToRight => i18n"Left → right"
    case SyncDirection.RightToLeft => i18n"Right → left"

  def caseChange(change: CaseChange): RuntimeMessage = change match
    case CaseChange.Keep  => i18n"unchanged"
    case CaseChange.Lower => i18n"lower case"
    case CaseChange.Upper => i18n"UPPER CASE"
    case CaseChange.Title => i18n"Each Word Capitalized"

  /** Why a new name of the multi-rename cannot be used. */
  def renameProblem(problem: RenameProblem): RuntimeMessage = problem match
    case RenameProblem.Empty     => i18n"empty name"
    case RenameProblem.Invalid   => i18n"not allowed here"
    case RenameProblem.Duplicate => i18n"appears twice"
    case RenameProblem.Exists    => i18n"already exists"
