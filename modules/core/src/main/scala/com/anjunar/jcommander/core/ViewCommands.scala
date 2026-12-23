package com.anjunar.jcommander.core

import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.{Interaction, ServerInfo}
import com.anjunar.jcommander.state.{RemoteProfile, StateStore}
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.ReadOnlyProperty
import com.anjunar.scalaee.reflection.annotation.reflect

/** Commands that open, close and switch views and windows (§7, Appendix A "Neu gegenüber der Vorlage"). */
@Singleton
class ViewCommands(stateStore: StateStore) extends CommandSet:
  override def applicable(id: String, workspace: Workspace): Option[ReadOnlyProperty[Boolean]] =
    Option.when(id == "tab.detach")(Applicable.severalTabs(workspace))


  @Command("view.quickView")
  def quickView(workspace: Workspace): Unit = toggleBeside(workspace, ViewKindId.QuickView)

  @Command("view.info")
  def info(workspace: Workspace): Unit = toggleBeside(workspace, ViewKindId.Info)

  @Command("jobs.show")
  def jobs(workspace: Workspace): Unit = toggleBeside(workspace, ViewKindId.Jobs)

  @Command("view.tree")
  def tree(workspace: Workspace): Unit =
    workspace.activePanel.get.foreach { panel =>
      val current = panel.activeView.get
      if current.exists(_.kind == ViewKindId.Tree) then
        val at = current.flatMap(_.capability[HasLocation]).map(_.location.get)
        closeKind(panel, ViewKindId.Tree, replacement = at)
      else
        val at = current.flatMap(_.capability[HasLocation]).map(_.location.get).filterNot(_.root.isInstanceOf[RootRef.Virtual])
        panel.newTab(at, ViewKindId.Tree)
    }

  @Command("view.brief")
  def brief(list: HasDisplayMode): Unit =
    list.showAs(if list.display.get == DisplayMode.Brief then DisplayMode.Full else DisplayMode.Brief)

  @Command("view.thumbnails")
  def thumbnails(list: HasDisplayMode): Unit =
    list.showAs(if list.display.get == DisplayMode.Thumbnails then DisplayMode.Full else DisplayMode.Thumbnails)

  @Command("view.full")
  def full(list: HasDisplayMode): Unit = list.showAs(DisplayMode.Full)

  @Command("window.new")
  def newWindow(workspace: Workspace): Unit =
    val start = workspace.activeView.get.flatMap(_.capability[HasLocation]).map(_.location.get)
      .filterNot(_.root.isInstanceOf[RootRef.Virtual]).getOrElse(Location.home)
    workspace.openWindow(start)

  @Command("tab.detach")
  def detach(workspace: Workspace): Unit =
    if !workspace.detachActiveTab() then workspace.postNotice(Message.of("notice.detachLastTab"))

  /** F9: the embedded terminal in the current folder (§2 "eingebettet, wo die Plattform es hergibt"). An open
    * terminal tab changes into the folder and takes the focus; otherwise a new one opens beside the active panel.
    * The operating system's own terminal stays available as `terminal.external`.
    */
  @Command("terminal.open")
  def openTerminal(loc: HasLocation, workspace: Workspace): Unit =
    val location = loc.location.get
    val here     = Option.when(location.root == RootRef.Local)(location)
    val existing = workspace.panels.asSeq.flatMap(_.tabs.asSeq).map(_.view).find(_.kind == ViewKindId.Terminal)
    for
      terminal <- existing
      at       <- here
      nav      <- terminal.capability[Navigable]
    do nav.navigate(at)
    focusOrOpenTerminal(workspace, here)

  /** Ctrl+`: to the embedded terminal of the window, opening one beside the active panel if needed. */
  @Command("terminal.focus")
  def focusTerminal(workspace: Workspace): Unit =
    // From the terminal, the same key leads back to the panels.
    if workspace.activeView.get.exists(_.kind == ViewKindId.Terminal) then workspace.switchPanel()
    else focusOrOpenTerminal(workspace)

  private def focusOrOpenTerminal(workspace: Workspace, at: Option[Location] = None): Unit =
    val withTerminal = workspace.panels.asSeq.find(_.tabs.asSeq.exists(_.view.kind == ViewKindId.Terminal))
    withTerminal match
      case Some(panel) =>
        val index = panel.tabs.asSeq.indexWhere(_.view.kind == ViewKindId.Terminal)
        panel.activeIndex.set(index)
        panel.activate()
        panel.requestFocus()
      case None =>
        // A shell needs a local folder: search results or an archive give way to the other panel's folder.
        val beside = besidePanel(workspace)
        val start = at.orElse((workspace.activeView.get.toSeq ++ beside.flatMap(_.activeView.get).toSeq)
          .flatMap(_.capability[HasLocation]).map(_.location.get)
          .find(_.root == RootRef.Local))
        beside.orElse(workspace.activePanel.get).foreach { panel =>
          panel.newTab(start, ViewKindId.Terminal)
          panel.activate()
          panel.requestFocus()
        }

  /** The panel a follower view goes to: the target panel, else any other panel. */
  private def besidePanel(workspace: Workspace): Option[PanelHandle] =
    val active = workspace.activePanel.get
    workspace.targetPanel.get.orElse(workspace.panels.asSeq.find(panel => !active.exists(_ eq panel)))

  private def toggleBeside(workspace: Workspace, kind: ViewKindId): Unit =
    workspace.panels.asSeq.find(_.activeView.get.exists(_.kind == kind)) match
      case Some(panel) => closeKind(panel, kind, replacement = None)
      case None =>
        besidePanel(workspace).orElse(workspace.activePanel.get).foreach { panel =>
          val existing = panel.tabs.asSeq.indexWhere(_.view.kind == kind)
          if existing >= 0 then panel.activeIndex.set(existing)
          else panel.newTab(None, kind)
        }
        stateStore.scheduleSave()

  /** Closes the active `kind` tab of a panel; a last tab gives way to a list first. */
  private def closeKind(panel: PanelHandle, kind: ViewKindId, replacement: Option[Location]): Unit =
    panel.activeTab.get.filter(_.view.kind == kind).foreach { tab =>
      if panel.tabs.size == 1 then panel.newTab(replacement.orElse(Some(Location.home)), ViewKindId.List)
      panel.closeTab(tab)
    }

