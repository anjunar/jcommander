package com.anjunar.jcommander.core

import java.time.ZoneId
import java.time.format.{DateTimeFormatter, FormatStyle}
import java.util.Locale

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.state.*
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty}

/** Phase-1 navigation, selection, sorting, tab, layout, favorites, settings, and system commands
  * (§8.1, Appendix A). Annotated `@Singleton` so invocation hits the real instance without proxy.
  */
@Singleton
class NavigationAndPanelCommands(
    stateStore: StateStore,
    volumes: VolumeService,
    shells: ShellService,
    interaction: Interaction,
    vfs: Vfs,
    tasks: Tasks,
    mounts: MountManager,
    remotes: RemoteCommands
) extends CommandSet:

  override def applicable(id: String, workspace: Workspace): Option[ReadOnlyProperty[Boolean]] = id match
    case "entry.open"                            => Some(Applicable.anythingAtCursor(workspace))
    case "entry.enterFolder"                     => Some(Applicable.folderAtCursor(workspace))
    case "nav.parent"                            => Some(Applicable.parentFolder(workspace))
    case "nav.root"                              => Some(Applicable.belowRoot(workspace))
    case "nav.back"                              => Some(Applicable.back(workspace))
    case "nav.forward"                           => Some(Applicable.forward(workspace))
    case "tab.close" | "tab.next" | "tab.prev"   => Some(Applicable.severalTabs(workspace))
    case "panel.close"                           => Some(Applicable.severalPanels(workspace))
    case "mark.toggle" | "mark.toggleAndMeasure" => Some(Applicable.entryAtCursor(workspace))
    case _                                       => None

  @Command("entry.open")
  def openEntry(selection: HasSelection, nav: Navigable, workspace: Workspace): Unit =
    selection.cursor.get.foreach { item =>
      if item.isParentLink then
        nav.navigate(item.location)
      else if item.isDirectory then
        nav.navigate(item.location)
      else
        tasks.run { cancel =>
          given Cancel = cancel
          if isContainer(item) then Left(Location(RootRef.Archive(item.location), VfsPath.Root))
          else
            val local = vfs.localPath(item.location)
            val link  = local.flatMap(path => if shells.supported then shells.resolveLink(path) else None)
            link.filter(java.nio.file.Files.isDirectory(_)) match
              case Some(folder) => Left(Location.fromLocalPath(folder))
              case None =>
                local match
                  case Some(path) if shells.supported =>
                    shells.openDefault(path)
                    Right(None)
                  case _ =>
                    Right(Some(Message.of("notice.unsupportedRemoteOpen", "path" -> item.location.displayString)))
        } {
          case Right(Left(folder)) => nav.navigate(folder)
          case Right(Right(notice)) => notice.foreach(workspace.postNotice)
          case Left(_) =>
            workspace.postNotice(Message.of("error.openFailed", "path" -> item.location.displayString))
        }
    }

  /** Archives are entered like folders (§2.1, §4.4): the extension and the first bytes decide. */
  private def isContainer(item: Item)(using Cancel): Boolean =
    val candidates = mounts.providers
    candidates.nonEmpty && {
      val head =
        try
          mounts.withSession(item.location.root) { session =>
            val channel = session.read(item.location.path)
            try channel.readAllBytes(512)
            finally channel.close()
          }
        catch case scala.util.control.NonFatal(_) => Array.emptyByteArray
      candidates.exists(_.detectsContainer(item.name, head))
    }

  @Command("entry.enterFolder")
  def enterFolder(selection: HasSelection, nav: Navigable): Unit =
    selection.cursor.get.filter(i => i.isDirectory && !i.isParentLink).foreach { item =>
      nav.navigate(item.location)
    }

  @Command("nav.parent")
  def navigateParent(loc: HasLocation, nav: Navigable): Unit =
    val current = loc.location.get
    current.parent.foreach { parentLoc =>
      val focusName =
        current.root match
          case RootRef.Archive(container) if current.path.isEmpty => Some(container.name)
          case _                                                  => current.path.name
      nav.navigate(parentLoc, focusName)
    }

  @Command("nav.back")
  def navigateBack(history: HasHistory): Unit = history.goBack()

  @Command("nav.forward")
  def navigateForward(history: HasHistory): Unit = history.goForward()

  @Command("nav.root")
  def navigateRoot(loc: HasLocation, nav: Navigable): Unit =
    val current = loc.location.get
    val rootLoc = current.rootLocation
    if rootLoc != current then nav.navigate(rootLoc)

  @Command("panel.roots.left")
  def chooseLeftRoot(workspace: Workspace): Unit =
    chooseRootForSide(workspace, 0)

  @Command("panel.roots.right")
  def chooseRightRoot(workspace: Workspace): Unit =
    chooseRootForSide(workspace, 1)

  @Command("panel.roots.active")
  def chooseActiveRoot(workspace: Workspace): Unit =
    workspace.activePanel.get.foreach(chooseRoot)

  private def chooseRootForSide(workspace: Workspace, sideIndex: Int): Unit =
    workspace.panelAtSide(sideIndex).orElse(workspace.activePanel.get).foreach(chooseRoot)

  private def chooseRoot(panel: PanelHandle): Unit =
    tasks.run(_ => volumes.roots()) {
      case Right(available) =>
        panel.activeView.get.flatMap(_.capability[Navigable]).foreach { view =>
          val current = panel.activeView.get.flatMap(_.capability[HasLocation]).map(_.location.get)
          interaction.chooseRoot(panel.panelId, current, available, remotes.servers).foreach { chosen =>
            panel.activate()
            chosen match
              case RootChoice.Open(location) => view.navigate(location)
              case RootChoice.NewConnection  => remotes.connect(view)
            panel.requestFocus()
          }
        }
      case Left(error) => panel.reportError(error)
    }

  @Command("view.refresh")
  def refresh(refreshable: Refreshable): Unit =
    refreshable.refresh()

  @Command("view.toggleHidden")
  def toggleHidden(workspace: Workspace): Unit =
    val hiddenProp = stateStore.state.settings.get.panels.get.showHidden
    hiddenProp.modify(!_)
    stateStore.scheduleSave()
    workspace.panels.asSeq.foreach { panel =>
      panel.tabs.asSeq.foreach { tab =>
        tab.view.capability[Refreshable].foreach(_.refresh())
      }
    }

  @Command("panel.switch")
  def switchPanel(workspace: Workspace): Unit =
    workspace.switchPanel()

  @Command("panel.swap")
  def swapPanels(workspace: Workspace): Unit =
    workspace.swapPanels()

  @Command("tab.new")
  def newTab(workspace: Workspace): Unit =
    workspace.activePanel.get.foreach(_.newTab())

  @Command("tab.close")
  def closeTab(workspace: Workspace): Unit =
    workspace.activePanel.get.foreach(_.closeActiveTab())

  @Command("tab.next")
  def nextTab(workspace: Workspace): Unit =
    workspace.activePanel.get.foreach(_.cycleTab(1))

  @Command("tab.prev")
  def prevTab(workspace: Workspace): Unit =
    workspace.activePanel.get.foreach(_.cycleTab(-1))

  @Command("sort.name")
  def sortByName(sortable: Sortable): Unit =
    sortable.sortBy(sortable.sort.get.toggledOn(SortKey.Name))

  @Command("sort.extension")
  def sortByExtension(sortable: Sortable): Unit =
    sortable.sortBy(sortable.sort.get.toggledOn(SortKey.Extension))

  @Command("sort.date")
  def sortByDate(sortable: Sortable): Unit =
    sortable.sortBy(sortable.sort.get.toggledOn(SortKey.Modified))

  @Command("sort.size")
  def sortBySize(sortable: Sortable): Unit =
    sortable.sortBy(sortable.sort.get.toggledOn(SortKey.Size))

  @Command("mark.toggle")
  def markToggle(markable: Markable): Unit =
    markable.toggleMark(advance = true)

  /** Space: marks like Insert and goes on to the next line, so a run of entries is marked by holding it. */
  @Command("mark.toggleAndMeasure")
  def markToggleWithSpace(markable: Markable): Unit =
    markable.toggleMark(advance = true)

  @Command("mark.invert")
  def markInvert(markable: Markable): Unit =
    markable.invertMarks()

  @Command("mark.all")
  def markAll(markable: Markable): Unit =
    markable.markAll()

  @Command("favorites.show")
  def showFavorites(nav: Navigable, loc: HasLocation, workspace: Workspace): Unit =
    val favList = stateStore.state.favorites.snapshot.map(f => (f.name, f.location))
    interaction.chooseFavorite(favList).foreach {
      case FavoriteChoice.ToggleCurrent =>
        toggleFavoriteLocation(loc.location.get, workspace)
      case FavoriteChoice.NavigateTo(destination) =>
        nav.navigate(destination)
    }

  @Command("favorites.toggle")
  def toggleFavorite(loc: HasLocation, workspace: Workspace): Unit =
    toggleFavoriteLocation(loc.location.get, workspace)

  private def toggleFavoriteLocation(current: Location, workspace: Workspace): Unit =
    val favs = stateStore.state.favorites
    val idx  = favs.snapshot.indexWhere(_.location == current)
    if idx >= 0 then
      favs.removeAt(idx)
      workspace.postNotice(Message.of("notice.favoriteRemoved"))
    else
      favs.add(Favorite(current.name, current))
      workspace.postNotice(Message.of("notice.favoriteAdded"))
    stateStore.scheduleSave()

  @Command("layout.splitHorizontal")
  def splitHorizontal(workspace: Workspace): Unit =
    workspace.splitActivePanel(SplitOrientation.Horizontal)

  @Command("layout.splitVertical")
  def splitVertical(workspace: Workspace): Unit =
    workspace.splitActivePanel(SplitOrientation.Vertical)

  @Command("panel.close")
  def closePanel(workspace: Workspace): Unit =
    workspace.closeActivePanel()

