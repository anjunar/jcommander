package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.component.{AbstractComponent, AbstractCustomComponent}
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, RuntimeMessage, i18n}
import com.anjunar.scalaee.ui.javafx.fx.ownFx
import javafx.application.Platform
import javafx.geometry.{Orientation, Pos}
import javafx.scene.image.Image
import javafx.scene.input.{KeyCode, KeyEvent, MouseButton}
import javafx.scene.layout.{Priority, Region}
import scala.collection.mutable

import com.anjunar.jcommander.core.{PanelHandle, View, ViewKindId}
import com.anjunar.jcommander.domain.Location
import com.anjunar.jcommander.presentation.*
import com.anjunar.jcommander.spi.Pty
import com.anjunar.jcommander.ui.CommanderIcons.icon
import com.anjunar.scalaee.ui.javafx.fx.FxBridgeScope.given
import com.anjunar.jcommander.ui.i18n.Texts
import com.anjunar.scalaee.ui.javafx.control.Action
import com.anjunar.scalaee.ui.javafx.control.button.Button.button
import com.anjunar.scalaee.ui.javafx.control.button.CheckBox.checkBox
import com.anjunar.scalaee.ui.javafx.control.container.ScrollPane.{fitToWidth, scrollPane}
import com.anjunar.scalaee.ui.javafx.control.data.IndexList
import com.anjunar.scalaee.ui.javafx.control.data.ListView.{fixedCellSize, listView, revealIndex}
import com.anjunar.scalaee.ui.javafx.control.data.TreeView.{lazyTreeView, reloadTreeItems, revealPath, selectedValue, treeTextCells}
import com.anjunar.scalaee.ui.javafx.control.data.{LazyTreeSource, TreeView}
import com.anjunar.scalaee.ui.javafx.control.input.ProgressBar.progressBar
import com.anjunar.scalaee.ui.javafx.control.menu.ContextMenu.contextMenu
import com.anjunar.scalaee.ui.javafx.control.text.Label.label
import com.anjunar.scalaee.ui.javafx.component.NodeComponent
import com.anjunar.scalaee.ui.dsl.DslLayer.render
import com.anjunar.scalaee.ui.javafx.dsl.EventDsl.{onClick, onFilter, onFocusChange}
import com.anjunar.scalaee.ui.javafx.dsl.LayoutConstraintsDsl.{hgrow, vgrow}
import com.anjunar.scalaee.ui.javafx.dsl.LayoutDsl.{alignment, orientation, spacing}
import com.anjunar.scalaee.ui.javafx.dsl.NodeDsl.{focusTraversable, requestFocus, visibleAndManaged}
import com.anjunar.scalaee.ui.javafx.dsl.PseudoClassDsl.pseudoClass
import com.anjunar.scalaee.ui.javafx.dsl.RegionDsl.{maxWidth, minWidth, regionHeight, regionWidth}
import com.anjunar.scalaee.ui.javafx.dsl.StyleClassDsl.addClass
import com.anjunar.scalaee.ui.javafx.graphics.ImageView.{imageView, preserveRatio, preserveRatio_=}
import com.anjunar.scalaee.ui.javafx.layout.HBox.hbox
import com.anjunar.scalaee.ui.javafx.layout.Region.region
import com.anjunar.scalaee.ui.javafx.layout.StackPane.stackPane
import com.anjunar.scalaee.ui.javafx.layout.VBox.vbox
import com.anjunar.scalaee.ui.javafx.statement.DynamicComponentRenderer.dynamic
import com.anjunar.scalaee.ui.javafx.terminal.{TerminalPalette, TerminalView}
import com.anjunar.scalaee.ui.javafx.terminal.TerminalView.terminalView
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.{Property, computed}
import com.anjunar.scalaee.property.javafx.*

/** Pieces every panel view shares: focus follows the panel, a click activates it. */
private[ui] object PanelFocus:
  def follow[C <: NodeComponent[?]](panel: PanelHandle, view: View)(using scope: C): Unit =
    onFocusChange(focused => if focused then panel.activate())
    def focusNow(): Unit =
      Platform.runLater { () =>
        if !scope.isDisposed && panel.isActive.get && panel.activeView.get.contains(view) then requestFocus()
      }
    scope.ownFx(panel.focusPulse.asObservable.subscribe((_, _) => focusNow()))
    focusNow()

  def notice(text: RuntimeMessage)(using AbstractComponent, I18nRuntime): Unit =
    stackPane {
      addClass("view-notice")
      vgrow = Priority.ALWAYS
      label(text)()
    }

