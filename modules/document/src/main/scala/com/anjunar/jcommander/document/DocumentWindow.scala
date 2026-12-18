package com.anjunar.jcommander.document

import com.anjunar.scalaee.ui.component.{AbstractComponent, AbstractCustomComponent}
import com.anjunar.scalaee.ui.dsl.DslLayer
import com.anjunar.scalaee.ui.dsl.DslLayer.render
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, i18n}
import java.util.Locale
import javafx.application.Platform
import javafx.beans.value.ObservableValue
import javafx.scene.input.{KeyCode, KeyEvent}
import javafx.scene.layout.Priority

import com.anjunar.jcommander.domain.{Cancel, CancelToken, Location, Message, VfsError}
import com.anjunar.jcommander.spi.Interaction
import com.anjunar.jcommander.ui.CommanderTheme
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.resolveNow
import com.anjunar.jcommander.viewer.*
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.{Property, computed}
import com.anjunar.scalaee.property.javafx.*
import com.anjunar.scalaee.ui.javafx.control.Action
import com.anjunar.scalaee.ui.javafx.control.input.ProgressIndicator.progressIndicator
import com.anjunar.scalaee.ui.javafx.control.text.Label.label
import com.anjunar.scalaee.ui.javafx.dsl.EventDsl.onSceneKeyFilter
import com.anjunar.scalaee.ui.javafx.dsl.LayoutConstraintsDsl.vgrow
import com.anjunar.scalaee.ui.javafx.dsl.StyleClassDsl.addClass
import com.anjunar.scalaee.ui.javafx.fx.FxBridgeScope.given
import com.anjunar.scalaee.ui.javafx.layout.StackPane.stackPane
import com.anjunar.scalaee.ui.javafx.layout.VBox.vbox
import com.anjunar.scalaee.ui.javafx.stage.StageComponent
import com.anjunar.scalaee.ui.javafx.stage.WindowHeader.{headerEnd, headerStart, windowHeader}
import com.anjunar.scalaee.ui.javafx.statement.DynamicComponentRenderer.dynamic
import ember.editor.actions.{EditorAddition, EditorParts, RibbonAddition}
import ember.editor.docx.{DocxLoss, DocxLossKind}
import ember.editor.fxdocumentcontrol.FxDocumentEditor
import ember.editor.review.Author
import ember.editor.ribbon.*
import ember.editor.richtext.RichText
import ember.editor.toolbar.{CommandState, ToolbarAction, ToolbarItem}

/** Opens Word files (F4) in Ember's document editor (§10.1). */
@Singleton
class WordContentEditor(environment: ViewerEnvironment, interaction: Interaction) extends ContentEditor:
  override val id = "word"
  override def accepts(probe: ContentProbe, limits: ViewerLimits): Option[Int] =
    Option.when(WordDocuments.isWord(probe) && probe.size <= limits.editorBytes)(90)
  override def open(request: EditRequest): EditorComponent = new DocumentWindow(environment, interaction, request)

/** A Word document in its own window: Ember's editor on pages under its ribbon, loaded and saved through the
  * virtual file system. Before a save that would lose something, the user decides.
  */