/** A remote profile chosen or entered in the connect dialog (F11). */
final case class RemoteConnectChoice(profile: RemoteProfile, remember: Boolean)

/** Connect dialog of remote profiles (§4.4 sftp, §9.1 `remotes[]`); the UI implements it. */
@reflect
trait RemoteConnectDialog:
  def choose(profiles: Seq[RemoteProfile]): Option[RemoteConnectChoice]

@Singleton
class RemoteCommands(stateStore: StateStore, dialog: RemoteConnectDialog) extends CommandSet:

  @Command("remote.connect")
  def connect(navigable: Navigable): Unit =
    val remotes = stateStore.state.remotes
    dialog.choose(remotes.snapshot).foreach { choice =>
      val profile = choice.profile
      if choice.remember then
        val index = remotes.snapshot.indexWhere(_.id == profile.id)
        if index >= 0 then remotes.update(index, profile) else remotes.add(profile)
        stateStore.scheduleSave()
      else if !remotes.snapshot.exists(_.id == profile.id) then
        // The provider finds profiles in the state tree; an unsaved one lives there for this session only.
        remotes.add(profile)
      navigable.navigate(RemoteCommands.startOf(profile))
    }

  /** The saved connections, for the root picker below the drive button. */
  def servers: Seq[ServerInfo] =
    stateStore.state.remotes.snapshot.map(profile =>
      ServerInfo(profile.id, RemoteCommands.address(profile), RemoteCommands.startOf(profile))
    )

object RemoteCommands:
  /** The protocols a server can be reached with (§4.4), in the order of the connect dialog. */
  val Protocols: Seq[String] = Seq("sftp", "webdav", "smb", "s3")

  /** The protocol of a profile; an unknown or empty one is SFTP, as servers were before there was a choice. */
  def protocolOf(profile: RemoteProfile): String =
    val id = Option(profile.protocol).map(_.trim.toLowerCase(java.util.Locale.ROOT)).getOrElse("")
    if Protocols.contains(id) then id else "sftp"

  /** The usual port of a protocol: 22 for SFTP, 445 for SMB, 443 or 80 for WebDAV and S3 with and without TLS. */
  def defaultPort(protocol: String, tls: Boolean): Int =
    protocol match
      case "smb"            => 445
      case "webdav" | "s3" => if tls then 443 else 80
      case _                => 22

  /** "user@host", with the port when it is not the usual one of the protocol; other protocols than SFTP lead with
    * theirs: `webdav://anna@cloud.example.org`.
    */
  def address(profile: RemoteProfile): String =
    val protocol = protocolOf(profile)
    val user     = if profile.user.isEmpty then "" else s"${profile.user}@"
    val port     = if profile.port == defaultPort(protocol, profile.tls) || profile.port <= 0 then "" else s":${profile.port}"
    val scheme   = if protocol == "sftp" then "" else s"$protocol://"
    s"$scheme$user${profile.host}$port"

  /** The folder a connection opens in. SFTP: the profile's directory, else the server's root. WebDAV: the root of the
    * mount, which is the profile's directory. SMB and S3: the share or bucket and the folder in it, the list of shares
    * or buckets without one.
    */
  def startOf(profile: RemoteProfile): Location =
    val protocol = protocolOf(profile)
    val segments =
      if protocol == "webdav" then Vector.empty
      else profile.directory.split("[/\\\\]").iterator.map(_.trim).filter(_.nonEmpty).toVector
    Location(RootRef.Remote(protocol, profile.id), VfsPath(segments))