// --- tree (§7.6) ------------------------------------------------------------------------------------

@Singleton
class FolderTreeRenderer extends ViewRenderer:
  override def kind: ViewKindId = ViewKindId.Tree

  override def render(view: View, panel: PanelHandle)(using AbstractComponent, CommanderServices, I18nRuntime): Unit =
    val model = view.asInstanceOf[FolderTreeModel]
    val services = summon[CommanderServices]
    val language = summon[I18nRuntime]
    vbox {
      addClass("tree-pane")
      vgrow = Priority.ALWAYS
      hbox {
        addClass("panel-toolbar")
        alignment = Pos.CENTER_LEFT
        icon(CommanderIcons.folder)()
        label(model.location.asObservable.map(_.displayString)) {
          addClass("tree-path")
          hgrow = Priority.ALWAYS
          maxWidth = Double.MaxValue
        }
        checkBox(i18n"Drives the list", model.state.drives.asFxBooleanProperty) { focusTraversable = false }
      }
      progressBar() {
        addClass("load-bar")
        maxWidth = Double.MaxValue
        visibleAndManaged = model.loading.asObservable
      }
      dynamic(model.root.asObservable.map[AbstractComponent](root => new FolderTreeBody(model, panel, services, language, root)))
      label(computed(Texts.of(model.summary()).text())) { addClass("panel-footer") }
    }

private final class FolderTreeBody(
    model: FolderTreeModel,
    panel: PanelHandle,
    services: CommanderServices,
    language: I18nRuntime,
    root: FolderNode
) extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = language
    val source = new LazyTreeSource[FolderNode]:
      override def isLeaf(value: FolderNode): Boolean = model.isLeaf(value)
      override def children(value: FolderNode, deliver: Seq[FolderNode] => Unit): Unit = model.children(value)(deliver)
    render(this) {
      lazyTreeView(root, source) { tree ?=>
        addClass("folder-tree")
        vgrow = Priority.ALWAYS
        treeTextCells[FolderNode](_.label, _ => CommanderIcons.fxNode(CommanderIcons.folder))
        val selected = selectedValue[FolderNode]
        revealPath(model.pathTo(model.location.get))
        tree.ownFx(selected.subscribe(next => next.foreach(model.select)))
        tree.ownFx(model.location.asObservable.subscribe { location =>
          if !selected.getValue.exists(_.location == location) then revealPath(model.pathTo(location))
        })
        tree.ownFx(model.revision.asObservable.subscribe((_, _) => reloadTreeItems[FolderNode](_ => true)))
        tree.ownFx(model.changed.asObservable.subscribe { changed =>
          changed.foreach(location => reloadTreeItems[FolderNode](_.location == location))
        })
        contextMenu {
          services.commandItems("file.copy", "file.move", "file.makeDirectory", "-", "file.trash", "-",
            "file.properties", "view.refresh")
        }
        PanelFocus.follow(panel, model)
      }
    }

// --- info (§7.2) ------------------------------------------------------------------------------------

@Singleton
class InfoRenderer extends ViewRenderer:
  override def kind: ViewKindId = ViewKindId.Info

  override def render(view: View, panel: PanelHandle)(using AbstractComponent, CommanderServices, I18nRuntime): Unit =
    val model = view.asInstanceOf[InfoModel]
    val language = summon[I18nRuntime]
    vbox {
      addClass("info-pane")
      vgrow = Priority.ALWAYS
      onClick(_ => panel.activate())
      progressBar() {
        addClass("load-bar")
        maxWidth = Double.MaxValue
        visibleAndManaged = model.loading.asObservable
      }
      scrollPane {
        addClass("info-scroll")
        fitToWidth = true
        vgrow = Priority.ALWAYS
        dynamic(model.facts.asObservable.map[AbstractComponent](facts => new InfoFacts(facts, language)))
      }
    }