final class DocumentWindow(environment: ViewerEnvironment, interaction: Interaction, request: EditRequest)
    extends EditorComponent:
  import request.location

  private val content  = Property(Option.empty[FxDocumentEditor])
  private val failure  = Property(Option.empty[String])
  private val modified = Property(false)
  private val notice   = Property("")
  private val pictures = DocumentPictures.create()
  private var loading  = Option.empty[CancelToken]
  private var losses   = Vector.empty[DocxLoss]
  // What the user has already agreed to lose in this window; only something new asks again.
  private var agreed   = Set.empty[(DocxLossKind, String)]

  /** The editor once the document is loaded. */
  def editor: Option[FxDocumentEditor] = content.get.filterNot(_.isDisposed)
  def isModified: Boolean = modified.get

  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = environment.language
    ViewerLanguage.key.provide(summon[I18nRuntime])
    val theme = environment.store.state.settings.get.general.get.theme.asObservable
    CommanderTheme.follow(theme)
    val light = CommanderTheme.lightness(theme)
    StageComponent.onWindowCloseRequest(() => mayClose())
    load(light)

    render(this) {
      vbox {
        addClass("document-window")
        onSceneKeyFilter { event =>
          if DocumentWindow.isSave(event) then
            save()
            event.consume()
        }
        windowHeader() {
          addClass("app-header")
          headerStart {
            label(location.name) { addClass("window-title") }
            label(modified.asObservable.map[String](changed => if changed then "●" else "")) { addClass("modified-marker") }
          }
          headerEnd { ToolbarButtons.text(Action(i18n"Save")(save()), "Ctrl+S") }
        }
        val shown = computed { (content(), failure()) }
        dynamic(shown.asObservable.map[AbstractComponent] {
          case (Some(editor), _)  => new DocumentHost(editor)
          case (_, Some(message)) => new DocumentNotice(Some(message))
          case _                  => new DocumentNotice(None)
        })
        label(notice.asObservable.map[String](note =>
          Seq(location.displayString, note).filter(_.nonEmpty).mkString("  ·  ")
        )) { addClass("viewer-status") }
      }
    }

  private def locale: Locale = environment.context.locale

  /** Read for each comment and change, so that a new name in the settings holds at once. */
  private def author(): Author =
    val names = Seq(environment.store.state.settings.get.viewer.get.author.get, System.getProperty("user.name", ""), "JCommander")
    val name  = names.map(_.trim).find(_.nonEmpty).get
    Author(name, name)

  private def load(light: ObservableValue[java.lang.Boolean])(using AbstractComponent, I18nRuntime): Unit =
    val options = WordDocuments.editing(locale, light.getValue, () => author(), pictures, Vector(fileTab))
    val limit   = environment.limits.editorBytes
    def show(json: Option[String]): Unit = FxDocumentEditor.create(json, options) match
      case Right(editor) =>
        // With a caret at the start the ribbon is ready and typing works at once.
        editor.session.update(_.setSelection(RichText.caretAtStart(editor.session.document))): Unit
        DocumentColors.follow(editor, options.view, light)
        editor.session.onCommit(commit => if !commit.changes.isEmpty then modified.set(true))
        content.set(Some(editor))
      case Left(error) => failure.set(Some(error))
    loading = Some(environment.tasks.run { cancel =>
      given Cancel = cancel
      val source = environment.content.open(location)
      val bytes  = try source.readAll(limit) finally source.close()
      // An empty file, as the system creates it for a new document, begins empty.
      Option.when(bytes.nonEmpty)(WordDocuments.read(bytes, options, pictures))
    } {
      case Right(loaded) if !isDisposed =>
        losses = loaded.fold(Vector.empty)(_.losses)
        show(loaded.map(_.json))
      case Left(VfsError.NotFound(_)) if !isDisposed => show(None) // A new file: saving creates it.
      case Left(error) if !isDisposed =>
        failure.set(Some(com.anjunar.jcommander.ui.i18n.Texts.of(error.toMessage).resolveNow))
        interaction.showError(Message.of("dialog.error.title"), error.toMessage)
      case _ => ()
    })

  /** Saves back to the file, or to a copy beside it where the user chooses that over a loss. */
  def save()(using I18nRuntime): Unit =
    editor.foreach { current =>
      val document = current.session.document
      environment.tasks.run(_ => WordDocuments.write(document, pictures)) {
        case Right(written) if !isDisposed =>
          val lost = DocumentWindow.lost(losses ++ written.losses).filterNot(loss => agreed(loss.kind -> loss.what))
          if lost.isEmpty then store(location, written.bytes, () => if current.session.document eq document then modified.set(false))
          else
            interaction.choose(
              Message.of("document.lossTitle"),
              Message.of("document.loss", "name" -> location.name),
              lost.map(DocumentWindow.describe),
              Seq(Message.of("document.saveAnyway"), Message.of("document.saveCopy"))
            ) match
              case Some(0) =>
                agreed ++= lost.map(loss => loss.kind -> loss.what)
                store(location, written.bytes, () => if current.session.document eq document then modified.set(false))
              case Some(_) => saveCopy(written.bytes)
              case None    => ()
        case Left(error) => interaction.showError(Message.of("dialog.error.title"), error.toMessage)
        case _           => ()
      }: Unit
    }

  private def saveCopy(bytes: Array[Byte])(using I18nRuntime): Unit =
    for
      folder <- location.parent
      name   <- interaction.askText(Message.of("document.saveCopy"), Message.of("document.copyName"), DocumentWindow.copyName(location.name))
    do
      val target = folder / name
      environment.tasks.run { cancel =>
        given Cancel = cancel
        try { environment.content.open(target).close(); true }
        catch case error: com.anjunar.jcommander.domain.VfsException if error.error.isInstanceOf[VfsError.NotFound] => false
      } {
        case Right(exists) =>
          if !exists || interaction.confirm(Message.of("document.replaceTitle"), Message.of("document.replace", "name" -> name)) then
            store(target, bytes, () => ())
        case Left(error) => interaction.showError(Message.of("dialog.error.title"), error.toMessage)
      }: Unit

  private def store(target: Location, bytes: Array[Byte], saved: () => Unit)(using I18nRuntime): Unit =
    environment.tasks.run { cancel =>
      given Cancel = cancel
      environment.content.save(target, bytes)
    } {
      case Right(_) =>
        saved()
        val name = target.name
        notice.set(if target == location then i18n"Saved".resolveNow else i18n"Saved as $name".resolveNow)
      case Left(error) => interaction.showError(Message.of("dialog.error.title"), error.toMessage)
    }: Unit

  private def mayClose(): Boolean =
    !modified.get ||
      interaction.confirm(Message.of("editor.discardTitle"), Message.of("editor.discard", "name" -> location.name))

  /** Saving and printing on the ribbon's File tab. */
  private def fileTab(using I18nRuntime): EditorAddition & RibbonAddition =
    val file     = i18n"File".resolveNow
    val document = i18n"Document".resolveNow
    val saveText = i18n"Save".resolveNow
    new EditorAddition with RibbonAddition:
      override def ribbonItems(parts: EditorParts): Vector[ToolbarItem] =
        Vector(ToolbarAction("save-docx", saveText, () => CommandState(true), () => { save(); Right(()) }))
      override def ribbonTexts(language: String): Map[String, String] = Map("tip.save-docx" -> location.displayString)
      override def ribbon(parts: EditorParts): RibbonFragment =
        def large(id: String) = Column.Tall(new Control.Button(id, ControlSize.Large))
        new RibbonFragment()
          .withTabs(
            new RibbonTab("file", file, Vector(
              new RibbonGroup("document", document, Vector(GroupLayout.of(large("save-docx"), large("print"))), icon = Some("description"))
            )) -> Place.First
          )
          .withIcons(Map("save-docx" -> "description"))

  override protected def onDispose(): Unit =
    loading.foreach(_.cancel())
    pictures.close()
    request.onClosed()

