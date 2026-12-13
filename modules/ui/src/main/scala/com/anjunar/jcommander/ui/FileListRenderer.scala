package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.component.{AbstractComponent, AbstractCustomComponent}
import com.anjunar.scalaee.ui.i18n.{I18n, I18nRuntime, i18n}
import com.anjunar.scalaee.ui.javafx.fx.ownFx
import javafx.application.Platform
import javafx.geometry.Pos
import javafx.scene.control.ContentDisplay
import javafx.scene.layout.Priority

import com.anjunar.jcommander.core.{DisplayMode, PanelHandle, View, ViewKindId}
import com.anjunar.jcommander.domain.{Location, RootRef, SortKey, VfsPath}
import com.anjunar.jcommander.presentation.{FileListModel, FileRow}
import com.anjunar.jcommander.ui.CommanderIcons.icon
import com.anjunar.scalaee.ui.javafx.fx.FxBridgeScope.given
import com.anjunar.jcommander.ui.i18n.Texts
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.resolveNow
import com.anjunar.scalaee.ui.javafx.control.Action
import com.anjunar.scalaee.ui.javafx.control.ControlDsl.{contentDisplay, graphic, promptText}
import com.anjunar.scalaee.ui.javafx.control.button.Button.button
import com.anjunar.scalaee.ui.javafx.control.input.ProgressBar.progressBar
import com.anjunar.scalaee.ui.javafx.control.input.Tooltip.tooltip
import com.anjunar.scalaee.ui.javafx.control.data.{ColumnSort, TableView}
import com.anjunar.scalaee.ui.javafx.control.data.TableView.*
import com.anjunar.scalaee.ui.javafx.control.menu.ContextMenu.contextMenu
import com.anjunar.scalaee.ui.javafx.control.text.Label.label
import com.anjunar.scalaee.ui.javafx.control.text.TextField.{keepEndVisible, textField}
import com.anjunar.scalaee.ui.dsl.DslLayer.render
import com.anjunar.scalaee.ui.javafx.statement.DynamicComponentRenderer.dynamic
import com.anjunar.scalaee.ui.javafx.dsl.EventDsl.{onAction, onFocusChange}
import com.anjunar.scalaee.ui.javafx.dsl.LayoutConstraintsDsl.{hgrow, vgrow}
import com.anjunar.scalaee.ui.javafx.dsl.LayoutDsl.{alignment, spacing}
import com.anjunar.scalaee.ui.javafx.dsl.NodeDsl.{accessibleText, focusTraversable, requestFocus, visibleAndManaged}
import com.anjunar.scalaee.ui.javafx.dsl.RegionDsl.maxWidth
import com.anjunar.scalaee.ui.javafx.dsl.StyleClassDsl.addClass
import com.anjunar.scalaee.ui.javafx.layout.HBox.hbox
import com.anjunar.scalaee.ui.javafx.layout.VBox.vbox
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.cdi.inject.Instance
import com.anjunar.scalaee.property.computed
import com.anjunar.scalaee.property.javafx.*
import com.anjunar.scalaee.reflection.annotation.reflect

@reflect
trait ViewRenderer:
  def kind: ViewKindId
  def render(view: View, panel: PanelHandle)(using AbstractComponent, CommanderServices, I18nRuntime): Unit

@reflect
trait ViewRenderers:
  def forKind(kind: ViewKindId): ViewRenderer

@Singleton
class CdiViewRenderers(renderers: Instance[ViewRenderer]) extends ViewRenderers:
  private lazy val byKind = renderers.iterator.map(renderer => renderer.kind -> renderer).toMap
  override def forKind(kind: ViewKindId): ViewRenderer = byKind(kind)

object FileListRenderer:
  /** Caption of the drive button: the drive letter, the remote profile or the root's kind. */
  def rootLabel(location: Location)(using I18nRuntime): String = location.root match
    case RootRef.Local =>
      location.path.segments.headOption.filter(VfsPath.isWindowsDrive).map(_.toUpperCase).getOrElse("/")
    case RootRef.Remote(_, profile) => profile
    case RootRef.Archive(container) => container.name
    case RootRef.Virtual(kind, _)   => Texts.virtualRoot(kind).resolveNow