private final class InfoFacts(facts: Seq[InfoFact], language: I18nRuntime) extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = language
    render(this) {
      vbox {
        addClass("info-facts")
        if facts.isEmpty then label(i18n"Move the cursor in another panel to see its details") { addClass("muted") }
        facts.foreach { fact =>
          hbox {
            addClass("info-row")
            label(InfoFacts.title(fact.id)) {
              addClass("info-caption")
              minWidth = 130.0
            }
            label(Texts.of(fact.value)) {
              addClass("info-value")
              hgrow = Priority.ALWAYS
              maxWidth = Double.MaxValue
            }
          }
        }
      }
    }

/** Titles of the facts of the info view and the properties dialog. */
private[ui] object InfoFacts:
  def title(id: String): RuntimeMessage = id match
    case "name"        => i18n"Name"
    case "folder"      => i18n"Folder"
    case "type"        => i18n"Type"
    case "size"        => i18n"Size"
    case "contents"    => i18n"Contents"
    case "modified"    => i18n"Modified"
    case "attributes"  => i18n"Attributes"
    case "permissions" => i18n"Permissions"
    case "link"        => i18n"Link target"
    case "contentType" => i18n"Content type"
    case "created"     => i18n"Created"
    case "accessed"    => i18n"Accessed"
    case "owner"       => i18n"Owner"
    case "group"       => i18n"Group"
    case "volume"      => i18n"Volume"
    case "free"        => i18n"Free space"
    case "error"       => i18n"Error"
    case other         => com.anjunar.scalaee.ui.i18n.I18n.literal(other)

// --- jobs (§7.2) ------------------------------------------------------------------------------------

@Singleton
class JobsRenderer extends ViewRenderer:
  override def kind: ViewKindId = ViewKindId.Jobs

  override def render(view: View, panel: PanelHandle)(using AbstractComponent, CommanderServices, I18nRuntime): Unit =
    val model = view.asInstanceOf[JobsModel]
    vbox {
      addClass("jobs-view")
      vgrow = Priority.ALWAYS
      onClick(_ => panel.activate())
      JobPanel.render(model.jobs, inTab = true)
      label(computed(Texts.of(model.summary()).text())) { addClass("panel-footer") }
    }

// --- terminal (§11) ---------------------------------------------------------------------------------

@Singleton
class TerminalRenderer extends ViewRenderer:
  override def kind: ViewKindId = ViewKindId.Terminal

  override def render(view: View, panel: PanelHandle)(using AbstractComponent, CommanderServices, I18nRuntime): Unit =
    val model = view.asInstanceOf[TerminalModel]
    val services = summon[CommanderServices]
    val language = summon[I18nRuntime]
    model.start(120, 30)
    vbox {
      addClass("terminal-pane")
      vgrow = Priority.ALWAYS
      hbox {
        addClass("panel-toolbar")
        alignment = Pos.CENTER_LEFT
        label(model.location.asObservable.map(_.displayString)) {
          addClass("tree-path")
          hgrow = Priority.ALWAYS
          maxWidth = Double.MaxValue
        }
        // The path gives way, the check box keeps its whole caption.
        checkBox(i18n"Follows the active panel", model.state.follow.asFxBooleanProperty) {
          focusTraversable = false
          minWidth = Region.USE_PREF_SIZE
        }
        val stopped = computed {
          model.status() match
            case TerminalStatus.Running(_) | TerminalStatus.Starting => false
            case _                                                   => true
        }
        button(Action.enabled(i18n"Restart", stopped.asObservableBoolean)(model.start(120, 30))) { b ?=>
          focusTraversable = false
          ()
        }
      }
      dynamic(model.status.asObservable.map[AbstractComponent] {
        case TerminalStatus.Running(pty) => new TerminalHost(model, pty, panel, services, language)
        case other                       => new TerminalNotice(other, language)
      })
    }

private final class TerminalHost(
    model: TerminalModel,
    pty: Pty,
    panel: PanelHandle,
    services: CommanderServices,
    language: I18nRuntime
) extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = language
    val theme = services.store.state.settings.get.general.get.theme
    render(this) {
      terminalView { term ?=>
        addClass("embedded-terminal")
        vgrow = Priority.ALWAYS
        term.ownFx(CommanderTheme.lightness(theme.asObservable).subscribe { light =>
          term.setPalette(if light then TerminalPalette.Light else TerminalPalette.Dark)
        })
        term.attach(pty.output, pty.input, pty.interactive, (columns, rows) => pty.resize(columns, rows), () => model.exited())
        PanelFocus.follow(panel, model)
      }
    }

