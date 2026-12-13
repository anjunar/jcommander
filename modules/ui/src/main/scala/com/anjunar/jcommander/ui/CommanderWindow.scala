package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.component.{AbstractComponent, AbstractCustomComponent}
import com.anjunar.scalaee.ui.context.Context
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, RuntimeMessage, i18n, i18nc}
import com.anjunar.scalaee.ui.javafx.fx.ownFx
import javafx.application.Platform
import javafx.beans.value.ObservableValue
import javafx.geometry.{Orientation, Pos}
import javafx.scene.{Node, Scene}
import javafx.scene.control.{ContentDisplay, TextInputControl}
import javafx.scene.input.{KeyEvent, MouseEvent}
import javafx.scene.layout.{Priority, Region}
import scala.annotation.tailrec

import com.anjunar.jcommander.core.{CommandRegistry, DisplayMode, HasDisplayMode, JobManager, Keymap, LicenseService, QuickSearchable, Sortable, Workspace}
import com.anjunar.jcommander.licensing.LicenseStatus
import com.anjunar.scalaee.ui.i18n.I18n.named
import com.anjunar.jcommander.domain.{Message, SortKey}
import com.anjunar.jcommander.spi.Interaction
import com.anjunar.jcommander.state.{LayoutNode, PanelLayout, SplitLayout, SplitOrientation, StateStore, WindowState}
import com.anjunar.jcommander.ui.CommanderIcons.{icon, keycap}
import com.anjunar.scalaee.ui.javafx.fx.FxBridgeScope.given
import com.anjunar.jcommander.ui.i18n.{Languages, Texts}
import com.anjunar.scalaee.ui.javafx.control.Action
import com.anjunar.scalaee.ui.javafx.control.ControlDsl.{contentDisplay, graphic}
import com.anjunar.scalaee.ui.javafx.control.button.Button.button
import com.anjunar.scalaee.ui.javafx.control.container.SplitPane.*
import com.anjunar.scalaee.ui.javafx.control.container.TabPane.*
import com.anjunar.scalaee.ui.javafx.control.input.Tooltip.tooltip
import com.anjunar.scalaee.ui.javafx.control.menu.Menu.menu
import com.anjunar.scalaee.ui.javafx.control.menu.MenuBar.menuBar
import com.anjunar.scalaee.ui.javafx.control.menu.MenuItem.{menuItem, shortcutHint}
import com.anjunar.scalaee.ui.javafx.control.menu.SeparatorMenuItem.separatorMenuItem
import com.anjunar.scalaee.ui.javafx.control.menu.CheckMenuItem.checkMenuItem
import com.anjunar.scalaee.ui.javafx.control.text.Label.label
import com.anjunar.scalaee.ui.dsl.DslLayer.render
import com.anjunar.scalaee.ui.javafx.dsl.EventDsl.{onAction, onFilter, onSceneKeyEventFilter, onSceneKeyFilter, sceneModifiers}
import com.anjunar.scalaee.ui.javafx.dsl.LayoutConstraintsDsl.{hgrow, stackAlignment, vgrow}
import com.anjunar.scalaee.ui.javafx.dsl.LayoutDsl.{alignment, orientation, spacing}
import com.anjunar.scalaee.ui.javafx.dsl.NodeDsl.{focusTraversable, id, pickOnBounds, visibleAndManaged}
import com.anjunar.scalaee.ui.javafx.dsl.PseudoClassDsl.pseudoClass
import com.anjunar.scalaee.ui.javafx.dsl.RegionDsl.{maxHeight, maxWidth, minHeight, minWidth}
import com.anjunar.scalaee.ui.javafx.dsl.StyleClassDsl.addClass
import com.anjunar.scalaee.ui.javafx.input.{KeyChord, KeyModifiers}
import com.anjunar.scalaee.ui.javafx.layout.HBox.hbox
import com.anjunar.scalaee.ui.javafx.layout.Region.region
import com.anjunar.scalaee.ui.javafx.layout.StackPane.stackPane
import com.anjunar.scalaee.ui.javafx.layout.VBox.vbox
import com.anjunar.scalaee.ui.javafx.stage.{SceneComponent, StageComponent}
import com.anjunar.scalaee.ui.javafx.stage.WindowHeader.{headerEnd, headerStart, windowHeader}
import com.anjunar.scalaee.ui.javafx.statement.DynamicComponentRenderer.dynamic
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty, computed}
import com.anjunar.scalaee.property.javafx.*

