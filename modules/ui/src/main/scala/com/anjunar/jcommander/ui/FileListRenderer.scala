package com.anjunar.jcommander.ui

import javafx.application.Platform
import javafx.geometry.Pos
import javafx.scene.control.ContentDisplay
import javafx.scene.layout.Priority

import com.anjunar.jcommander.core.{PanelHandle, View, ViewKindId}
import com.anjunar.jcommander.domain.{Location, RootRef, SortKey, VfsPath}
import com.anjunar.jcommander.presentation.{FileListModel, FileRow}
import com.anjunar.jcommander.ui.bridge.ComponentBridge.given
import com.anjunar.jcommander.ui.i18n.Catalog
import com.anjunar.scala.jfx.control.Action
import com.anjunar.scala.jfx.control.ControlDsl.promptText_=
import com.anjunar.scala.jfx.control.button.Button.button
import com.anjunar.scala.jfx.control.input.ProgressBar.progressBar
import com.anjunar.scala.jfx.control.input.Tooltip.tooltip
import com.anjunar.scala.jfx.control.data.{ColumnSort, TableView}
import com.anjunar.scala.jfx.control.data.TableView.*
import com.anjunar.scala.jfx.control.menu.ContextMenu.contextMenu
import com.anjunar.scala.jfx.control.menu.MenuItem.menuItem
import com.anjunar.scala.jfx.control.text.Label.label
import com.anjunar.scala.jfx.control.text.TextField.textField
import com.anjunar.scala.jfx.core.component.AbstractComponent
import com.anjunar.scala.jfx.core.dsl.EventDsl.onAction
import com.anjunar.scala.jfx.core.dsl.LayoutConstraintsDsl.{hgrow_=, vgrow_=}
import com.anjunar.scala.jfx.core.i18n.I18nRuntime
import com.anjunar.scala.jfx.core.layout.HBox.hbox
import com.anjunar.scala.jfx.core.layout.VBox.vbox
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
  def rootLabel(location: Location): String = location.root match
    case RootRef.Local =>
      location.path.segments.headOption.filter(VfsPath.isWindowsDrive).map(_.toUpperCase).getOrElse("/")
    case RootRef.Remote(_, profile) => profile
    case RootRef.Archive(container) => container.name
    case RootRef.Virtual(kind, _)   => kind