private final class TerminalNotice(status: TerminalStatus, language: I18nRuntime) extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = language
    render(this) {
      status match
        case TerminalStatus.Failed(message) => PanelFocus.notice(Texts.of(message))
        case TerminalStatus.Exited(code) =>
          val shown = code.fold("–")(_.toString)
          PanelFocus.notice(i18n"The shell has ended (exit code $shown)")
        case _ => PanelFocus.notice(i18n"Starting the shell…")
    }

// --- brief and thumbnails (§7.2): the list's model, other renderers ---------------------------------

/** Columns of names, filled top to bottom and scrolled sideways (design "Kurzliste"). */
private[ui] final class BriefList(
    model: FileListModel,
    panel: PanelHandle,
    services: CommanderServices,
    language: I18nRuntime
) extends AbstractCustomComponent:
  private val perColumn = Property(20)
  private val columns   = new IndexList(0)

  private def resize(): Unit =
    val k = math.max(1, perColumn.get)
    columns.resize((model.rows.size + k - 1) / k)
    columns.invalidateAll()

  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = language
    resize()
    this.ownFx(model.rows.asObservableList.subscribe(() => resize()))
    val cursorColumn = computed { model.cursorIndex() / math.max(1, perColumn()) }
    render(this) {
      listView[Integer](columns) { list ?=>
        addClass("files")
        addClass("brief-list")
        orientation = Orientation.HORIZONTAL
        vgrow = Priority.ALWAYS
        list.ownFx(regionHeight.subscribe { (height: Number) =>
          val fitting = math.max(1, ((height.doubleValue - 20) / BriefList.RowHeight).toInt)
          if fitting != perColumn.get then
            perColumn.set(fitting)
            resize()
        })
        list.renderCells { (column: Integer) => (cell: AbstractComponent) ?=>
          vbox {
            addClass("brief-column")
            val k = math.max(1, perColumn.get)
            val first = column.intValue * k
            (first until math.min(model.rows.size, first + k)).foreach { index =>
              val row = model.rows(index)
              hbox {
                addClass("brief-entry")
                spacing = 6.0
                alignment = Pos.CENTER_LEFT
                if row.marked then addClass("marked")
                if row.hidden then addClass("hidden-entry")
                pseudoClass("cursor", model.cursorIndex.asObservable.map[Boolean](_ == index))
                icon(CommanderIcons.forKey(row.iconKey))()
                label(row.displayName) { addClass("brief-name") }
                onClick { event =>
                  panel.activate()
                  model.cursorIndex.set(index)
                  if event.getButton == MouseButton.PRIMARY && event.getClickCount == 2 then services.commands.execute("entry.open")
                }
              }
            }
          }
        }
        revealIndex(cursorColumn.asObservable.map[Integer](value => Integer.valueOf(value)))
        onFilter(KeyEvent.KEY_PRESSED)(event => BriefList.move(event, model, perColumn.get))
        contextMenu {
          services.commandItems((CommanderServices.EntryContextMenu ++ Seq("-", "view.full"))*)
        }
        PanelFocus.follow(panel, model)
      }
    }

private[ui] object BriefList:
  val RowHeight = 22.0

  /** Cursor keys of a list laid out in columns of `k` rows (or rows of `k` tiles when `across`). */
  def move(event: KeyEvent, model: FileListModel, k: Int, across: Boolean = false): Unit =
    if !event.isControlDown && !event.isAltDown && !event.isMetaDown then
      val last = model.rows.size - 1
      val step = math.max(1, k)
      val current = model.cursorIndex.get
      val next = event.getCode match
        case KeyCode.UP if !across        => Some(current - 1)
        case KeyCode.DOWN if !across      => Some(current + 1)
        case KeyCode.UP                   => Some(current - step)
        case KeyCode.DOWN                 => Some(current + step)
        case KeyCode.LEFT if across       => Some(current - 1)
        case KeyCode.RIGHT if across      => Some(current + 1)
        case KeyCode.PAGE_UP              => Some(current - step)
        case KeyCode.PAGE_DOWN            => Some(current + step)
        case KeyCode.HOME                 => Some(0)
        case KeyCode.END                  => Some(last)
        case _                            => None
      next.foreach { index =>
        if last >= 0 then model.cursorIndex.set(math.max(0, math.min(last, index)))
        event.consume()
      }

