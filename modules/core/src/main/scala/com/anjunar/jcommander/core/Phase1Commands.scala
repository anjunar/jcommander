package com.anjunar.jcommander.core

import java.time.ZoneId
import java.time.format.{DateTimeFormatter, FormatStyle}
import java.util.Locale

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.state.*
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.Property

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
    tasks: Tasks
) extends CommandSet:

  @Command("entry.open")
  def openEntry(selection: HasSelection, nav: Navigable, workspace: Workspace): Unit =
    selection.cursor.get.foreach { item =>
      if item.isParentLink then
        nav.navigate(item.location)
      else if item.isDirectory then
        nav.navigate(item.location)
      else
        tasks.run { _ =>
          vfs.localPath(item.location) match
            case Some(local) if shells.supported =>
              shells.openDefault(local)
              None
            case _ =>
              Some(Message.of("notice.unsupportedRemoteOpen", "path" -> item.location.displayString))
        } {
          case Right(notice) => notice.foreach(workspace.postNotice)
          case Left(_) =>
            workspace.postNotice(Message.of("error.openFailed", "path" -> item.location.displayString))
        }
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
          interaction.chooseRoot(panel.panelId, current, available).foreach { chosen =>
            panel.activate()
            view.navigate(chosen)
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

  @Command("mark.toggleAndMeasure")
  def markToggleNoAdvance(markable: Markable): Unit =
    markable.toggleMark(advance = false)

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

  @Command("app.settings")
  def openSettings(workspace: Workspace): Unit =
    val settings = stateStore.state.settings.get
    val general  = settings.general.get
    val panels   = settings.panels.get
    val current = SettingsEdit(
      locale = general.locale.get,
      theme = general.theme.get,
      showHidden = panels.showHidden.get,
      foldersFirst = panels.foldersFirst.get,
      restoreSession = general.restoreSession.get
    )
    interaction.editSettings(current, Seq("de", "en")).foreach { edited =>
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
      }
      stateStore.scheduleSave()
      if refreshNeeded then
        workspace.panels.asSeq.foreach(_.tabs.asSeq.foreach(_.view.capability[Refreshable].foreach(_.refresh())))
    }

  @Command("app.quit")
  def quit(workspace: Workspace): Unit =
    workspace.requestQuit()

  @Command("terminal.open")
  def openTerminal(loc: HasLocation, workspace: Workspace): Unit =
    val location = loc.location.get
    tasks.run { _ =>
      vfs.localPath(location).filter(_ => terminals.supported) match
        case Some(dir) => terminals.openExternal(dir)
        case None      => throw VfsException(VfsError.Unsupported("terminal"))
    } {
      case Right(()) => ()
      case Left(error) => workspace.postNotice(error.toMessage)
    }

  @Command("file.properties")
  def showProperties(selection: HasSelection): Unit =
    selection.cursor.get.filterNot(_.isParentLink).foreach { item =>
      tasks.run(_ => vfs.localPath(item.location).exists(p => shells.supported && shells.showProperties(p))) {
        case Right(true)  => ()
        case Right(false) => showPortableProperties(item)
        case Left(error)  => interaction.showError(Message.of("dialog.error.title"), error.toMessage)
      }
    }

  private def showPortableProperties(item: Item): Unit =
    val locale = Locale.forLanguageTag(stateStore.state.settings.get.general.get.locale.get)
    val date = item.entry.modified.fold("–") { inst =>
      DateTimeFormatter
        .ofLocalizedDateTime(FormatStyle.SHORT)
        .withLocale(locale)
        .withZone(ZoneId.systemDefault())
        .format(inst)
    }
    val size = if item.isDirectory then "–" else item.entry.size.fold("–")(b => s"$b B")
    val flags = item.entry.attributes.flagsString(item.entry.kind)
    interaction.showInfo(
      Message.of("command.file.properties"),
      Message.of(
        "dialog.properties.details",
        "path"  -> item.location.displayString,
        "date"  -> date,
        "size"  -> size,
        "flags" -> (if flags.isEmpty then "–" else flags)
      )
    )

/** Declarations for Appendix A commands belonging to Phases 2–7 (§8.1, §16): requiring
  * [[MutableTransferCapability]] keeps them automatically disabled in Phase 1 while ensuring the
  * full keymap and message catalog remain consistent from Phase 1 onward.
  */
@Singleton
class PlannedPhaseCommands extends CommandSet:
  @Command("file.view")         def view(cap: MutableTransferCapability, sel: HasSelection): Unit = ()
  @Command("file.edit")         def edit(cap: MutableTransferCapability, sel: HasSelection): Unit = ()
  @Command("terminal.focus")    def focusTerminal(cap: MutableTransferCapability, loc: HasLocation): Unit = ()
  @Command("remote.connect")    def remoteConnect(cap: MutableTransferCapability): Unit = ()
  @Command("search.open")       def searchOpen(cap: MutableTransferCapability, loc: HasLocation): Unit = ()
