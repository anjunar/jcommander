package com.anjunar.jcommander.viewer

import com.anjunar.scalaee.ui.component.{AbstractComponent, AbstractCustomComponent}
import com.anjunar.scalaee.ui.dsl.DslLayer
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, i18n, i18nc}
import com.anjunar.scalaee.ui.javafx.fx.ownFx
import com.anjunar.scalaee.ui.javafx.text.FxTextValue
import java.util.Locale
import javafx.geometry.{Orientation, Pos}
import javafx.scene.input.{KeyCode, KeyEvent}
import javafx.scene.control.ContentDisplay
import javafx.scene.layout.{Priority, Region}
import javafx.util.StringConverter
import scala.collection.mutable

import com.anjunar.jcommander.core.ViewerLauncher
import com.anjunar.jcommander.domain.{Cancel, Location, Message, VfsError}
import com.anjunar.jcommander.spi.Interaction
import com.anjunar.jcommander.ui.{CommanderIcons, CommanderTheme, CommanderWindows}
import com.anjunar.scalaee.ui.javafx.fx.FxBridgeScope.given
import com.anjunar.jcommander.ui.i18n.Texts
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.resolveNow
import com.anjunar.scalaee.ui.javafx.control.Action
import com.anjunar.scalaee.ui.javafx.control.ControlDsl.{bindSelected, bindValue, contentDisplay, graphic, promptText}
import com.anjunar.scalaee.ui.javafx.control.button.Button.button
import com.anjunar.scalaee.ui.javafx.control.button.CheckBox.checkBox
import com.anjunar.scalaee.ui.javafx.control.button.ToggleButton.toggleButton
import com.anjunar.scalaee.ui.javafx.control.input.ChoiceBox.{choiceBox, choiceConverter}
import com.anjunar.scalaee.ui.javafx.control.input.Separator.separator
import com.anjunar.scalaee.ui.javafx.control.input.Tooltip.tooltip
import com.anjunar.scalaee.ui.javafx.control.text.Label.label
import com.anjunar.scalaee.ui.javafx.control.text.TextField
import com.anjunar.scalaee.ui.javafx.control.text.TextField.textField
import com.anjunar.scalaee.ui.javafx.component.FxRuntime
import com.anjunar.scalaee.ui.dsl.DslLayer.render
import com.anjunar.scalaee.ui.javafx.dsl.EventDsl.{onAction, onSceneKeyFilter}
import com.anjunar.scalaee.ui.javafx.dsl.LayoutConstraintsDsl.{hgrow, vgrow}
import com.anjunar.scalaee.ui.javafx.dsl.LayoutDsl.{alignment, spacing}
import com.anjunar.scalaee.ui.javafx.dsl.NodeDsl.{focusTraversable, requestFocus}
import com.anjunar.scalaee.ui.javafx.dsl.PseudoClassDsl.pseudoClass
import com.anjunar.scalaee.ui.javafx.dsl.RegionDsl.minWidth
import com.anjunar.scalaee.ui.javafx.dsl.StyleClassDsl.addClass
import com.anjunar.scalaee.ui.javafx.fx.FxObservables
import com.anjunar.scalaee.ui.javafx.layout.HBox.hbox
import com.anjunar.scalaee.ui.javafx.layout.Region.region
import com.anjunar.scalaee.ui.javafx.layout.VBox.vbox
import com.anjunar.scalaee.ui.javafx.stage.{StageComponent, WindowHeaderBar}
import com.anjunar.scalaee.ui.javafx.stage.WindowHeader.{headerEnd, headerStart, windowHeader}
import com.anjunar.scalaee.ui.javafx.statement.DynamicComponentRenderer.dynamic
import com.anjunar.scalaee.ui.javafx.richtext.{CodeEditor, Syntax}
import com.anjunar.scalaee.ui.javafx.richtext.CodeEditor.{codeEditable, codeEditor, lineNumbers, syntax, wrapLines}
import com.anjunar.scalaee.cdi.inject.{Instance, Singleton}
import com.anjunar.scalaee.property.{Property, computed}
import com.anjunar.scalaee.property.javafx.*

/** Opens the viewer (F3) and the editor (F4) as non-modal windows owned by the focused commander
  * window (§7.1, §10). An editor is opened once per file; F4 again brings it to the front.
  */
