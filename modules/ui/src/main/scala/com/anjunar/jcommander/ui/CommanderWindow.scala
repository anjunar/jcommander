package com.anjunar.jcommander.ui

import javafx.application.Platform
import javafx.css.PseudoClass
import javafx.geometry.{Orientation, Pos}
import javafx.scene.{Node, Scene}
import javafx.scene.control.{ContentDisplay, TextInputControl}
import javafx.scene.input.{KeyEvent, MouseEvent}
import javafx.scene.layout.{Priority, Region}
import javafx.stage.WindowEvent
import scala.annotation.tailrec

import com.anjunar.jcommander.core.{CommandRegistry, JobManager, Keymap, QuickSearchable, Workspace}
import com.anjunar.jcommander.domain.Message
import com.anjunar.jcommander.spi.Interaction
import com.anjunar.jcommander.state.{LayoutNode, PanelLayout, SplitLayout, SplitOrientation, StateStore, WindowState}
import com.anjunar.jcommander.ui.bridge.ComponentBridge.given
import com.anjunar.jcommander.ui.i18n.Catalog
import com.anjunar.scala.jfx.control.Action
import com.anjunar.scala.jfx.control.button.Button.button
import com.anjunar.scala.jfx.control.container.SplitPane.*
import com.anjunar.scala.jfx.control.container.TabPane.*
import com.anjunar.scala.jfx.control.input.Tooltip.tooltip
import com.anjunar.scala.jfx.control.menu.Menu.menu
import com.anjunar.scala.jfx.control.menu.MenuBar.menuBar
import com.anjunar.scala.jfx.control.menu.MenuItem.menuItem
import com.anjunar.scala.jfx.control.text.Label.label
import com.anjunar.scala.jfx.core.component.{AbstractComponent, AbstractCustomComponent}
import com.anjunar.scala.jfx.core.di.Context
import com.anjunar.scala.jfx.core.dsl.DslLayer.render
import com.anjunar.scala.jfx.core.dsl.EventDsl.{onAction, onSceneKeyEventFilter, onSceneKeyFilter, sceneModifiers}
import com.anjunar.scala.jfx.core.dsl.LayoutConstraintsDsl.{hgrow_=, vgrow_=}
import com.anjunar.scala.jfx.core.i18n.I18nRuntime
import com.anjunar.scala.jfx.core.input.{KeyChord, KeyModifiers}
import com.anjunar.scala.jfx.core.layout.HBox.hbox
import com.anjunar.scala.jfx.core.layout.Region.region
import com.anjunar.scala.jfx.core.layout.StackPane.stackPane
import com.anjunar.scala.jfx.core.layout.VBox.vbox
import com.anjunar.scala.jfx.core.stage.{SceneComponent, StageComponent}
import com.anjunar.scala.jfx.core.stage.WindowHeader.{headerEnd, headerStart, windowHeader}
import com.anjunar.scala.jfx.core.statement.DynamicComponentRenderer.dynamic
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty, computed}
import com.anjunar.scalaee.property.javafx.*

final case class CommanderServices(
    workspace: Workspace,
    store: StateStore,
    commands: CommandRegistry,
    keymap: Keymap,
    renderers: ViewRenderers,
    jobs: JobManager,
    interaction: Interaction
):
  def action(id: String, showShortcut: Boolean = false)(using AbstractComponent, I18nRuntime): Action =
    val title = Catalog.text(s"command.$id")
    val label =
      if showShortcut then
        keymap.primaryShortcut(id).asObservable.flatMap {
          case Some(key) => title.map(name => s"$name    $key")
          case None      => title
        }
      else title
    Action.enabled(label, commands.enabled(id).asObservableBoolean) {
      commands.execute(id)
    }

/** Theme facts that JavaFX needs outside CSS. */
private[ui] object CommanderTheme:
  /** `-jc-canvas` of commander.css / commander-light.css. */
  def canvas(light: Boolean): javafx.scene.paint.Color =
    javafx.scene.paint.Color.web(if light then "#eef0f4" else "#101114")

  def isLight(scene: Scene | Null): Boolean =
    scene != null && scene.getStylesheets.stream().anyMatch(_.endsWith("commander-light.css"))

private object CommanderContext:
  val services = Context.create[CommanderServices]("JCommander services")
  val language = Context.create[I18nRuntime]("JCommander language")