final case class CommanderServices(
    workspace: Workspace,
    store: StateStore,
    commands: CommandRegistry,
    keymap: Keymap,
    renderers: ViewRenderers,
    jobs: JobManager,
    interaction: Interaction,
    windows: CommanderWindows,
    license: LicenseService
):
  def action(id: String, showShortcut: Boolean = false)(using AbstractComponent, I18nRuntime): Action =
    val title = Texts.command(id).text
    val label =
      if showShortcut then
        val shortcut = keymap.primaryShortcut(id)
        computed {
          shortcut() match
            case Some(key) => s"${title()}    $key"
            case None      => title()
        }
      else title
    Action.enabled(label, commands.enabled(id).asObservableBoolean) {
      commands.execute(id)
    }

  /** Menu entries for commands, `"-"` separating groups. The shortcut stands right-aligned in the
    * menu's own column; the keymap keeps handling the key.
    */
  def commandItems(ids: String*)(using AbstractComponent, I18nRuntime): Unit =
    ids.foreach {
      case CommanderServices.Separator => separatorMenuItem()
      case id =>
        val hint = keymap.primaryShortcut(id).asObservable.map[String](_.fold("")(Texts.keyLabel))
        checked(id) match
          case Some(state) => checkMenuItem(action(id), state.asObservable) { item ?=> shortcutHint = hint }
          case None        => menuItem(action(id)) { item ?=> shortcutHint = hint }
    }

  /** The state a command switches, shown as a check mark next to it: the display and sort order of
    * the active list, and whether hidden files are shown.
    */
  private def checked(id: String): Option[ReadOnlyProperty[Boolean]] =
    def display(mode: String) = computed {
      workspace.activeView().flatMap(_.capability[HasDisplayMode]).exists(_.display() == mode)
    }
    id match
      case "view.full"         => Some(display(DisplayMode.Full))
      case "view.brief"        => Some(display(DisplayMode.Brief))
      case "view.thumbnails"   => Some(display(DisplayMode.Thumbnails))
      case "view.toggleHidden" => Some(store.state.settings.get.panels.get.showHidden)
      case s"sort.$key" =>
        SortKey.fromId(key).map { sortKey =>
          computed { workspace.activeView().flatMap(_.capability[Sortable]).exists(_.sort().key == sortKey) }
        }
      case _ => None

object CommanderServices:
  /** Separates groups in [[CommanderServices.commandItems]]. */
  val Separator = "-"

  /** Context menu of entries in the list, brief and thumbnail displays. */
  val EntryContextMenu: Seq[String] = Seq(
    "entry.open", "file.view", "file.edit", Separator,
    "file.rename", "file.copy", "file.move", Separator,
    "clipboard.copy", "clipboard.cut", "clipboard.paste", Separator,
    "file.trash", Separator,
    "file.properties", "file.contextMenu", "view.refresh"
  )

