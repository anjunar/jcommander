package com.anjunar.jcommander.document

import com.anjunar.scalaee.ui.component.AbstractComponent
import com.anjunar.scalaee.ui.javafx.fx.ownFx
import javafx.beans.value.ObservableValue
import javafx.scene.paint.Color

import ember.editor.actions.DocumentViewOption
import ember.editor.fx.FxTheme
import ember.editor.fxdocument.FxDocumentViews
import ember.editor.fxdocumentcontrol.FxDocumentEditor
import ember.editor.fxpage.FxPageOptions

/** JCommander's colours for Ember's documents (§10.1): the continuous view and the Markdown editor follow the light
  * and the dark theme, pages stay white as they are printed. Ember draws without CSS, so the values of commander.css and
  * commander-light.css stand here again.
  */
object DocumentColors:
  /** Pages: the colours Word shows a document in. */
  val paper: FxTheme = FxDocumentViews.theme

  /** The continuous view of a Word document. */
  def flow(light: Boolean): FxTheme = themed(paper, light)

  /** The Markdown editor. */
  def markdown(light: Boolean): FxTheme = themed(FxTheme.default, light)

  def desk(light: Boolean): FxPageOptions = FxPageOptions(desk = Color.web(if light then "#d9dce2" else "#24272e"))

  private def themed(base: FxTheme, light: Boolean): FxTheme = if light then inLight(base) else inDark(base)

  private def inDark(base: FxTheme): FxTheme = base.copy(
    textColor = Color.web("#f0eee9"),                // -jc-text
    linkColor = Color.web("#8fc1e6"),                // .doc-link
    codeColor = Color.web("#d6c3a0"),                // .doc-inline-code
    mutedColor = Color.web("#9c9fa9"),               // -jc-muted
    background = Color.web("#131519"),               // -jc-well
    codeBackground = Color.web("#1b1d22"),           // -jc-strip
    ruleColor = Color.web("#34373f"),                // -jc-edge
    selectionColor = Color.web("#e0bb84", 0.32),     // -jc-brass
    nodeSelectionColor = Color.web("#e0bb84", 0.22), // -jc-brass
    caretColor = Color.web("#f0eee9")                // -jc-text
  )

  private def inLight(base: FxTheme): FxTheme = base.copy(
    textColor = Color.web("#1b1e26"),
    linkColor = Color.web("#1d5e96"),
    codeColor = Color.web("#6b4a1a"),
    mutedColor = Color.web("#676e7e"),
    background = Color.web("#f6f7fa"),
    codeBackground = Color.web("#f2f4f8"),
    ruleColor = Color.web("#cfd4df"),
    selectionColor = Color.web("#966626", 0.25),
    nodeSelectionColor = Color.web("#966626", 0.18),
    caretColor = Color.web("#1b1e26")
  )

  /** Keeps the colours of `editor`, which begins with the view `first`, with the theme as long as `owner` lives. */
  def follow(editor: FxDocumentEditor, first: DocumentViewOption, light: ObservableValue[java.lang.Boolean])(using
      owner: AbstractComponent
  ): Unit =
    var pages = first == DocumentViewOption.Page
    def show(): Unit = editor.theme = if pages then paper else flow(light.getValue)
    editor.onViewSwitch { on =>
      pages = on
      show()
    }
    owner.ownFx(light.subscribe(_ => show())): Unit
