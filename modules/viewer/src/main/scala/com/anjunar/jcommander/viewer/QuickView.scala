package com.anjunar.jcommander.viewer

import com.anjunar.scalaee.ui.component.{AbstractComponent, AbstractCustomComponent}
import com.anjunar.scalaee.ui.dsl.DslLayer
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, i18n}
import javafx.geometry.Pos
import javafx.scene.layout.Priority

import com.anjunar.jcommander.core.{PanelHandle, View, ViewKindId}
import com.anjunar.jcommander.domain.{Item, Location}
import com.anjunar.jcommander.presentation.QuickViewModel
import com.anjunar.jcommander.ui.{CommanderServices, ViewRenderer}
import com.anjunar.scalaee.ui.javafx.fx.FxBridgeScope.given
import com.anjunar.scalaee.ui.javafx.control.text.Label.label
import com.anjunar.scalaee.ui.dsl.DslLayer.render
import com.anjunar.scalaee.ui.javafx.dsl.EventDsl.onClick
import com.anjunar.scalaee.ui.javafx.dsl.LayoutConstraintsDsl.{hgrow, vgrow}
import com.anjunar.scalaee.ui.javafx.dsl.LayoutDsl.{alignment, spacing}
import com.anjunar.scalaee.ui.javafx.dsl.RegionDsl.maxWidth
import com.anjunar.scalaee.ui.javafx.dsl.StyleClassDsl.addClass
import com.anjunar.scalaee.ui.javafx.layout.HBox.hbox
import com.anjunar.scalaee.ui.javafx.layout.Region.region
import com.anjunar.scalaee.ui.javafx.layout.StackPane.stackPane
import com.anjunar.scalaee.ui.javafx.layout.VBox.vbox
import com.anjunar.scalaee.ui.javafx.statement.DynamicComponentRenderer.dynamic
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.javafx.*

/** Renderer of the `quickview` tab (§7.2): the embedded viewer for the entry under the cursor of
  * the active panel, with the mode switch of the viewer window.
  */
@Singleton
class QuickViewRenderer(environment: ViewerEnvironment) extends ViewRenderer:
  override def kind: ViewKindId = ViewKindId.QuickView

  override def render(view: View, panel: PanelHandle)(using AbstractComponent, CommanderServices, I18nRuntime): Unit =
    val model = view.asInstanceOf[QuickViewModel]
    val language = summon[I18nRuntime]
    vbox {
      addClass("quick-view")
      vgrow = Priority.ALWAYS
      onClick(_ => panel.activate())
      dynamic(model.subject.asObservable.map[AbstractComponent] {
        case Some(item) if !item.isDirectory => new QuickViewFrame(environment, item.location, language)
        case other                           => new QuickViewNotice(other, language)
      })
    }

private final class QuickViewFrame(environment: ViewerEnvironment, location: Location, language: I18nRuntime)
    extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = language
    ViewerLanguage.key.provide(language)
    val pane = new ViewerPane(environment, location, attended = false)
    render(this) {
      vbox {
        addClass("quick-view-frame")
        vgrow = Priority.ALWAYS
        hbox {
          addClass("panel-toolbar")
          spacing = 8.0
          alignment = Pos.CENTER_LEFT
          label(location.name) {
            addClass("tree-path")
            hgrow = Priority.ALWAYS
            maxWidth = Double.MaxValue
          }
          pane.modeBar()
        }
        DslLayer.child(pane)(())
        label(pane.view.asObservable.map(_.fold("")(_.status))) { addClass("panel-footer") }
      }
    }

private final class QuickViewNotice(subject: Option[Item], language: I18nRuntime) extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = language
    render(this) {
      stackPane {
        addClass("view-notice")
        vgrow = Priority.ALWAYS
        subject match
          case Some(folder) =>
            val name = folder.name
            label(i18n"Folder $name – the quick view shows files") ()
          case None => label(i18n"Move the cursor in another panel to view its file")()
      }
    }