object DocumentWindow:
  private def isSave(event: KeyEvent): Boolean =
    event.getCode == KeyCode.S && event.isShortcutDown && !event.isAltDown && !event.isShiftDown

  /** What a save loses: content that is only shown as a frame goes back into the file unchanged. */
  def lost(losses: Vector[DocxLoss]): Vector[DocxLoss] =
    losses.filter(_.kind != DocxLossKind.PreservedOnly).distinctBy(loss => loss.kind -> loss.what)

  def describe(loss: DocxLoss): Message =
    val key = loss.kind match
      case DocxLossKind.DroppedContent | DocxLossKind.PreservedOnly => "document.loss.content"
      case DocxLossKind.DroppedProperty                             => "document.loss.format"
      case DocxLossKind.DroppedPart                                 => "document.loss.part"
      case DocxLossKind.BrokenReference                             => "document.loss.reference"
    Message.of(key, "what" -> (if loss.count > 1 then s"${loss.what} (${loss.count})" else loss.what))

  /** "Report.docx" becomes "Report (2).docx". */
  def copyName(name: String): String =
    val dot = name.lastIndexOf('.')
    if dot <= 0 then s"$name (2)" else s"${name.substring(0, dot)} (2)${name.substring(dot)}"

/** Holds the editor at the full height and gives it the keyboard. */
private final class DocumentHost(editor: FxDocumentEditor) extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    render(this) {
      vbox {
        addClass("document-host")
        vgrow = Priority.ALWAYS
        DslLayer.child(editor) { vgrow = Priority.ALWAYS }
      }
    }
    // Once the editor stands in its window; before that nothing takes the keyboard.
    Platform.runLater(() => if !editor.isDisposed then editor.focus())

/** A spinner while loading, or why the document cannot be shown. */
private final class DocumentNotice(message: Option[String]) extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    render(this) {
      stackPane {
        addClass("viewer-notice")
        vgrow = Priority.ALWAYS
        message match
          case Some(text) => label(text)()
          case None       => progressIndicator() { addClass("viewer-spinner") }
      }
    }