final class CommanderWindow(state: WindowState, services: CommanderServices) extends AbstractCustomComponent:
  import services.{commands, keymap, store, workspace}

  /** Modifier layer latched by clicking a chip in the command bar; held keys add to it. */
  private val latched = Property(KeyModifiers.None)

  override def compose(): Unit =
    val general = store.state.settings.get.general.get
    given I18nRuntime = Catalog.createRuntime(Some(general.locale.get))
    given AbstractComponent = this
    CommanderContext.services.provide(services)
    CommanderContext.language.provide(summon[I18nRuntime])
    val language = summon[I18nRuntime]
    addSubscription(general.locale.asObservable.subscribe(code => language.setLocale(Catalog.localeForCode(code))))

    val sceneComponent = SceneComponent.enclosing(this).get
    val scene = sceneComponent.scene
    restoreGeometry(sceneComponent.parent.collect { case parent: StageComponent => parent }.get)
    val stage = scene.getWindow
    val closeRequest: javafx.event.EventHandler[WindowEvent] = event =>
      if !confirmQuit() then event.consume()
    stage.addEventFilter(WindowEvent.WINDOW_CLOSE_REQUEST, closeRequest)
    addSubscription(() => stage.removeEventFilter(WindowEvent.WINDOW_CLOSE_REQUEST, closeRequest))
    val quit = workspace.onQuitRequested(() => if confirmQuit() then Platform.exit())
    addSubscription(() => quit.close())
    addSubscription(general.theme.asObservable.subscribe(theme => applyTheme(scene, theme)))

    render(this) {
      vbox { root ?=>
        root.node.setId("commander")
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
        vbox { body ?=>
          body.node.getStyleClass.add("commander-body")
          vgrow_=(Priority.ALWAYS)
          vbox { layout ?=>
            vgrow_=(Priority.ALWAYS)
            renderLayout(state.layout.asObservable)
          }
          val status = workspace.notice.asObservable.flatMap {
            case Some(message) => language.text(Catalog.toRuntimeMessage(message))
            case None          => language.text(Catalog.toRuntimeMessage("status.empty"))
          }
          label(status) { line ?=> line.node.setId("status-line") }
          JobPanel.render(services.jobs)
          commandBar(modifiers)
        }
      }
    }

  /** Window header (design "Kopfzeile"): menus at the start, file search at the end. The OS layout
    * puts the system buttons left (macOS) or right (Windows, Linux) of these sections.
    */
  private def header()(using AbstractComponent, I18nRuntime): Unit =
    windowHeader() { header ?=>
      header.node.getStyleClass.add("app-header")
      headerStart {
        menuBar {
          commandMenu("menu.file", "entry.open", "file.rename", "file.copy", "file.copyAs", "file.move",
            "file.makeDirectory", "file.newFile", "clipboard.copy", "clipboard.cut", "clipboard.paste",
            "file.trash", "file.delete", "file.properties", "app.settings", "app.quit")
          commandMenu("menu.mark", "mark.toggle", "mark.invert", "mark.all")
          commandMenu("menu.navigate", "nav.parent", "nav.root", "view.refresh", "panel.roots.left",
            "panel.roots.right", "favorites.show", "terminal.open")
          commandMenu("menu.view", "view.toggleHidden", "sort.name", "sort.extension", "sort.date", "sort.size",
            "tab.new", "tab.close", "panel.swap", "layout.splitHorizontal", "layout.splitVertical", "panel.close")
        }
      }
      headerEnd { searchButton() }
    }

  private def searchButton()(using AbstractComponent, I18nRuntime): Unit =
      button(services.action("search.open")) { search ?=>
        search.node.getStyleClass.add("search-button")
        search.node.setFocusTraversable(false)
        val caption = new javafx.scene.control.Label
        caption.textProperty().bind(Catalog.text("command.search.open"))
        val shortcut = CommanderIcons.keycap("")
        shortcut.textProperty().bind(keymap.primaryShortcut("search.open").asObservable.map(_.getOrElse("")))
        search.addSubscription { () =>
          caption.textProperty().unbind()
          shortcut.textProperty().unbind()
        }
        val content = new javafx.scene.layout.HBox(7, CommanderIcons.search, caption, shortcut)
        content.setAlignment(Pos.CENTER_LEFT)
        search.node.setGraphic(content)
        search.node.setContentDisplay(ContentDisplay.GRAPHIC_ONLY)
      }

  /** F1 to F10 projected from the keymap for the current modifier layer (§8.3). */
  private def commandBar(modifiers: ReadOnlyProperty[KeyModifiers])(using AbstractComponent, I18nRuntime): Unit =
    hbox { bar ?=>
      bar.node.setId("command-bar")
      hbox { chips ?=>
        chips.node.getStyleClass.add("modifier-chips")
        modifierChip("keys.shift", KeyModifiers.Shift, _.shift, modifiers)
        modifierChip("keys.alt", KeyModifiers.Alt, _.alt, modifiers)
        modifierChip("keys.ctrl", KeyModifiers.Ctrl, _.ctrl, modifiers)
      }
      (1 to 10).foreach { slot =>
        val id = computed {
          val keys = modifiers()
          keymap.functionBarSlot(keys.ctrl, keys.alt, keys.shift, keys.meta, slot)()
        }
        val active = computed { id().exists(command => commands.enabled(command)()) }
        val title = id.asObservable.flatMap {
          case Some(command) => Catalog.barText(command)
          case None          => Catalog.text("status.empty").map(_ => "")
        }
        val run = Action.enabled(title, active.asObservableBoolean) {
          id.get.foreach(commands.execute)
          latched.set(KeyModifiers.None)
        }
        button(run) { control ?=>
          control.node.setGraphic(CommanderIcons.keycap(s"F$slot"))
          control.node.setMaxWidth(Double.MaxValue)
          control.node.setMinWidth(0)
          control.node.setFocusTraversable(false)
          hgrow_=(Priority.ALWAYS)
        }
      }
    }

  private def modifierChip(
      key: String,
      layer: KeyModifiers,
      isOn: KeyModifiers => Boolean,
      modifiers: ReadOnlyProperty[KeyModifiers]
  )(using AbstractComponent, I18nRuntime): Unit =
    button(Catalog.text(key)) { chip ?=>
      chip.node.getStyleClass.add("modifier-chip")
      chip.node.setFocusTraversable(false)
      chip.node.setMinWidth(Region.USE_PREF_SIZE)
      val on = PseudoClass.getPseudoClass("on")
      chip.addSubscription(modifiers.asObservable.subscribe(value => chip.node.pseudoClassStateChanged(on, isOn(value))))
      onAction { _ => latched.set(if latched.get == layer then KeyModifiers.None else layer) }
      ()
    }

  private def commandMenu(key: String, ids: String*)(using AbstractComponent, I18nRuntime): Unit =
    menu(Catalog.text(key)) {
      ids.foreach(id => menuItem(services.action(id, showShortcut = true)))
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
      addSubscription(metric.subscribe((_, _) => store.scheduleSave()))
    }
    addSubscription(maximized.subscribe((_, _) => store.scheduleSave()))

  private def applyTheme(scene: Scene, theme: String): Unit =
    val base = getClass.getResource("commander.css").toExternalForm
    val light = getClass.getResource("commander-light.css").toExternalForm
    def update(systemDark: Boolean): Unit =
      val isLight = theme == "light" || (theme == "system" && !systemDark)
      if isLight then scene.getStylesheets.setAll(base, light)
      else scene.getStylesheets.setAll(base)
      // The system window buttons pick their colours from the scene fill (-jc-canvas of the theme).
      scene.setFill(CommanderTheme.canvas(isLight))
    themeListener.unsubscribe()
    themeListener =
      if theme == "system" then
        Platform.getPreferences.colorSchemeProperty().subscribe(scheme =>
          update(scheme == javafx.application.ColorScheme.DARK)
        )
      else
        update(false)
        javafx.util.Subscription.EMPTY

  private var themeListener = javafx.util.Subscription.EMPTY

  private def keyContexts(event: KeyEvent): Seq[String] =
    event.getTarget match
      case _: TextInputControl => Seq("textInput", "global")
      case node: Node if inPanel(node) =>
        workspace.activeView.get.toSeq.map(view => s"view:${view.kind.value}") ++ Seq("panel", "global")
      case _ => Seq("global")

  @tailrec private def inPanel(node: Node | Null): Boolean =
    if node == null then false
    else if node.getStyleClass.contains("file-panel") then true
    else inPanel(node.getParent)

  private def invokeKey(key: String, contexts: Seq[String]): Boolean =
    keymap.resolve(key, contexts).exists(commands.execute)

  private def handleShortcut(event: KeyEvent): Unit =
    val handled = KeyChord.fromEvent(event).exists(chord => invokeKey(chord.format, keyContexts(event)))
    if handled then event.consume()

  private def handleTyping(event: KeyEvent): Unit =
    val contexts = keyContexts(event)
    val text = event.getCharacter
    if contexts.contains("panel") && !event.isControlDown && !event.isAltDown && !event.isMetaDown &&
        text.nonEmpty && !text.exists(c => c.isControl || c.isWhitespace)
    then
      if !(text == "*" && invokeKey(text, contexts)) then
        workspace.activeView.get.flatMap(_.capability[QuickSearchable]).foreach(_.quickSearch(text))
      event.consume()

  override protected def onDispose(): Unit =
    themeListener.unsubscribe()
    try store.queueFinalSave()
    finally workspace.close()