@Singleton
class FileListRenderer(anchors: PanelAnchors, systemIcons: SystemIcons) extends ViewRenderer:
  override def kind: ViewKindId = ViewKindId.List

  override def render(view: View, panel: PanelHandle)(using AbstractComponent, CommanderServices, I18nRuntime): Unit =
    val model = view.asInstanceOf[FileListModel]
    val services = summon[CommanderServices]
    vbox { wrapper ?=>
      val address = model.addressInput.asFxProperty
      val filter = model.filter.asFxProperty
      hbox {
        addClass("panel-toolbar")
        button("") { drive ?=>
          addClass("location-menu")
          focusTraversable = false
          contentDisplay = ContentDisplay.GRAPHIC_ONLY
          graphic {
            hbox {
              spacing = 6.0
              alignment = Pos.CENTER_LEFT
              icon(CommanderIcons.drive)()
              label(computed {
                val location = model.location()
                location.root match
                  case RootRef.Virtual(kind, _) => Texts.virtualRoot(kind).text()
                  case _                        => I18n.literal(FileListRenderer.rootLabel(location)).text()
              })()
              icon(CommanderIcons.chevronDown) { addClass("chevron") }
            }
          }
          tooltip(Texts.command("panel.roots.active"))()
          // The root picker opens as a popover below this button (design "Helles Theme").
          drive.ownFx(anchors.register(panel.panelId, drive))
          onAction { _ =>
            panel.activate()
            services.commands.execute("panel.roots.active")
          }
        }
        val hasParent = computed { model.location().parent.isDefined }
        button(Action.enabled(Texts.command("nav.parent"), hasParent.asObservableBoolean) {
          panel.activate()
          services.commands.execute("nav.parent")
        }) { up ?=>
          addClass("parent-button")
          focusTraversable = false
          contentDisplay = ContentDisplay.GRAPHIC_ONLY
          graphic { icon(CommanderIcons.up)() }
          tooltip(Texts.command("nav.parent"))()
          ()
        }
        textField(address) {
          addClass("path-field")
          accessibleText = i18n"Path"
          hgrow = Priority.ALWAYS
          // A path wider than the field shows its end: the folder one is in.
          keepEndVisible
          onAction { _ =>
            model.commitAddressInput()
            panel.requestFocus()
          }
        }
        textField(filter) {
          addClass("filter-field")
          promptText = i18n"Filter…"
        }
      }

      progressBar() {
        addClass("load-bar")
        maxWidth = Double.MaxValue
        visibleAndManaged = model.loading.asObservable
      }

      val summaryText = computed(Texts.of(model.summary()).text())
      val loadedCount = computed { model.rows().asSeq.count(row => !row.isParentLink) }
      val loadingText = computed {
        val count = loadedCount()
        if count > 0 then i18n"Loading… $count entries so far".text() else i18n"Loading…".text()
      }
      val renderMessage = computed(if model.loading() then loadingText() else summaryText())

      val language = summon[I18nRuntime]
      // The icon style is read when the table is built; a change rebuilds it.
      val iconStyle = services.store.state.settings.get.panels.get.iconStyle
      val shown = computed { (model.display(), iconStyle()) }
      dynamic(shown.asObservable.map[AbstractComponent] {
        case (DisplayMode.Brief, _)      => new BriefList(model, panel, services, language)
        case (DisplayMode.Thumbnails, _) => new ThumbnailGrid(model, panel, services, language)
        case _ => new FileTable(this, model, panel, services, language)
      })
      label(renderMessage) { addClass("panel-footer") }
    }

  /** The full table (§7.5), the default display of a list. */
  private[ui] def table(model: FileListModel, panel: PanelHandle)(using AbstractComponent, CommanderServices, I18nRuntime): Unit =
    val services = summon[CommanderServices]
    tableView(model.rows.asObservableList) { table ?=>
      addClass("files")
      fixedCellSize = 26.0
      placeholder { label(i18n"No entries")() }
      vgrow = Priority.ALWAYS
      iconTextColumn(Texts.column(SortKey.Name.id), SortKey.Name.id, sortable = true)(
        _.displayName,
        {
          val style = services.store.state.settings.get.panels.get.iconStyle.get
          val designed: FileRow => javafx.scene.Node = row => CommanderIcons.fxNode(CommanderIcons.forKey(row.iconKey))
          if systemIcons.available(style) then
            row =>
              if row.isParentLink then CommanderIcons.fxNode(CommanderIcons.parent)
              else systemIcons.node(row, model.localFile(row.item), () => designed(row))
          else designed
        }
      ) {
        columnStyleClass("entry-name-column")
        bindColumnWidth(model.columnWidth(SortKey.Name.id, 235).asFxDoubleProperty)
        val requested = computed {
          if panel.isActive() && panel.activeView().contains(model) then
            model.renameLocation().flatMap(location => model.rows().asSeq.find(_.item.location == location))
          else None
        }
        bindTextEditing(requested.asObservable)((row, text) => model.finishRename(row.item.location, text))
      }
      // Design order: name, type, size, modified, attributes (a saved column order still wins).
      // Entries of a virtual location (search results, §11) come from many folders: show where each lives.
      val virtual = computed { model.location().root.isInstanceOf[RootRef.Virtual] }
      fileColumn(model, "location", 240, visible = Some(virtual.asObservableBoolean))(_.placeText)
      fileColumn(model, "extension", 76)(Texts.entryType)
      fileColumn(model, "size", 98, Pos.CENTER_RIGHT, numeric = true)(_.sizeText)
      fileColumn(model, "date", 145, numeric = true)(_.dateText)
      fileColumn(model, "attributes", 84, numeric = true)(_.attributesText)
      fileColumn(model, "git", 44, Pos.CENTER, visible = Some(model.inRepository.asObservableBoolean))(_.gitText)

      bindSortOrder(model.sort.asObservable.map[Seq[ColumnSort]] { spec =>
        Seq(ColumnSort(spec.key.id, spec.descending))
      }) { order =>
        val next = order.headOption
        val key = next.flatMap(col => SortKey.fromId(col.columnId)).getOrElse(SortKey.Name)
        val current = model.sort.get
        model.sortBy(current.copy(key = key, descending = next.exists(_.descending)))
      }
      bindColumnOrder(model.columnOrder.asFxProperty)
      bindCursorIndex(model.cursorIndex.asFxIntegerProperty)
      rowPseudoClass[FileRow]("marked")(_.marked)
      rowPseudoClass[FileRow]("cut")(_.cut)
      rowPseudoClass[FileRow]("hidden-entry")(_.hidden)
      onRowDoubleClick[FileRow] { _ =>
        if model.renameLocation.get.isEmpty then
          panel.activate()
          services.commands.execute("entry.open")
      }
      FileListDragAndDrop.install(model, panel, services.commands)
      contextMenu {
        services.commandItems(CommanderServices.EntryContextMenu*)
      }
      onFocusChange(focused => if focused then panel.activate())
      def focusTable(): Unit =
        Platform.runLater { () =>
          if !table.isDisposed && panel.isActive.get && panel.activeView.get.contains(model) then
            requestFocus()
        }
      table.ownFx(panel.focusPulse.asObservable.subscribe((_, _) => focusTable()))
      focusTable()
    }

  private def fileColumn(
      model: FileListModel,
      id: String,
      width: Double,
      alignment: Pos | Null = null,
      numeric: Boolean = false,
      visible: Option[javafx.beans.value.ObservableBooleanValue] = None
  )(read: FileRow => String)(using AbstractComponent, TableView[FileRow], I18nRuntime): Unit =
    textColumn(Texts.column(id), id, SortKey.fromId(id).isDefined, alignment)(read) {
      columnStyleClass(s"$id-column")
      if numeric then columnStyleClass("numeric-column")
      bindColumnWidth(model.columnWidth(id, width).asFxDoubleProperty)
      visible.foreach(shown => columnVisible = shown)
    }

/** Hosts the table of a list in the display switch. */
private final class FileTable(
    renderer: FileListRenderer,
    model: FileListModel,
    panel: PanelHandle,
    services: CommanderServices,
    language: I18nRuntime
) extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    given CommanderServices = services
    given I18nRuntime = language
    render(this) { renderer.table(model, panel) }