@Singleton
class FxViewerLauncher(
    environment: ViewerEnvironment,
    windows: CommanderWindows,
    interaction: Interaction,
    editorBeans: Instance[ContentEditor]
) extends ViewerLauncher:
  private val editors = mutable.Map.empty[Location, EditorComponent]
  private val opening = mutable.Set.empty[Location]
  private lazy val contentEditors: Seq[ContentEditor] = editorBeans.iterator.toVector

  override def view(location: Location, siblings: Seq[Location]): Unit =
    windows.owner.foreach { owner =>
      FxRuntime.openStage(location.name, 1000.0, 720.0, stageStyle = WindowHeaderBar.stageStyle) {
        DslLayer.child(new ViewerWindow(environment, this, location, siblings))(())
      }(using owner)
    }

  override def edit(location: Location): Unit =
    editors.get(location).filterNot(_.isDisposed) match
      case Some(editor) => editor.bringToFront()
      case None if opening.add(location) =>
        // The first bytes decide the editor (§10.1). A file that cannot be read goes to the text editor, which says why.
        environment.tasks.run { cancel =>
          given Cancel = cancel
          val source = environment.content.open(location)
          try ContentProbe(location.name, source.size, source.head(8192))
          finally source.close()
        } { result =>
          opening.remove(location)
          val probe = result match
            case Right(found)               => Some(found)
            case Left(VfsError.NotFound(_)) => Some(ContentProbe(location.name, 0, Array.emptyByteArray))
            case Left(_)                    => None
          probe.flatMap(ContentEditor.choose(contentEditors, _, environment.limits)) match
            case Some(editor) =>
              show(location, 1200.0, 860.0)(editor.open(EditRequest(location, () => editors.remove(location), () => openText(location))))
            case None => openText(location)
        }: Unit
      case None => ()

  private def openText(location: Location): Unit =
    show(location, 1040.0, 760.0)(new EditorWindow(environment, interaction, location, () => editors.remove(location)))

  private def show(location: Location, width: Double, height: Double)(create: => EditorComponent): Unit =
    windows.owner.foreach { owner =>
      val editor = create
      editors.put(location, editor)
      FxRuntime.openStage(location.name, width, height, stageStyle = WindowHeaderBar.stageStyle) {
        DslLayer.child(editor)(())
      }(using owner)
    }

/** Buttons of the viewer and editor toolbars. They keep their whole label when the window gets
  * narrow; the text fields give way instead.
  */
private[jcommander] object ToolbarButtons:
  def text(action: Action, shortcut: String = "")(using AbstractComponent, I18nRuntime): Unit =
    button(action) { b ?=>
      focusTraversable = false
      minWidth = Region.USE_PREF_SIZE
      if shortcut.nonEmpty then tooltip(Texts.keyLabel(shortcut))()
      ()
    }

  /** A square arrow button; its label shows as tooltip. */
  def step[T](label: T, glyph: CommanderIcons.Glyph)(run: => Unit)(using AbstractComponent, FxTextValue[T]): Unit =
    button(Action(label)(run)) { b ?=>
      addClass("step-button")
      focusTraversable = false
      contentDisplay = ContentDisplay.GRAPHIC_ONLY
      graphic { CommanderIcons.icon(glyph)() }
      tooltip(label)()
      ()
    }

private object WindowKeys:
  def plain(event: KeyEvent): Boolean =
    !event.isShortcutDown && !event.isAltDown && !event.isShiftDown && !event.isControlDown

  def shortcut(event: KeyEvent, code: KeyCode): Boolean =
    event.getCode == code && event.isShortcutDown && !event.isAltDown && !event.isShiftDown

// --- viewer window ----------------------------------------------------------------------------------

/** The viewer window: a header with the file name and a frame per shown file. Images of the origin
  * panel can be paged with PageUp/PageDown without closing the window.
  */
final class ViewerWindow(
    environment: ViewerEnvironment,
    launcher: ViewerLauncher,
    start: Location,
    siblings: Seq[Location]
) extends AbstractCustomComponent:
  private val current = Property(start)

  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = environment.language
    ViewerLanguage.key.provide(summon[I18nRuntime])
    CommanderTheme.follow(environment.store.state.settings.get.general.get.theme.asObservable)
    val images = siblings.filter(location => ImageMode.Extensions.contains(extensionOf(location.name)))
    def step(delta: Int): Unit =
      val index = images.indexOf(current.get)
      if index >= 0 && images.size > 1 then current.set(images(Math.floorMod(index + delta, images.size)))
    render(this) {
      vbox {
        addClass("viewer-window")
        windowHeader() {
          addClass("app-header")
          headerStart {
            label(current.asObservable.map(_.name)) { addClass("window-title") }
          }
          headerEnd { () }
        }
        dynamic(current.asObservable.map[AbstractComponent](location =>
          new ViewerFrame(environment, launcher, location, images, step)
        ))
      }
    }

  private def extensionOf(name: String): String =
    val dot = name.lastIndexOf('.')
    if dot <= 0 then "" else name.substring(dot + 1).toLowerCase(Locale.ROOT)