@Singleton
class FileListRenderer(anchors: PanelAnchors) extends ViewRenderer:
  override def kind: ViewKindId = ViewKindId.List

  override def render(view: View, panel: PanelHandle)(using AbstractComponent, CommanderServices, I18nRuntime): Unit =
    val model = view.asInstanceOf[FileListModel]
    val services = summon[CommanderServices]
    val language = summon[I18nRuntime]
    vbox { wrapper ?=>
      val address = model.addressInput.asFxProperty
      val filter = model.filter.asFxProperty
      hbox { toolbar ?=>
        toolbar.node.getStyleClass.add("panel-toolbar")
        button("") { drive ?=>
          drive.node.getStyleClass.add("location-menu")
          drive.node.setFocusTraversable(false)
          val caption = new javafx.scene.control.Label
          caption.textProperty().bind(model.location.asObservable.map(FileListRenderer.rootLabel))
          drive.addSubscription(() => caption.textProperty().unbind())
          val chevron = CommanderIcons.chevronDown
          chevron.getStyleClass.add("chevron")
          val content = new javafx.scene.layout.HBox(6, CommanderIcons.drive, caption, chevron)
          content.setAlignment(Pos.CENTER_LEFT)
          drive.node.setGraphic(content)
          drive.node.setContentDisplay(ContentDisplay.GRAPHIC_ONLY)
          tooltip(Catalog.text("command.panel.roots.active"))()
          // The root picker opens as a popover below this button (design "Helles Theme").
          drive.addSubscription(anchors.register(panel.panelId, drive.node))
          onAction { _ =>
            panel.activate()
            services.commands.execute("panel.roots.active")
          }
        }
        val hasParent = computed { model.location().parent.isDefined }
        button(Action.enabled(Catalog.text("command.nav.parent"), hasParent.asObservableBoolean) {
          panel.activate()
          services.commands.execute("nav.parent")
        }) { up ?=>
          up.node.getStyleClass.add("parent-button")
          up.node.setFocusTraversable(false)
          up.node.setGraphic(CommanderIcons.up)
          up.node.setContentDisplay(ContentDisplay.GRAPHIC_ONLY)
          tooltip(Catalog.text("command.nav.parent"))()
          ()
        }
        textField(address) { field ?=>
          field.node.getStyleClass.add("path-field")
          field.node.setAccessibleText(Catalog.textNow("panel.location"))
          hgrow_=(Priority.ALWAYS)
          onAction { _ =>
            model.commitAddressInput()
            panel.requestFocus()
          }
        }
        textField(filter) { field ?=>
          field.node.getStyleClass.add("filter-field")
          promptText_=(Catalog.text("panel.filterPrompt"))
        }
      }

      progressBar() { meter ?=>
        meter.node.getStyleClass.add("load-bar")
        meter.node.setMaxWidth(Double.MaxValue)
        meter.addSubscription(model.loading.asObservable.subscribe { loading =>
          meter.node.setVisible(loading)
          meter.node.setManaged(loading)
        })
      }

      val summaryText = model.summary.asObservable.flatMap(summary => language.text(Catalog.toRuntimeMessage(summary)))
      val loadedCount = computed { model.rows().asSeq.count(row => !row.isParentLink) }
      val loadingText = loadedCount.asObservable.flatMap { count =>
        if count > 0 then Catalog.text("panel.loadingCount", "count" -> count) else Catalog.text("panel.loading")
      }
      val renderMessage = model.loading.asObservable.flatMap { loading =>
          if loading then loadingText else summaryText
      }

      tableView(model.rows.asObservableList) { table ?=>
        table.node.getStyleClass.add("files")
        table.node.setFixedCellSize(26)
        val placeholder = new javafx.scene.control.Label
        table.node.setPlaceholder(placeholder)
        placeholder.textProperty().bind(Catalog.text("panel.empty"))
        table.addSubscription(() => placeholder.textProperty().unbind())
        vgrow_=(Priority.ALWAYS)
        iconTextColumn(Catalog.text("column.name"), SortKey.Name.id, sortable = true)(
          _.displayName,
          row => CommanderIcons.forKey(row.iconKey)
        ) { col ?=>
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
        fileColumn(model, "extension", 76)(_.kindText)
        fileColumn(model, "size", 98, Pos.CENTER_RIGHT, numeric = true)(_.sizeText)
        fileColumn(model, "date", 145, numeric = true)(_.dateText)
        fileColumn(model, "attributes", 84, numeric = true)(_.attributesText)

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
          Seq("entry.open", "file.rename", "file.copy", "file.move", "file.trash", "file.properties", "view.refresh").foreach { id =>
            menuItem(services.action(id))
          }
        }
        table.addSubscription(table.node.focusedProperty().subscribe { focused =>
          if focused then panel.activate()
        })
        def focusTable(): Unit =
          Platform.runLater { () =>
            if !table.isDisposed && panel.isActive.get && panel.activeView.get.contains(model) then
              table.node.requestFocus()
          }
        table.addSubscription(panel.focusPulse.asObservable.subscribe((_, _) => focusTable()))
        focusTable()
      }
      label(renderMessage) { footer ?=>
        footer.node.getStyleClass.add("panel-footer")
      }
    }

  private def fileColumn(
      model: FileListModel,
      id: String,
      width: Double,
      alignment: Pos | Null = null,
      numeric: Boolean = false
  )(read: FileRow => String)(using AbstractComponent, TableView[FileRow], I18nRuntime): Unit =
    textColumn(Catalog.text(s"column.$id"), id, SortKey.fromId(id).isDefined, alignment)(read) { col ?=>
      if numeric then columnStyleClass("numeric-column")
      bindColumnWidth(model.columnWidth(id, width).asFxDoubleProperty)
    }
