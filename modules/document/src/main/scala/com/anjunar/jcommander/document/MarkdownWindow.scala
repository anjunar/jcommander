package com.anjunar.jcommander.document

import com.anjunar.scalaee.ui.component.{AbstractComponent, AbstractCustomComponent}
import com.anjunar.scalaee.ui.dsl.DslLayer.render
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, i18n}
import javafx.beans.value.ObservableValue
import javafx.scene.input.KeyCode
import javafx.scene.layout.Priority

import com.anjunar.jcommander.domain.{Cancel, CancelToken, Message, VfsError}
import com.anjunar.jcommander.spi.Interaction
import com.anjunar.jcommander.ui.CommanderTheme
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.resolveNow
import com.anjunar.jcommander.viewer.*
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.{Property, computed}
import com.anjunar.scalaee.property.javafx.*
import com.anjunar.scalaee.ui.javafx.control.Action
import com.anjunar.scalaee.ui.javafx.control.text.Label.label
import com.anjunar.scalaee.ui.javafx.dsl.EventDsl.onSceneKeyFilter
import com.anjunar.scalaee.ui.javafx.dsl.LayoutConstraintsDsl.vgrow
import com.anjunar.scalaee.ui.javafx.dsl.StyleClassDsl.addClass
import com.anjunar.scalaee.ui.javafx.fx.FxBridgeScope.given
import com.anjunar.scalaee.ui.javafx.fx.ownFx
import com.anjunar.scalaee.ui.javafx.layout.VBox.vbox
import com.anjunar.scalaee.ui.javafx.stage.StageComponent
import com.anjunar.scalaee.ui.javafx.stage.WindowHeader.{headerEnd, headerStart, windowHeader}
import com.anjunar.scalaee.ui.javafx.statement.DynamicComponentRenderer.dynamic
import ember.editor.fxcontrol.FxEditor

/** Opens Markdown files (F4) in Ember's Markdown editor (§10.1). */
@Singleton
class MarkdownContentEditor(environment: ViewerEnvironment, interaction: Interaction) extends ContentEditor:
  override val id = "markdown"
  override def accepts(probe: ContentProbe, limits: ViewerLimits): Option[Int] =
    Option.when(MarkdownText.Extensions.contains(probe.extension) && !probe.binary && probe.size <= MarkdownText.MaxBytes)(80)
  override def open(request: EditRequest): EditorComponent = new MarkdownWindow(environment, interaction, request)

/** A Markdown file as the editor sees it. Front matter is no Markdown: the editor would read its lines as a rule
  * and a heading, so it stays out of the editor and goes back in front of the text as it was.
  */
final case class MarkdownText(frontMatter: String, body: String):
  def withBody(edited: String): String = frontMatter + edited

object MarkdownText:
  val Extensions: Set[String] = Set("md", "markdown")
  val MaxBytes: Long          = 1L << 20

  private val Embedded = """(?i)\]\(\s*<?\s*(?:data|blob):""".r

  def embedsPictures(text: String): Boolean = Embedded.findFirstIn(text).isDefined

  def of(text: String): MarkdownText =
    val end = frontMatterEnd(text)
    MarkdownText(text.substring(0, end), text.substring(end))

  /** Where the text begins after YAML (`---`) or TOML (`+++`) front matter and the empty lines below it. */
  private def frontMatterEnd(text: String): Int =
    def lineEnd(from: Int): Int =
      val at = text.indexOf('\n', from)
      if at < 0 then text.length else at + 1
    def line(from: Int): String = text.substring(from, lineEnd(from)).stripTrailing
    val fences = if text.isEmpty then Set.empty[String] else line(0) match
      case "---" => Set("---", "...")
      case "+++" => Set("+++")
      case _     => Set.empty[String]
    var at = lineEnd(0)
    while fences.nonEmpty && at < text.length && !fences(line(at)) do at = lineEnd(at)
    if fences.isEmpty || at >= text.length then 0
    else
      at = lineEnd(at)
      while at < text.length && line(at).isEmpty do at = lineEnd(at)
      at

/** A Markdown file in its own window. The file is written only after a change, with its encoding, its line
  * separator and its front matter. "Edit source" opens it in the text editor instead.
  */