/** Toolbar, content and status line of one file in the viewer window. */
private final class ViewerFrame(
    environment: ViewerEnvironment,
    launcher: ViewerLauncher,
    location: Location,
    images: Seq[Location],
    step: Int => Unit
) extends AbstractCustomComponent:
  private val query     = Property("")
  private val matchCase = Property(false)
  private val missed    = Property(false)

  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = ViewerLanguage.key.inject.getOrElse(environment.language)
    val pane = new ViewerPane(environment, location, focusContent = true)
    var findField = Option.empty[TextField]

    def find(backwards: Boolean): Unit =
      pane.view.get.collect { case searchable: SearchableView => searchable } match
        case Some(searchable) => searchable.find(query.get, matchCase.get, backwards)(found => missed.set(!found))
        case None             => missed.set(query.get.nonEmpty)

    render(this) {
      vbox {
        addClass("viewer-frame")
        vgrow = Priority.ALWAYS
        onSceneKeyFilter { event =>
          val inField = findField.exists(field => event.getTarget.isInstanceOf[javafx.scene.control.TextInputControl])
          event.getCode match
            case KeyCode.ESCAPE | KeyCode.F10 | KeyCode.F3 if WindowKeys.plain(event) =>
              StageComponent.closeWindow()
              event.consume()
            case KeyCode.F4 if WindowKeys.plain(event) =>
              launcher.edit(location)
              event.consume()
            case KeyCode.F if WindowKeys.shortcut(event, KeyCode.F) =>
              findField.foreach(field => requestFocus()(using field))
              event.consume()
            case KeyCode.PAGE_DOWN | KeyCode.RIGHT if !inField && images.contains(location) && images.size > 1 =>
              step(1)
              event.consume()
            case KeyCode.PAGE_UP | KeyCode.LEFT if !inField && images.contains(location) && images.size > 1 =>
              step(-1)
              event.consume()
            case _ => ()
        }
        hbox {
          addClass("viewer-toolbar")
          spacing = 6.0
          alignment = Pos.CENTER_LEFT
          if images.size > 1 && images.contains(location) then
            val index = images.indexOf(location)
            ToolbarButtons.step(i18n"Previous image", CommanderIcons.chevronLeft)(step(-1))
            label(s"${index + 1} / ${images.size}") { addClass("viewer-counter"); minWidth = Region.USE_PREF_SIZE }
            ToolbarButtons.step(i18n"Next image", CommanderIcons.chevronRight)(step(1))
            separator(Orientation.VERTICAL)()
          findField = Some(textField(query.asFxProperty) {
            addClass("viewer-find")
            promptText = i18n"Find… (Ctrl+F)"
            pseudoClass("not-found", missed.asObservable)
            onAction(_ => find(backwards = false))
          })
          ToolbarButtons.step(i18n"Find previous", CommanderIcons.up)(find(backwards = true))
          ToolbarButtons.step(i18n"Find next", CommanderIcons.down)(find(backwards = false))
          checkBox(i18n"Match case", matchCase.asFxBooleanProperty) { focusTraversable = false; minWidth = Region.USE_PREF_SIZE }
          region { hgrow = Priority.ALWAYS }
          pane.modeBar()
          ToolbarButtons.text(Action(Texts.command("file.edit"))(launcher.edit(location)), "F4")
        }
        DslLayer.child(pane)(())
        val status = computed {
          val size = pane.size().fold("")(bytes => com.anjunar.jcommander.presentation.RowFormatting.formatBytes(bytes, environment.context.locale))
          (pane.view(), size)
        }
        label(status.asObservable.map { (view, size) =>
          val parts = Seq(location.displayString, view.map(_.status).getOrElse(""), size).filter(_.nonEmpty)
          parts.mkString("  ·  ")
        }) { addClass("viewer-status") }
      }
    }

// --- editor window ----------------------------------------------------------------------------------

/** The editor (F4, §10): the incubator `CodeArea` behind scala-ee-ui-javafx's `CodeEditor`, saved back through
  * the virtual file system with the encoding and line separator the file came with.
  */