/** Tiles with a preview of local pictures (design "Kacheln"), in rows that fill the width. */
private[ui] final class ThumbnailGrid(
    model: FileListModel,
    panel: PanelHandle,
    services: CommanderServices,
    language: I18nRuntime
) extends AbstractCustomComponent:
  private val perRow = Property(5)
  private val lines  = new IndexList(0)
  private val images = new java.util.LinkedHashMap[Location, Image](256, 0.75f, true):
    override def removeEldestEntry(eldest: java.util.Map.Entry[Location, Image]): Boolean = size > 400

  private def resize(): Unit =
    val k = math.max(1, perRow.get)
    lines.resize((model.rows.size + k - 1) / k)
    lines.invalidateAll()

  private def picture(row: FileRow): Option[Image] =
    if row.isDirectory || !ThumbnailGrid.Pictures.contains(row.item.entry.extension.toLowerCase(java.util.Locale.ROOT)) ||
        row.item.entry.size.exists(_ > ThumbnailGrid.MaxBytes)
    then None
    else
      Option(images.get(row.item.location)).orElse {
        model.localFile(row.item).map { path =>
          val image = new Image(path.toUri.toString, ThumbnailGrid.Width, ThumbnailGrid.Height, true, true, true)
          images.put(row.item.location, image)
          image
        }
      }

  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = language
    resize()
    this.ownFx(model.rows.asObservableList.subscribe(() => resize()))
    val cursorLine = computed { model.cursorIndex() / math.max(1, perRow()) }
    render(this) {
      listView[Integer](lines) { list ?=>
        addClass("files")
        addClass("thumbnail-grid")
        vgrow = Priority.ALWAYS
        fixedCellSize = ThumbnailGrid.TileHeight
        list.ownFx(regionWidth.subscribe { (width: Number) =>
          val fitting = math.max(1, ((width.doubleValue - 24) / ThumbnailGrid.TileWidth).toInt)
          if fitting != perRow.get then
            perRow.set(fitting)
            resize()
        })
        list.renderCells { (line: Integer) => (cell: AbstractComponent) ?=>
          hbox {
            addClass("thumbnail-line")
            val k = math.max(1, perRow.get)
            val first = line.intValue * k
            (first until math.min(model.rows.size, first + k)).foreach { index =>
              val row = model.rows(index)
              vbox {
                addClass("thumbnail")
                alignment = Pos.TOP_CENTER
                if row.marked then addClass("marked")
                pseudoClass("cursor", model.cursorIndex.asObservable.map[Boolean](_ == index))
                stackPane {
                  addClass("thumbnail-picture")
                  picture(row) match
                    case Some(image) => imageView(image) { preserveRatio = true }
                    case None        => icon(CommanderIcons.forKey(row.iconKey)) { addClass("thumbnail-icon") }
                }
                label(row.displayName) { addClass("thumbnail-name") }
                onClick { event =>
                  panel.activate()
                  model.cursorIndex.set(index)
                  if event.getButton == MouseButton.PRIMARY && event.getClickCount == 2 then services.commands.execute("entry.open")
                }
              }
            }
          }
        }
        revealIndex(cursorLine.asObservable.map[Integer](value => Integer.valueOf(value)))
        onFilter(KeyEvent.KEY_PRESSED)(event => BriefList.move(event, model, perRow.get, across = true))
        contextMenu {
          services.commandItems((CommanderServices.EntryContextMenu ++ Seq("-", "view.full"))*)
        }
        PanelFocus.follow(panel, model)
      }
    }

private[ui] object ThumbnailGrid:
  val Pictures   = Set("png", "jpg", "jpeg", "gif", "bmp")
  val MaxBytes   = 24L << 20
  val Width      = 112.0
  val Height     = 84.0
  val TileWidth  = 132.0
  val TileHeight = 126.0