private def renderLayout(source: javafx.beans.value.ObservableValue[LayoutNode])(using AbstractComponent): Unit =
  dynamic(source.map[AbstractComponent] {
    case panel: PanelLayout => new CommanderPanel(panel)
    case split: SplitLayout => new CommanderSplit(split)
  })

private final class CommanderSplit(state: SplitLayout) extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    val store = CommanderContext.services.inject.get.store
    addSubscription(state.ratio.asObservable.subscribe((_, _) => store.scheduleSave()))
    render(this) {
      splitPane { split ?=>
        split.node.getStyleClass.add("layout-split")
        split.node.setOrientation(
          if state.orientation.get == SplitOrientation.Horizontal then Orientation.HORIZONTAL
          else Orientation.VERTICAL
        )
        vgrow_=(Priority.ALWAYS)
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
    addSubscription(selection.subscribe((_, _) => services.store.scheduleSave()))
    render(this) {
      vbox { owner ?=>
        val container = owner.node
        container.getStyleClass.add("file-panel")
        container.setMinWidth(135)
        container.setMinHeight(120)
        val active = PseudoClass.getPseudoClass("active")
        owner.addSubscription(panel.isActive.asObservable.subscribe(value => container.pseudoClassStateChanged(active, value)))
        val activate: javafx.event.EventHandler[MouseEvent] = _ => panel.activate()
        container.addEventFilter(MouseEvent.MOUSE_PRESSED, activate)
        owner.addSubscription(() => container.removeEventFilter(MouseEvent.MOUSE_PRESSED, activate))
        stackPane { frame ?=>
          frame.node.getStyleClass.add("panel-frame")
          vgrow_=(Priority.ALWAYS)
          tabPane(tabsModel, RenderMode.Lazy) { tabsPane ?=>
            tabsPane.node.getStyleClass.add("panel-tabs")
            bindSelectedTabIndex(selection)
            onTabReorder(panel.moveTab)
          } { tab => (entry, tabsPane) ?=>
            val title = tab.view.title.asObservable
            tabItem(title) { tabComponent ?=>
              tabClosable_=(tab.closable.asObservableBoolean)
              onTabClose(() => panel.closeTab(tab))
              tabContent {
                services.renderers.forKind(tab.view.kind).render(tab.view, panel)
              }
            }
          }
          // Sits over the right end of the tab strip: target marker and "new tab".
          hbox { tools ?=>
            val node = tools.node
            node.getStyleClass.add("tab-tools")
            node.setPickOnBounds(false)
            node.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE)
            node.setAlignment(Pos.CENTER_RIGHT)
            javafx.scene.layout.StackPane.setAlignment(node, Pos.TOP_RIGHT)
            label(Catalog.text("panel.target")) { chip ?=>
              chip.node.getStyleClass.add("target-chip")
              chip.node.setGraphic(CommanderIcons.target)
              val isTarget = computed { services.workspace.targetPanel().exists(_ eq panel) }
              chip.addSubscription(isTarget.asObservable.subscribe { shown =>
                chip.node.setVisible(shown)
                chip.node.setManaged(shown)
              })
            }
            button(Action(Catalog.text("command.tab.new")) {
              panel.activate()
              panel.newTab()
            }) { add ?=>
              add.node.getStyleClass.add("new-tab-button")
              add.node.setFocusTraversable(false)
              add.node.setGraphic(CommanderIcons.plus)
              add.node.setContentDisplay(ContentDisplay.GRAPHIC_ONLY)
              tooltip(Catalog.text("command.tab.new"))()
              ()
            }
          }
        }
      }
    }