final class EditorWindow(
    environment: ViewerEnvironment,
    interaction: Interaction,
    location: Location,
    onClosed: () => Unit
) extends EditorComponent:
  private val loaded     = Property(false)
  private val failure    = Property(Option.empty[Message])
  private val notice     = Property("")
  private val query      = Property("")
  private val replacement = Property("")
  private val lineInput  = Property("")
  private val matchCase  = Property(false)
  private val missed     = Property(false)
  private val grammar    = Property(Syntax.forFileName(location.name).getOrElse(Syntax.Plain))
  private var document   = EditorText("", TextEncoding.Utf8, System.lineSeparator())
  private var editorRef  = Option.empty[CodeEditor]

  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = environment.language
    ViewerLanguage.key.provide(summon[I18nRuntime])
    CommanderTheme.follow(environment.store.state.settings.get.general.get.theme.asObservable)
    val viewerSettings = environment.store.state.settings.get.viewer.get
    val wrap = viewerSettings.wrapLines
    var findField = Option.empty[TextField]
    var replaceField = Option.empty[TextField]
    var lineField = Option.empty[TextField]

    StageComponent.onWindowCloseRequest(() => mayClose())
    load()

    def editor[A](use: CodeEditor => A): Option[A] = editorRef.filterNot(_.isDisposed).map(use)
    def find(backwards: Boolean): Unit =
      missed.set(!editor(_.find(query.get, matchCase.get, backwards)).getOrElse(false))
    def replace(): Unit =
      missed.set(!editor(_.replace(query.get, replacement.get, matchCase.get)).getOrElse(false))
    def replaceAll(): Unit =
      val count = editor(_.replaceAll(query.get, replacement.get, matchCase.get)).getOrElse(0)
      missed.set(count == 0)
      notice.set(i18n"$count replaced".resolveNow)
    def goToLine(): Unit =
      lineInput.get.trim.toIntOption.foreach(line => editor(_.goToLine(line)))

    render(this) {
      vbox {
        addClass("editor-window")
        onSceneKeyFilter { event =>
          if WindowKeys.shortcut(event, KeyCode.S) then { save(); event.consume() }
          else if WindowKeys.shortcut(event, KeyCode.F) then { findField.foreach(f => requestFocus()(using f)); event.consume() }
          else if WindowKeys.shortcut(event, KeyCode.H) then { replaceField.foreach(f => requestFocus()(using f)); event.consume() }
          else if WindowKeys.shortcut(event, KeyCode.G) then { lineField.foreach(f => requestFocus()(using f)); event.consume() }
          else if WindowKeys.shortcut(event, KeyCode.D) then { editor(_.duplicateLine()); event.consume() }
          else if event.getCode == KeyCode.F3 && !event.isShortcutDown then { find(backwards = event.isShiftDown); event.consume() }
          else if event.getCode == KeyCode.ESCAPE && WindowKeys.plain(event) then
            if mayClose() then StageComponent.closeWindow()
            event.consume()
        }
        windowHeader() {
          addClass("app-header")
          headerStart {
            label(location.name) { addClass("window-title") }
            label(computed { loaded() }.asObservable.flatMap(_ =>
              editor(_.modified.map[String](changed => if changed then "●" else "")).getOrElse(new javafx.beans.property.ReadOnlyStringWrapper("").getReadOnlyProperty)
            )) { addClass("modified-marker") }
          }
          headerEnd { () }
        }
        // Two rows: file actions with line, syntax and wrapping; below them find and replace.
        hbox {
          addClass("viewer-toolbar")
          spacing = 6.0
          alignment = Pos.CENTER_LEFT
          ToolbarButtons.text(Action(i18n"Save")(save()), "Ctrl+S")
          ToolbarButtons.text(Action(i18n"Undo")(editor(_.undo())), "Ctrl+Z")
          ToolbarButtons.text(Action(i18n"Redo")(editor(_.redo())), "Ctrl+Y")
          separator(Orientation.VERTICAL)()
          lineField = Some(textField(lineInput.asFxProperty) {
            addClass("viewer-line")
            promptText = i18n"Line (Ctrl+G)"
            onAction(_ => goToLine())
          })
          region { hgrow = Priority.ALWAYS }
          choiceBox[Syntax](FxObservables.observableList((Syntax.Plain +: Syntax.names.flatMap(Syntax.byName))*)) {
            focusTraversable = false
            minWidth = Region.USE_PREF_SIZE
            choiceConverter(new StringConverter[Syntax]:
              override def toString(value: Syntax): String = Option(value).fold("")(_.name)
              override def fromString(text: String): Syntax = Syntax.byName(text).getOrElse(Syntax.Plain)
            )
            bindValue(grammar.asFxProperty)
          }
          toggleButton(i18n"Wrap lines") {
            focusTraversable = false
            minWidth = Region.USE_PREF_SIZE
            bindSelected(wrap.asFxBooleanProperty)
          }
        }
        hbox {
          addClass("viewer-toolbar")
          addClass("find-bar")
          spacing = 6.0
          alignment = Pos.CENTER_LEFT
          findField = Some(textField(query.asFxProperty) {
            addClass("viewer-find")
            promptText = i18n"Find… (Ctrl+F)"
            pseudoClass("not-found", missed.asObservable)
            onAction(_ => find(backwards = false))
          })
          ToolbarButtons.step(i18n"Find previous", CommanderIcons.up)(find(backwards = true))
          ToolbarButtons.step(i18n"Find next", CommanderIcons.down)(find(backwards = false))
          checkBox(i18n"Match case", matchCase.asFxBooleanProperty) { focusTraversable = false; minWidth = Region.USE_PREF_SIZE }
          separator(Orientation.VERTICAL)()
          replaceField = Some(textField(replacement.asFxProperty) {
            addClass("viewer-replace")
            promptText = i18n"Replace with… (Ctrl+H)"
            onAction(_ => replace())
          })
          ToolbarButtons.text(Action(i18nc"Replace"("editor"))(replace()))
          ToolbarButtons.text(Action(i18n"Replace all")(replaceAll()))
        }
        val area = codeEditor { area ?=>
          addClass("editor-area")
          vgrow = Priority.ALWAYS
          syntax = grammar.get
          codeEditable = true
          lineNumbers = true
          wrapLines = wrap.asObservable.map[Boolean](identity)
          area.ownFx(grammar.asObservable.subscribe((_, next) => syntax = next))
        }
        editorRef = Some(area)
        this.ownFx(wrap.asObservable.subscribe((_, _) => environment.store.scheduleSave()))
        val position = computed { (loaded(), notice(), failure(), grammar()) }
        label(position.asObservable.flatMap { (_, note, failed, syntaxNow) =>
          area.caretLine.flatMap(line =>
            area.caretColumn.map[String] { column =>
              val separator = if document.lineSeparator == "\r\n" then "CRLF" else "LF"
              val problem = failed.map(message => Texts.of(message).resolveNow)
              // CodeEditor reports caret line and column 1-based already.
              val row = line.intValue
              val col = column.intValue
              (Seq(i18n"Line $row, column $col".resolveNow, document.encoding.label, separator,
                syntaxNow.name) ++ problem.toSeq ++ Option(note).filter(_.nonEmpty).toSeq).mkString("  ·  ")
            }
          )
        }) { addClass("viewer-status") }
      }
    }

  private def load()(using I18nRuntime): Unit =
    val limit = environment.limits.editorBytes
    environment.tasks.run { cancel =>
      given Cancel = cancel
      val source = environment.content.open(location)
      try EditorText.decode(source.readAll(limit))
      finally source.close()
    } {
      case Right(text) if !isDisposed =>
        document = text
        editorRef.foreach { area =>
          area.load(text.text)
          area.markSaved()
          requestFocus()(using area)
        }
        loaded.set(true)
      case Left(VfsError.NotFound(_)) if !isDisposed =>
        // A new file: saving creates it.
        editorRef.foreach(area => requestFocus()(using area))
        loaded.set(true)
      case Left(error) if !isDisposed =>
        failure.set(Some(error.toMessage))
        interaction.showError(Message.of("dialog.error.title"), error.toMessage)
      case _ => ()
    }

  private def save()(using I18nRuntime): Unit =
    editorRef.filterNot(_.isDisposed).filter(_ => loaded.get).foreach { area =>
      val bytes = document.encode(area.text)
      environment.tasks.run { cancel =>
        given Cancel = cancel
        environment.content.save(location, bytes)
      } {
        case Right(_) =>
          if !area.isDisposed then area.markSaved()
          notice.set(i18n"Saved".resolveNow)
        case Left(error) =>
          interaction.showError(Message.of("dialog.error.title"), error.toMessage)
      }
    }

  private def mayClose(): Boolean =
    val changed = editorRef.filterNot(_.isDisposed).exists(_.modified.get)
    !changed || interaction.confirm(Message.of("editor.discardTitle"), Message.of("editor.discard", "name" -> location.name))

  override protected def onDispose(): Unit =
    onClosed()