/** Packing into and unpacking from archives as ordinary transfer jobs (§2.1, §4.4, Phase 6). */
@Singleton
class ArchiveCommands(operations: OperationService, content: ContentService, vfs: Vfs, tasks: Tasks, interaction: Interaction)
    extends CommandSet:
  override def applicable(id: String, workspace: Workspace): Option[ReadOnlyProperty[Boolean]] = id match
    case "archive.pack"   => Some(Applicable.entries(workspace))
    case "archive.unpack" => Some(Applicable.files(workspace))
    case _                => None


  /** Alt+F5: the marked entries into a new zip archive in the target folder. */
  @Command("archive.pack")
  def pack(selection: HasSelection, @target target: TransferTarget, workspace: Workspace): Unit =
    val sources = selection.effective.iterator.filterNot(_.isParentLink).map(_.location).toVector
    if sources.nonEmpty then
      val suggested = (if sources.size == 1 then baseName(sources.head.name) else target.targetLocation.name) + ".zip"
      interaction.askText(Message.of("command.archive.pack"), Message.of("archive.name"), suggested)
        .map(_.trim).filter(_.nonEmpty)
        .foreach { raw =>
          val name = if ArchiveCommands.emptyArchive(raw).isDefined then raw else s"$raw.zip"
          val archive = target.targetLocation / name
          tasks.run { cancel =>
            given Cancel = cancel
            val exists =
              try
                vfs.stat(archive)
                true
              catch case _: VfsException => false
            if exists then throw VfsException(VfsError.AlreadyExists(archive.displayString))
            content.save(archive, ArchiveCommands.emptyArchive(name).get)
          } {
            case Right(()) =>
              operations.submit(OperationRequest.Transfer(sources, Location(RootRef.Archive(archive), VfsPath.Root), false, None))
            case Left(error) =>
              interaction.showError(Message.of("dialog.error.title"), error.toMessage)
          }
        }

  /** Alt+F9: the contents of the archives under the cursor or marked into a folder. */
  @Command("archive.unpack")
  def unpack(selection: HasSelection, @target target: TransferTarget): Unit =
    val archives = selection.effective.iterator.filter(item => !item.isParentLink && !item.isDirectory).map(_.location).toVector
    if archives.nonEmpty then
      interaction.chooseDestination(Message.of("command.archive.unpack"), archives, target.targetLocation).foreach { raw =>
        Location.resolveUserInput(raw, Some(target.targetLocation)) match
          case Left(_) => interaction.showError(Message.of("dialog.error.title"), VfsError.InvalidName(raw).toMessage)
          case Right(destination) =>
            tasks.run { cancel =>
              given Cancel = cancel
              archives.map { archive =>
                val root = Location(RootRef.Archive(archive), VfsPath.Root)
                vfs.listAll(root).map(entry => root / entry.name)
              }
            } {
              case Right(contents) =>
                contents.filter(_.nonEmpty).foreach { sources =>
                  operations.submit(OperationRequest.Transfer(sources, destination, false, None))
                }
              case Left(error) =>
                interaction.showError(Message.of("dialog.error.title"), error.toMessage)
            }
      }

  private def baseName(name: String): String =
    val dot = name.lastIndexOf('.')
    if dot > 0 then name.substring(0, dot) else name

object ArchiveCommands:
  /** An empty zip archive: just the end of central directory record (22 bytes). */
  val EmptyZip: Array[Byte] = Array[Byte](0x50, 0x4b, 0x05, 0x06) ++ Array.fill[Byte](18)(0)

  /** An empty tar archive: two zero blocks of 512 bytes. */
  val EmptyTar: Array[Byte] = Array.fill[Byte](1024)(0)

  /** An empty 7z archive as 7-Zip writes it: the signature header with no header after it. */
  val EmptySevenZip: Array[Byte] =
    val crc = new java.util.zip.CRC32
    crc.update(new Array[Byte](20))
    val value = crc.getValue
    Array[Byte]('7', 'z', 0xbc.toByte, 0xaf.toByte, 0x27, 0x1c, 0, 4) ++
      (0 until 4).map(i => ((value >>> (8 * i)) & 0xff).toByte) ++ Array.fill[Byte](20)(0)

  /** An empty RAR 5 archive: the signature, the main header, and the header that ends every archive. */
  val EmptyRar: Array[Byte] =
    def header(fields: Byte*): Array[Byte] =
      val crc = new java.util.zip.CRC32
      crc.update(fields.toArray)
      (0 until 4).map(i => (crc.getValue >>> (8 * i)).toByte).toArray ++ fields
    Array[Byte]('R', 'a', 'r', '!', 0x1a, 7, 1, 0) ++ header(3, 1, 0, 0) ++ header(3, 5, 4, 0)

  /** The bytes of an empty archive of the writable format the name asks for, if it is one. */
  def emptyArchive(name: String): Option[Array[Byte]] =
    val lower = name.toLowerCase(java.util.Locale.ROOT)
    if lower.endsWith(".zip") then Some(EmptyZip)
    else if lower.endsWith(".tar") then Some(EmptyTar)
    else if lower.endsWith(".7z") then Some(EmptySevenZip)
    else if lower.endsWith(".rar") then Some(EmptyRar)
    else if lower.endsWith(".tar.gz") || lower.endsWith(".tgz") then
      val bytes = new java.io.ByteArrayOutputStream()
      val gzip  = new java.util.zip.GZIPOutputStream(bytes)
      try gzip.write(EmptyTar)
      finally gzip.close()
      Some(bytes.toByteArray)
    else None