/** Theme facts that JavaFX needs outside CSS, and the stylesheets every JCommander window uses. */
object CommanderTheme:
  /** `-jc-canvas` of commander.css / commander-light.css. */
  def canvas(light: Boolean): javafx.scene.paint.Color =
    javafx.scene.paint.Color.web(if light then "#eef0f4" else "#101114")

  /** Code fonts in order of preference; JavaFX CSS takes a single family, and its logical
    * "Monospaced" is Courier New on Windows.
    */
  val CodeFonts: Seq[String] =
    Seq("Cascadia Mono", "JetBrains Mono", "Consolas", "SF Mono", "Menlo", "DejaVu Sans Mono",
      "Liberation Mono", "Noto Sans Mono", "Ubuntu Mono")

  /** The first installed code font; "Monospaced" only when none is. */
  def codeFamily(installed: Set[String]): String = CodeFonts.find(installed).getOrElse("Monospaced")

  /** commander.css with "Monospaced" replaced by the installed code font, as a data URI. */
  private lazy val baseStylesheet: String =
    import scala.jdk.CollectionConverters.*
    val family = codeFamily(javafx.scene.text.Font.getFamilies.asScala.toSet)
    val source = classOf[CommanderWindow].getResourceAsStream("commander.css")
    val css =
      try new String(source.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
      finally source.close()
    val themed = css.replace("\"Monospaced\"", "\"" + family + "\"")
    "data:text/css;base64," + java.util.Base64.getEncoder.encodeToString(themed.getBytes(java.nio.charset.StandardCharsets.UTF_8))

  def isLight(scene: Scene | Null): Boolean =
    scene != null && scene.getStylesheets.stream().anyMatch(_.endsWith("commander-light.css"))

  /** Whether the theme setting ("system", "light", "dark") currently means the light theme. */
  def lightness(theme: ObservableValue[String]): ObservableValue[java.lang.Boolean] =
    val scheme = Platform.getPreferences.colorSchemeProperty()
    theme.flatMap { value =>
      if value == "system" then scheme.map[java.lang.Boolean](_ != javafx.application.ColorScheme.DARK)
      else new javafx.beans.property.ReadOnlyBooleanWrapper(value == "light").getReadOnlyProperty.map[java.lang.Boolean](b => b)
    }

  /** Gives the scene of `scope` the stylesheets and fill of the theme setting ("system", "light",
    * "dark"); "system" follows the colour scheme of the operating system.
    */
  def follow(theme: ObservableValue[String])(using scope: AbstractComponent): Unit =
    SceneComponent.enclosing(scope).foreach { sceneComponent =>
      given SceneComponent = sceneComponent
      val base   = baseStylesheet
      val light  = classOf[CommanderWindow].getResource("commander-light.css").toExternalForm
      val isLight = lightness(theme)
      SceneComponent.stylesheets = isLight.map[Seq[String]](lightNow => if lightNow then Seq(base, light) else Seq(base))
      // The system window buttons pick their colours from the scene fill (-jc-canvas of the theme).
      sceneComponent.ownFx(isLight.subscribe(lightNow => SceneComponent.fill = canvas(lightNow)))
    }

private object CommanderContext:
  val services = Context.create[CommanderServices]("JCommander services")
  val language = Context.create[I18nRuntime]("JCommander language")

/** A commander window (§7.1). The primary window ends the application when it closes and opens the
  * further windows of the session (`window.new`, `tab.detach`); a further window only leaves the session.
  */
final class CommanderWindow(state: WindowState, services: CommanderServices, primary: Boolean = true)
    extends AbstractCustomComponent:
  import services.{commands, keymap, store, workspace}

  /** Modifier layer latched by clicking a chip in the command bar; held keys add to it. */
  private val latched = Property(KeyModifiers.None)
  private val further = scala.collection.mutable.Map.empty[WindowState, StageComponent]

  override def compose(): Unit =
    val general = store.state.settings.get.general.get
    // The runtime of the tree's environment, set to the saved language (Scala EE UI 9.1).
    given I18nRuntime = environment.i18n
    environment.i18n.setLocale(Languages.localeFor(general.locale.get))
    given AbstractComponent = this
    CommanderContext.services.provide(services)
    CommanderContext.language.provide(summon[I18nRuntime])
    val language = summon[I18nRuntime]
    this.ownFx(general.locale.asObservable.subscribe(code => language.setLocale(Languages.localeFor(code))))
    val registration = services.windows.register(this)
    this.ownFx(() => registration.close())
    StageComponent.onWindowFocus(focused => if focused then services.windows.focus(this))

    val sceneComponent = SceneComponent.enclosing(this).get
    restoreGeometry(sceneComponent.parent.collect { case parent: StageComponent => parent }.get)
    if primary then
      StageComponent.onWindowCloseRequest(() => confirmQuit())
      val quit = workspace.onQuitRequested(() => if confirmQuit() then Platform.exit())
      this.ownFx(() => quit.close())
      this.ownFx(workspace.windows.asObservableList.subscribe(() => syncFurtherWindows()))
      syncFurtherWindows()
    CommanderTheme.follow(general.theme.asObservable)

    render(this) {
      vbox { root ?=>
        id = "commander"
        val held = Property(KeyModifiers.None)
        held.follow(sceneModifiers(using root))
        val modifiers = computed {
          val pressed = held()
          val sticky  = latched()
          KeyModifiers(
            ctrl = pressed.ctrl || sticky.ctrl,
            alt = pressed.alt || sticky.alt,
            shift = pressed.shift || sticky.shift,
            meta = pressed.meta || sticky.meta
          )
        }
        onSceneKeyFilter(handleShortcut)
        onSceneKeyEventFilter(KeyEvent.KEY_TYPED)(handleTyping)
        // The header replaces the native title bar and therefore spans the full window width.
        header()
        vbox {
          addClass("commander-body")
          vgrow = Priority.ALWAYS
          vbox {
            vgrow = Priority.ALWAYS
            renderLayout(state.layout.asObservable)
          }
          // A blank line keeps the status line its height while there is no notice.
          val status = computed {
            workspace.notice() match
              case Some(message) => Texts.of(message).text()
              case None          => " "
          }
          label(status) { id = "status-line" }
          JobPanel.render(services.jobs)
          commandBar(modifiers)
        }
      }
    }

  /** Window header (design "Kopfzeile"): menus at the start, file search at the end. The OS layout
    * puts the system buttons left (macOS) or right (Windows, Linux) of these sections.
    */
  private def header()(using AbstractComponent, I18nRuntime): Unit =
    windowHeader() {
      addClass("app-header")
      headerStart {
        menuBar {
          commandMenu(i18n"File", "entry.open", "file.view", "file.edit", "-", "edit.undo", "-", "file.rename", "file.multiRename", "file.copy",
            "file.copyAs", "file.move", "file.makeDirectory", "file.newFile", "-", "clipboard.copy", "clipboard.cut",
            "clipboard.paste", "-", "file.trash", "file.delete", "-", "archive.pack", "archive.unpack", "-",
            "file.properties", "file.contextMenu", "-", "app.settings", "app.license", "app.quit")
          commandMenu(i18n"Mark", "mark.toggle", "mark.invert", "mark.all", "-", "mark.byPattern", "mark.unmarkByPattern", "-", "compare.mark")
          commandMenu(i18n"Navigate", "nav.back", "nav.forward", "nav.parent", "nav.root", "view.refresh", "-", "panel.roots.left",
            "panel.roots.right", "favorites.show", "remote.connect", "-", "terminal.open", "terminal.focus",
            "terminal.external")
          commandMenu(i18nc"View"("menu"), "view.full", "view.brief", "view.thumbnails", "-", "view.tree",
            "view.quickView", "view.info", "jobs.show", "-", "view.toggleHidden", "-", "sort.name", "sort.extension",
            "sort.date", "sort.size")
          commandMenu(i18n"Tools", "app.commandPalette", "-", "compare.sync", "compare.mark", "file.compare", "-", "file.checksum",
            "file.verifyChecksums", "-", "tool.run", "tool.configure")
          commandMenu(i18n"Window", "tab.new", "tab.close", "tab.detach", "-", "window.new", "panel.swap",
            "layout.splitHorizontal", "layout.splitVertical", "panel.close")
        }
      }
      headerEnd {
        trialChip()
        searchButton()
      }
    }

  /** During the trial the days left, opening the license dialog (§18); gone once licensed. */
  private def trialChip()(using AbstractComponent, I18nRuntime): Unit =
    val status = services.license.status
    val days = computed {
      status() match
        case LicenseStatus.Trial(left, _) => Some(left)
        case _                            => None
    }
    val title = computed {
      days() match
        case Some(left) => i18n"Trial version: ${named("days", left)} days left".text()
        case None       => ""
    }
    button(Action(title) { commands.execute("app.license") }) { chip ?=>
      addClass("trial-chip")
      focusTraversable = false
      minWidth = Region.USE_PREF_SIZE
      visibleAndManaged = computed { days().isDefined }.asObservable
      ()
    }

  private def searchButton()(using AbstractComponent, I18nRuntime): Unit =
    button(services.action("search.open")) { search ?=>
      addClass("search-button")
      focusTraversable = false
      contentDisplay = ContentDisplay.GRAPHIC_ONLY
      graphic {
        hbox {
          spacing = 7.0
          alignment = Pos.CENTER_LEFT
          icon(CommanderIcons.search)()
          label(Texts.command("search.open"))()
          keycap(keymap.primaryShortcut("search.open").asObservable.map(_.fold("")(Texts.keyLabel)))
        }
      }
      ()
    }

  /** F1 to F10 projected from the keymap for the current modifier layer (§8.3). */
  private def commandBar(modifiers: ReadOnlyProperty[KeyModifiers])(using AbstractComponent, I18nRuntime): Unit =
    hbox {
      id = "command-bar"
      hbox {
        addClass("modifier-chips")
        modifierChip(i18n"Shift", KeyModifiers.Shift, _.shift, modifiers)
        modifierChip(i18n"Alt", KeyModifiers.Alt, _.alt, modifiers)
        modifierChip(i18n"Ctrl", KeyModifiers.Ctrl, _.ctrl, modifiers)
      }
      (1 to 10).foreach { slot =>
        val bound = computed {
          val keys = modifiers()
          keymap.functionBarSlot(keys.ctrl, keys.alt, keys.shift, keys.meta, slot)()
        }
        val active = computed { bound().exists(command => commands.enabled(command)()) }
        val title = computed {
          store.state.settings().tools() // a renamed tool renames its button
          bound() match
            case Some(command) => commands.dynamicTitle(command).getOrElse(Texts.bar(command).text())
            case None          => ""
        }
        val run = Action.enabled(title, active.asObservableBoolean) {
          bound.get.foreach(commands.execute)
          latched.set(KeyModifiers.None)
        }
        button(run) { control ?=>
          graphic { keycap(s"F$slot") }
          maxWidth = Double.MaxValue
          minWidth = 0.0
          focusTraversable = false
          hgrow = Priority.ALWAYS
        }
      }
    }

  private def modifierChip(
      title: RuntimeMessage,
      layer: KeyModifiers,
      isOn: KeyModifiers => Boolean,
      modifiers: ReadOnlyProperty[KeyModifiers]
  )(using AbstractComponent, I18nRuntime): Unit =
    button(title) {
      addClass("modifier-chip")
      focusTraversable = false
      minWidth = Region.USE_PREF_SIZE
      pseudoClass("on", modifiers.asObservable.map[Boolean](value => isOn(value)))
      onAction { _ => latched.set(if latched.get == layer then KeyModifiers.None else layer) }
      ()
    }

  private def commandMenu(title: RuntimeMessage, ids: String*)(using AbstractComponent, I18nRuntime): Unit =
    menu(title) {
      services.commandItems(ids*)
    }


  private def confirmQuit(): Boolean =
    if !services.jobs.active.get then true
    else if services.interaction.confirm(Message.of("command.app.quit"), Message.of("jobs.quit")) then
      services.jobs.cancelAll()
      true
    else false

  private def restoreGeometry(stageComponent: StageComponent)(using AbstractComponent): Unit =
    val stage = stageComponent.stage
    val bounds = state.bounds.get
    stage.setMinWidth(600)
    stage.setMinHeight(390)
    val x = bounds.x.asFxDoubleProperty
    val y = bounds.y.asFxDoubleProperty
    val width = bounds.width.asFxDoubleProperty
    val height = bounds.height.asFxDoubleProperty
    val maximized = bounds.maximized.asFxBooleanProperty
    StageComponent.bindStageX(x)(using stageComponent)
    StageComponent.bindStageY(y)(using stageComponent)
    StageComponent.bindStageWidth(width)(using stageComponent)
    StageComponent.bindStageHeight(height)(using stageComponent)
    StageComponent.bindStageMaximized(maximized)(using stageComponent)
    Seq(x, y, width, height).foreach { metric =>
      this.ownFx(metric.subscribe((_, _) => store.scheduleSave()))
    }
    this.ownFx(maximized.subscribe((_, _) => store.scheduleSave()))

  private def keyContexts(event: KeyEvent): Seq[String] =
    event.getTarget match
      case _: TextInputControl => Seq("textInput", "global")
      // The embedded terminal gets every key except its own few bindings (§11).
      case node: Node if node.getStyleClass.contains("terminal") => Seq("terminal")
      case node: Node if inPanel(node) =>
        workspace.activeView.get.toSeq.map(view => s"view:${view.kind.value}") ++ Seq("panel", "global")
      case _ => Seq("global")

  @tailrec private def inPanel(node: Node | Null): Boolean =
    if node == null then false
    else if node.getStyleClass.contains("file-panel") then true
    else inPanel(node.getParent)

  private def invokeKey(key: String, contexts: Seq[String]): Boolean =
    keymap.resolve(key, contexts).exists(commands.execute)

  /** Set while a key the keymap handled is down: the character it types (Num * after "*", Num + …)
    * must neither run the command a second time nor land in the quick search. Set before the
    * command runs, since a dialog it opens lets the character arrive meanwhile.
    */
  private var swallowTyped = false

  private def handleShortcut(event: KeyEvent): Unit =
    val command = KeyChord.fromEvent(event).flatMap(chord => keymap.resolve(chord.format, keyContexts(event)))
    swallowTyped = command.isDefined
    if command.exists(commands.execute) then event.consume()
    else swallowTyped = false

  private def handleTyping(event: KeyEvent): Unit =
    val contexts = keyContexts(event)
    val text = event.getCharacter
    if swallowTyped then
      swallowTyped = false
      event.consume()
    else if contexts.contains("panel") && !event.isControlDown && !event.isAltDown && !event.isMetaDown &&
        text.nonEmpty && !text.exists(c => c.isControl || c.isWhitespace)
    then
      if !(text == "*" && invokeKey(text, contexts)) then
        workspace.activeView.get.flatMap(_.capability[QuickSearchable]).foreach(_.quickSearch(text))
      event.consume()

  /** Opens a window for every further window state of the session and closes those that left it. */
  private def syncFurtherWindows()(using AbstractComponent): Unit =
    val wanted = workspace.windows.snapshot.filterNot(_ eq state)
    further.keys.filterNot(key => wanted.exists(_ eq key)).toVector.foreach { gone =>
      further.remove(gone).foreach(stage => if !stage.isDisposed then StageComponent.closeWindow()(using stage))
    }
    wanted.filterNot(further.contains).foreach { window =>
      val bounds = window.bounds.get
      val stage = com.anjunar.scalaee.ui.javafx.component.FxRuntime.openStage(
        "JCommander",
        bounds.width.get,
        bounds.height.get,
        stageStyle = com.anjunar.scalaee.ui.javafx.stage.WindowHeaderBar.stageStyle
      ) {
        com.anjunar.scalaee.ui.dsl.DslLayer.child(new CommanderWindow(window, services, primary = false))(())
      }
      further.put(window, stage)
    }

  override protected def onDispose(): Unit =
    if primary then
      try store.queueFinalSave()
      finally workspace.close()
    else if workspace.windows.snapshot.exists(_ eq state) then workspace.closeWindow(state)

private def renderLayout(source: javafx.beans.value.ObservableValue[LayoutNode])(using AbstractComponent): Unit =
  dynamic(source.map[AbstractComponent] {
    case panel: PanelLayout => new CommanderPanel(panel)
    case split: SplitLayout => new CommanderSplit(split)
  })

private final class CommanderSplit(state: SplitLayout) extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    val store = CommanderContext.services.inject.get.store
    this.ownFx(state.ratio.asObservable.subscribe((_, _) => store.scheduleSave()))
    render(this) {
      splitPane {
        addClass("layout-split")
        orientation =
          if state.orientation.get == SplitOrientation.Horizontal then Orientation.HORIZONTAL
          else Orientation.VERTICAL
        vgrow = Priority.ALWAYS
        renderLayout(state.first.asObservable)
        renderLayout(state.second.asObservable)
        bindDividerPosition(state.ratio.asFxDoubleProperty)
      }
    }

private final class CommanderPanel(state: PanelLayout) extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    given CommanderServices = CommanderContext.services.inject.get
    given I18nRuntime = CommanderContext.language.inject.get
    val services = summon[CommanderServices]
    val panel = services.workspace.panelFor(state)
    val tabsModel = panel.tabs.asObservableList
    val selection = panel.activeIndex.asFxIntegerProperty
    this.ownFx(selection.subscribe((_, _) => services.store.scheduleSave()))
    render(this) {
      vbox {
        addClass("file-panel")
        minWidth = 135.0
        minHeight = 120.0
        // Alone in a window (a tab moved out of a panel) the panel fills it like a split would.
        vgrow = Priority.ALWAYS
        pseudoClass("active", panel.isActive.asObservable)
        onFilter(MouseEvent.MOUSE_PRESSED) { event =>
          panel.activate()
          // The side buttons of a mouse go back and forward like in a browser.
          val history = event.getButton match
            case javafx.scene.input.MouseButton.BACK    => Some("nav.back")
            case javafx.scene.input.MouseButton.FORWARD => Some("nav.forward")
            case _                                      => None
          history.foreach { id =>
            services.commands.execute(id)
            event.consume()
          }
        }
        stackPane {
          addClass("panel-frame")
          vgrow = Priority.ALWAYS
          tabPane(tabsModel, RenderMode.Lazy) {
            addClass("panel-tabs")
            bindSelectedTabIndex(selection)
            onTabReorder(panel.moveTab)
          } { tab => (entry, tabsPane) ?=>
            val title = computed(Texts.of(tab.view.caption()).text())
            tabItem(title) {
              tabClosable = tab.closable.asObservableBoolean
              onTabClose(() => panel.closeTab(tab))
              tabContent {
                services.renderers.forKind(tab.view.kind).render(tab.view, panel)
              }
            }
          }
          // Sits over the right end of the tab strip: target marker and "new tab".
          hbox {
            addClass("tab-tools")
            pickOnBounds = false
            maxWidth = Region.USE_PREF_SIZE
            maxHeight = Region.USE_PREF_SIZE
            alignment = Pos.CENTER_RIGHT
            stackAlignment = Pos.TOP_RIGHT
            label(i18n"Target") {
              addClass("target-chip")
              graphic { icon(CommanderIcons.target)() }
              visibleAndManaged = computed { services.workspace.targetPanel().exists(_ eq panel) }.asObservable
            }
            button(Action(Texts.command("tab.new")) {
              panel.activate()
              panel.newTab()
            }) { add ?=>
              addClass("new-tab-button")
              focusTraversable = false
              contentDisplay = ContentDisplay.GRAPHIC_ONLY
              graphic { icon(CommanderIcons.plus)() }
              tooltip(Texts.command("tab.new"))()
              ()
            }
          }
        }
      }
    }
