package com.anjunar.jcommander.document

import com.anjunar.scalaee.ui.component.AbstractComponent
import com.anjunar.scalaee.ui.dsl.DslLayer
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, RuntimeMessage, i18n}
import javafx.scene.layout.Priority
import scala.util.control.NonFatal

import com.anjunar.jcommander.core.ContentSource
import com.anjunar.jcommander.domain.{Cancel, VfsError, VfsException}
import com.anjunar.jcommander.ui.CommanderTheme
import com.anjunar.jcommander.viewer.*
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.javafx.*
import com.anjunar.scalaee.ui.javafx.dsl.LayoutConstraintsDsl.vgrow
import com.anjunar.scalaee.ui.javafx.dsl.StyleClassDsl.addClass
import com.anjunar.scalaee.ui.javafx.fx.FxBridgeScope.given
import com.anjunar.scalaee.ui.javafx.layout.VBox.vbox
import ember.editor.fxdocumentcontrol.FxDocumentEditor

/** Word files in the viewer and the quick view (§10.1): the continuous view, read only. */
@Singleton
class WordMode extends ViewerMode:
  override val id = "word"
  override def title: RuntimeMessage = i18n"Document"
  override def accepts(probe: ContentProbe, limits: ViewerLimits): Option[Int] =
    Option.when(WordDocuments.isWord(probe) && probe.size > 0 && probe.size <= limits.parseBytes)(85)

  override def open(source: ContentSource, probe: ContentProbe, context: ViewerContext)(using Cancel): ModeView =
    val bytes    = source.readAll(context.limits.parseBytes)
    val options  = WordDocuments.viewing(context.locale, context.light)
    val pictures = DocumentPictures.create()
    val loaded =
      try WordDocuments.read(bytes, options, pictures)
      catch
        case NonFatal(error) =>
          pictures.close()
          throw VfsException(VfsError.Unsupported(String.valueOf(error.getMessage)))
    new ModeView:
      private var shown = Option.empty[FxDocumentEditor]
      override def render()(using AbstractComponent, I18nRuntime): Unit =
        vbox {
          addClass("viewer-document")
          vgrow = Priority.ALWAYS
          val light  = CommanderTheme.lightness(context.theme.asObservable)
          val editor = FxDocumentEditor.documentEditor(Some(loaded.json), options) { created ?=>
            vgrow = Priority.ALWAYS
            DocumentColors.follow(created, options.view, light)
          }
          editor.editable = false
          shown = Some(editor)
        }: Unit
      override def focus(): Unit = shown.filterNot(_.isDisposed).foreach(_.focus())
      override def close(): Unit = pictures.close()