final class MarkdownWindow(environment: ViewerEnvironment, interaction: Interaction, request: EditRequest)
    extends EditorComponent:
  import request.location

  private val content  = Property(Option.empty[MarkdownHost])
  private val modified = Property(false)
  private val notice   = Property("")
  private val encoding = Property("")
  private var loading  = Option.empty[CancelToken]
  private var file     = EditorText("", TextEncoding.Utf8, System.lineSeparator())
  private var parts    = MarkdownText("", "")
  // The text the file holds; a missing file holds nothing yet.
  private var stored   = ""

  def editor: Option[FxEditor] = content.get.filterNot(_.isDisposed).flatMap(_.editor)
  def isModified: Boolean      = modified.get

  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = environment.language
    ViewerLanguage.key.provide(summon[I18nRuntime])
    val theme = environment.store.state.settings.get.general.get.theme.asObservable
    CommanderTheme.follow(theme)
    StageComponent.onWindowCloseRequest(() => mayClose())
    load(CommanderTheme.lightness(theme))
    render(this) {
      vbox {
        addClass("markdown-window")
        onSceneKeyFilter { event =>
          if event.getCode == KeyCode.S && event.isShortcutDown && !event.isAltDown && !event.isShiftDown then
            save()
            event.consume()
        }
        windowHeader() {
          addClass("app-header")
          headerStart {
            label(location.name) { addClass("window-title") }
            label(modified.asObservable.map[String](changed => if changed then "●" else "")) { addClass("modified-marker") }
          }
          headerEnd {
            ToolbarButtons.text(Action(i18n"Edit source")(editSource()))
            ToolbarButtons.text(Action(i18n"Save")(save()), "Ctrl+S")
          }
        }
        dynamic(content.asObservable.map[AbstractComponent](_.getOrElse(new DocumentNotice(None))))
        val status = computed { (encoding(), notice()) }
        label(status.asObservable.map[String]((label, note) =>
          Seq(location.displayString, label, note).filter(_.nonEmpty).mkString("  ·  ")
        )) { addClass("viewer-status") }
      }
    }

  private def load(light: ObservableValue[java.lang.Boolean])(using I18nRuntime): Unit =
    val limit = environment.limits.editorBytes
    def show(text: EditorText): Unit =
      file = text
      stored = text.text
      parts = MarkdownText.of(text.text)
      encoding.set(text.encoding.label)
      // The editor drops pictures that are embedded in the text. Such a file is edited as text.
      if MarkdownText.embedsPictures(parts.body) then editSource()
      else content.set(Some(new MarkdownHost(parts.body, light, markdown => modified.set(parts.withBody(markdown) != stored))))
    loading = Some(environment.tasks.run { cancel =>
      given Cancel = cancel
      val source = environment.content.open(location)
      try EditorText.decode(source.readAll(limit))
      finally source.close()
    } {
      case Right(text) if !isDisposed                => show(text)
      case Left(VfsError.NotFound(_)) if !isDisposed => show(file)
      case Left(error) if !isDisposed                => interaction.showError(Message.of("dialog.error.title"), error.toMessage)
      case _                                         => ()
    })

  def save()(using I18nRuntime): Unit =
    editor.filter(_ => modified.get).foreach { current =>
      val text  = parts.withBody(current.value.get)
      val bytes = file.encode(text)
      environment.tasks.run { cancel =>
        given Cancel = cancel
        environment.content.save(location, bytes)
      } {
        case Right(_) =>
          stored = text
          if !isDisposed then
            modified.set(editor.exists(now => parts.withBody(now.value.get) != stored))
            notice.set(i18n"Saved".resolveNow)
        case Left(error) => interaction.showError(Message.of("dialog.error.title"), error.toMessage)
      }: Unit
    }

  private def editSource(): Unit =
    if mayClose() then
      StageComponent.closeWindow()(using this)
      request.openAsText()

  private def mayClose(): Boolean =
    !modified.get ||
      interaction.confirm(Message.of("editor.discardTitle"), Message.of("editor.discard", "name" -> location.name))

  override protected def onDispose(): Unit =
    loading.foreach(_.cancel())
    request.onClosed()

/** Ember's Markdown control with the text of one file. What it cannot show without loss, such as raw HTML or a
  * picture of the web, it shows as source.
  */
private final class MarkdownHost(text: String, light: ObservableValue[java.lang.Boolean], changed: String => Unit)
    extends AbstractCustomComponent:
  private var shown = Option.empty[FxEditor]
  def editor: Option[FxEditor] = shown.filterNot(_.isDisposed)

  override def compose(): Unit =
    given AbstractComponent = this
    render(this) {
      vbox {
        addClass("markdown-host")
        vgrow = Priority.ALWAYS
        val control = FxEditor.editor("markdown", standalone = true) {
          FxEditor.value = text
          FxEditor.theme = DocumentColors.markdown(light.getValue)
          vgrow = Priority.ALWAYS
        }
        shown = Some(control)
        val changes = control.value.onChange((_, markdown) => changed(markdown))
        this.own(changes)
        this.ownFx(light.subscribe(now => control.theme = DocumentColors.markdown(now)))
      }
    }