@Singleton
class AppAndSystemCommands(
    stateStore: StateStore,
    terminals: TerminalService,
    shells: ShellService,
    interaction: Interaction,
    vfs: Vfs,
    tasks: Tasks
) extends CommandSet:

  override def applicable(id: String, workspace: Workspace): Option[ReadOnlyProperty[Boolean]] = id match
    case "terminal.external" => Some(Applicable.localFolder(workspace, vfs))
    case "file.properties"   => Some(Applicable.entryAtCursor(workspace))
    case _                   => None

  @Command("app.settings")
  def openSettings(workspace: Workspace): Unit =
    val settings = stateStore.state.settings.get
    val general  = settings.general.get
    val panels   = settings.panels.get
    val viewer   = settings.viewer.get
    val current = SettingsEdit(
      locale = general.locale.get,
      theme = general.theme.get,
      showHidden = panels.showHidden.get,
      foldersFirst = panels.foldersFirst.get,
      restoreSession = general.restoreSession.get,
      iconStyle = panels.iconStyle.get,
      parseLimitMb = viewer.parseLimitMb.get,
      imageLimitMb = viewer.imageLimitMb.get,
      editorLimitMb = viewer.editorLimitMb.get,
      author = viewer.author.get
    )
    interaction.editSettings(current).foreach { edited =>
      val refreshNeeded =
        edited.showHidden != current.showHidden ||
          edited.foldersFirst != current.foldersFirst ||
          edited.locale != current.locale
      Property.batch {
        general.locale.set(edited.locale)
        general.theme.set(edited.theme)
        general.restoreSession.set(edited.restoreSession)
        panels.showHidden.set(edited.showHidden)
        panels.foldersFirst.set(edited.foldersFirst)
        panels.iconStyle.set(edited.iconStyle)
        viewer.parseLimitMb.set(math.max(1, edited.parseLimitMb))
        viewer.imageLimitMb.set(math.max(1, edited.imageLimitMb))
        viewer.editorLimitMb.set(math.max(1, edited.editorLimitMb))
        viewer.author.set(edited.author.trim)
      }
      stateStore.scheduleSave()
      if refreshNeeded then
        workspace.panels.asSeq.foreach(_.tabs.asSeq.foreach(_.view.capability[Refreshable].foreach(_.refresh())))
    }

  @Command("app.quit")
  def quit(workspace: Workspace): Unit =
    workspace.requestQuit()

  /** The operating system's own terminal in the current folder, outside the window (§11, stage 1). */
  @Command("terminal.external")
  def openExternalTerminal(loc: HasLocation, workspace: Workspace): Unit =
    val location = loc.location.get
    tasks.run { _ =>
      vfs.localPath(location).filter(_ => terminals.supported) match
        case Some(dir) => terminals.openExternal(dir)
        case None      => throw VfsException(VfsError.Unsupported("terminal"))
    } {
      case Right(()) => ()
      case Left(error) => workspace.postNotice(error.toMessage)
    }

  /** The system's properties window where there is one (Windows, macOS); otherwise JCommander's own
    * (§5.2): name, type, place, size, times, owner and permissions, which can be changed for a local
    * file on a POSIX file system.
    */
  @Command("file.properties")
  def showProperties(selection: HasSelection): Unit =
    selection.cursor.get.filterNot(_.isParentLink).foreach { item =>
      tasks.run { _ =>
        if vfs.localPath(item.location).exists(p => shells.supported && shells.showProperties(p)) then None
        else Some(EntryPropertiesReader.read(item, vfs.localPath(item.location), formatLocale))
      } {
        case Right(None)             => ()
        case Right(Some(properties)) => editProperties(item, properties)
        case Left(error)             => interaction.showError(Message.of("dialog.error.title"), error.toMessage)
      }
    }

  private def formatLocale: Locale =
    GeneralSettings.formatLocale(stateStore.state.settings.get.general.get.locale.get)

  private def editProperties(item: Item, properties: EntryProperties): Unit =
    for
      changed <- interaction.showProperties(properties)
      path <- vfs.localPath(item.location)
      if properties.permissions.exists(_ != changed)
    do
      // The folder's watcher shows the new permissions in the list.
      tasks.run(_ => EntryPropertiesReader.setPermissions(path, changed)) {
        case Right(())   => ()
        case Left(error) => interaction.showError(Message.of("dialog.error.title"), error.toMessage)
      }
