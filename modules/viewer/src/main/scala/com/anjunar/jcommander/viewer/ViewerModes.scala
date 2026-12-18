package com.anjunar.jcommander.viewer

import com.anjunar.scalaee.ui.component.AbstractComponent
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, RuntimeMessage, i18n, i18nc}
import java.io.ByteArrayInputStream
import java.util.Locale
import javafx.geometry.Pos
import javafx.scene.image.Image
import javafx.scene.layout.Priority

import com.anjunar.jcommander.core.{ContentSource, Tasks}
import com.anjunar.jcommander.domain.{Cancel, CancelToken, VfsError, VfsException}
import com.anjunar.jcommander.presentation.RowFormatting
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.resolveNow
import com.anjunar.scalaee.ui.javafx.fx.FxBridgeScope.given
import com.anjunar.scalaee.ui.javafx.control.container.ScrollPane.{fitToWidth, scrollPane}
import com.anjunar.scalaee.ui.javafx.control.data.{IndexList, LazyTreeSource}
import com.anjunar.scalaee.ui.javafx.control.data.TableView.{
  bindCursorIndex,
  columnPrefWidth,
  columnStyleClass,
  fixedCellSize,
  scrollToRow,
  tableView,
  textColumn
}
import com.anjunar.scalaee.ui.javafx.control.data.TreeView.{lazyTreeView, treeTextCells}
import com.anjunar.scalaee.ui.javafx.control.text.Label.label
import com.anjunar.scalaee.ui.javafx.component.NodeComponent
import com.anjunar.scalaee.ui.javafx.dsl.LayoutConstraintsDsl.vgrow
import com.anjunar.scalaee.ui.javafx.dsl.NodeDsl.requestFocusWhenShown
import com.anjunar.scalaee.ui.javafx.dsl.RegionDsl.{regionHeight, regionWidth}
import com.anjunar.scalaee.ui.javafx.dsl.StyleClassDsl.addClass
import com.anjunar.scalaee.ui.javafx.fx.FxObservables
import com.anjunar.scalaee.ui.javafx.graphics.ImageView.{fitHeight, fitWidth, imageView, preserveRatio}
import com.anjunar.scalaee.ui.javafx.graphics.Text.text
import com.anjunar.scalaee.ui.javafx.graphics.TextFlow.textFlow
import com.anjunar.scalaee.ui.javafx.layout.StackPane.stackPane
import com.anjunar.scalaee.ui.javafx.layout.VBox.vbox
import com.anjunar.scalaee.ui.javafx.richtext.{CodeEditor, Syntax}
import com.anjunar.scalaee.ui.javafx.richtext.CodeEditor.{codeEditable, codeEditor, lineNumbers, syntax}
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty}
import com.anjunar.scalaee.property.javafx.*
import com.anjunar.scalaee.reflection.annotation.reflect

/** Size limits of the modes that read the whole content (§10); the line and hex views have none. */
final case class ViewerLimits(parseBytes: Long, imageBytes: Long, editorBytes: Long)

object ViewerLimits:
  val Default: ViewerLimits = ViewerLimits(32L << 20, 64L << 20, 16L << 20)

/** What a mode needs besides the content: background tasks for searching, the theme setting to follow and
  * whether it means the light theme now.
  */
final case class ViewerContext(
    tasks: Tasks,
    limits: ViewerLimits,
    locale: Locale,
    theme: ReadOnlyProperty[String],
    light: Boolean
)

/** A prepared content in one mode: rendered on the FX thread, built in the background. */
trait ModeView:
  private var focusTarget = Option.empty[NodeComponent[?]]

  def render()(using AbstractComponent, I18nRuntime): Unit
  def status(using I18nRuntime): String = ""
  def close(): Unit = ()

  /** Marks the component that takes the keyboard when the view is shown in the viewer window. */
  protected def focusable[C <: NodeComponent[?]](component: C): C =
    focusTarget = Some(component)
    component

  /** Gives the keyboard to the content, so arrows and paging scroll it right away. */
  def focus(): Unit = focusTarget.filterNot(_.isDisposed).foreach(target => requestFocusWhenShown()(using target))

/** A mode view that can look for text (Ctrl+F in the viewer). */
trait SearchableView:
  /** Moves to the next hit and tells whether there was one. */
  def find(query: String, matchCase: Boolean, backwards: Boolean)(done: Boolean => Unit): Unit

/** A viewer mode (§10): says whether and how well it shows a content and prepares it. */
@reflect
trait ViewerMode:
  def id: String
  def title: RuntimeMessage
  def accepts(probe: ContentProbe, limits: ViewerLimits): Option[Int]
  def open(source: ContentSource, probe: ContentProbe, context: ViewerContext)(using Cancel): ModeView

object ViewerMode:
  /** The modes that accept the probe, best first. */
  def ranked(modes: Seq[ViewerMode], probe: ContentProbe, limits: ViewerLimits): Seq[ViewerMode] =
    modes.flatMap(mode => mode.accepts(probe, limits).map(mode -> _)).sortBy((mode, rank) => (-rank, mode.id)).map(_._1)

  def readText(source: ContentSource, limit: Long)(using Cancel): String =
    if source.size > limit then throw VfsException(VfsError.Unsupported(s"files above ${limit >> 20} MiB"))
    source.readText(limit)

// --- text -------------------------------------------------------------------------------------------

@Singleton
class TextMode extends ViewerMode:
  override val id = "text"
  override def title: RuntimeMessage = i18n"Text"
  override def accepts(probe: ContentProbe, limits: ViewerLimits): Option[Int] =
    Some(if probe.binary then 10 else 50)

  override def open(source: ContentSource, probe: ContentProbe, context: ViewerContext)(using Cancel): ModeView =
    val index  = LineIndex.build(source)
    val reader = new LineReader(source, index)
    new TextModeView(reader, context)

private final class TextModeView(reader: LineReader, context: ViewerContext) extends ModeView, SearchableView:
  private val cursor = Property(0)
  private var search = Option.empty[CancelToken]
  private var reveal: Int => Unit = _ => ()

  override def render()(using AbstractComponent, I18nRuntime): Unit =
    val rows = new IndexList(reader.lineCount)
    focusable(tableView[Integer](rows) { table ?=>
      addClass("viewer-lines")
      fixedCellSize = 21.0
      vgrow = Priority.ALWAYS
      textColumn("", "line", alignment = Pos.CENTER_RIGHT)(i => (i.intValue + 1).toString) {
        columnStyleClass("line-number-column")
        columnPrefWidth(math.max(48.0, reader.lineCount.toString.length * 9.0 + 20))
      }
      textColumn("", "text")(i => reader.line(i.intValue)) {
        columnStyleClass("line-text-column")
        columnPrefWidth(4000.0)
      }
      bindCursorIndex(cursor.asFxIntegerProperty)
      reveal = line => if !table.isDisposed then scrollToRow(math.max(0, line - 3))
    })

  override def status(using I18nRuntime): String =
    val lines    = reader.lineCount
    val encoding = reader.index.encoding.label
    i18n"$lines lines · $encoding".resolveNow

  override def find(query: String, matchCase: Boolean, backwards: Boolean)(done: Boolean => Unit): Unit =
    search.foreach(_.cancel())
    if query.isEmpty then done(false)
    else
      val needle = if matchCase then query else query.toLowerCase(Locale.ROOT)
      val start  = cursor.get
      val count  = reader.lineCount
      search = Some(context.tasks.run { cancel =>
        val order = (1 to count).iterator.map(step => Math.floorMod(start + (if backwards then -step else step), count))
        order.find { line =>
          cancel.check()
          val text = reader.line(line)
          (if matchCase then text else text.toLowerCase(Locale.ROOT)).contains(needle)
        }
      } {
        case Right(Some(line)) =>
          cursor.set(line)
          reveal(line)
          done(true)
        case _ => done(false)
      })

  override def close(): Unit = search.foreach(_.cancel())

// --- hex --------------------------------------------------------------------------------------------

@Singleton
class HexMode extends ViewerMode:
  override val id = "hex"
  override def title: RuntimeMessage = i18n"Hex"
  override def accepts(probe: ContentProbe, limits: ViewerLimits): Option[Int] =
    Some(if probe.binary then 45 else 5)

  override def open(source: ContentSource, probe: ContentProbe, context: ViewerContext)(using Cancel): ModeView =
    val reader = new HexReader(source)
    new ModeView:
      override def render()(using AbstractComponent, I18nRuntime): Unit =
        focusable(tableView[Integer](new IndexList(reader.rowCount)) {
          addClass("viewer-lines"); addClass("viewer-hex")
          fixedCellSize = 21.0
          vgrow = Priority.ALWAYS
          textColumn("", "offset")(i => reader.row(i.intValue)._1) {
            columnStyleClass("line-number-column")
            columnPrefWidth(96.0)
          }
          textColumn("", "bytes")(i => reader.row(i.intValue)._2) { columnPrefWidth(430.0) }
          textColumn("", "chars")(i => reader.row(i.intValue)._3) { columnPrefWidth(180.0) }
        })
      // The frame adds the formatted size; the exact count is what a hex view adds to it.
      override def status(using I18nRuntime): String =
        val bytes = String.format(context.locale, "%,d", java.lang.Long.valueOf(source.size))
        i18n"$bytes bytes".resolveNow

// --- image ------------------------------------------------------------------------------------------

object ImageMode:
  val Extensions: Set[String] = Set("png", "jpg", "jpeg", "gif", "bmp")

@Singleton
class ImageMode extends ViewerMode:
  override val id = "image"
  override def title: RuntimeMessage = i18n"Image"
  override def accepts(probe: ContentProbe, limits: ViewerLimits): Option[Int] =
    Option.when((probe.isImage || ImageMode.Extensions.contains(probe.extension)) && probe.size <= limits.imageBytes)(90)

  override def open(source: ContentSource, probe: ContentProbe, context: ViewerContext)(using Cancel): ModeView =
    val bytes = source.readAll(context.limits.imageBytes)
    val image = new Image(new ByteArrayInputStream(bytes))
    if image.isError then throw VfsException(VfsError.Unsupported(Option(image.getException).map(_.getMessage).getOrElse("image")))
    new ModeView:
      override def render()(using AbstractComponent, I18nRuntime): Unit =
        stackPane { box ?=>
          addClass("viewer-image")
          vgrow = Priority.ALWAYS
          val width  = regionWidth
          val height = regionHeight
          imageView(image) {
            preserveRatio = true
            // Large images shrink into the window; small ones keep their size.
            fitWidth = width.map(w => math.max(1.0, math.min(w.doubleValue - 24, image.getWidth)))
            fitHeight = height.map(h => math.max(1.0, math.min(h.doubleValue - 24, image.getHeight)))
          }
        }
      override def status(using I18nRuntime): String =
        s"${image.getWidth.toInt} × ${image.getHeight.toInt} px · " + RowFormatting.formatBytes(source.size, context.locale)

// --- CSV / TSV --------------------------------------------------------------------------------------

@Singleton
class TableMode extends ViewerMode:
  override val id = "table"
  override def title: RuntimeMessage = i18n"Table"
  override def accepts(probe: ContentProbe, limits: ViewerLimits): Option[Int] =
    Option.when(Set("csv", "tsv").contains(probe.extension) && !probe.binary && probe.size <= limits.parseBytes)(80)

  override def open(source: ContentSource, probe: ContentProbe, context: ViewerContext)(using cancel: Cancel): ModeView =
    val text      = ViewerMode.readText(source, context.limits.parseBytes)
    cancel.check()
    val delimiter = Csv.detectDelimiter(probe.name, text.take(8192))
    val rows      = Csv.parse(text, delimiter, maxRows = 200_000)
    val header    = rows.headOption.getOrElse(Vector.empty)
    val body      = rows.drop(1)
    val columns   = rows.iterator.map(_.size).maxOption.getOrElse(0)
    new ModeView:
      override def render()(using AbstractComponent, I18nRuntime): Unit =
        focusable(tableView(FxObservables.observableList(body*)) {
          addClass("viewer-table")
          vgrow = Priority.ALWAYS
          (0 until columns).foreach { col =>
            textColumn(header.lift(col).filter(_.nonEmpty).getOrElse(s"#${col + 1}"), s"c$col")(row => row.lift(col).getOrElse("")) {
              columnPrefWidth(140.0)
            }
          }
        })
      override def status(using I18nRuntime): String =
        val sep = if delimiter == '\t' then i18nc"Tab"("separator").resolveNow else delimiter.toString
        val rows = body.size
        i18n"$rows rows · $columns columns · separator “$sep”".resolveNow

// --- structure (JSON, XML, YAML, TOML) --------------------------------------------------------------

object StructureMode:
  def parserFor(probe: ContentProbe): Option[String => StructureNode] =
    probe.extension match
      case "json" | "geojson" | "jsonc" | "har" => Some(Json.parse)
      case "xml" | "xsd" | "xsl" | "xslt" | "pom" | "svg" | "plist" | "csproj" | "fxml" => Some(XmlStructure.parse)
      case "yaml" | "yml"                        => Some(YamlStructure.parse)
      case "toml"                                => Some(TomlStructure.parse)
      case _ if probe.headText.startsWith("<?xml") => Some(XmlStructure.parse)
      case _ if probe.headText.startsWith("{") || probe.headText.startsWith("[") => Some(Json.parse)
      case _ => None

@Singleton
class StructureMode extends ViewerMode:
  override val id = "structure"
  override def title: RuntimeMessage = i18n"Structure"
  override def accepts(probe: ContentProbe, limits: ViewerLimits): Option[Int] =
    if probe.binary || probe.size > limits.parseBytes then None
    else StructureMode.parserFor(probe).map(_ => if probe.extension == "svg" then 55 else 75)

  override def open(source: ContentSource, probe: ContentProbe, context: ViewerContext)(using cancel: Cancel): ModeView =
    val parse = StructureMode.parserFor(probe).getOrElse(Json.parse)
    val root  = parse(ViewerMode.readText(source, context.limits.parseBytes))
    cancel.check()
    val nodes = count(root)
    new ModeView:
      override def render()(using AbstractComponent, I18nRuntime): Unit =
        val tree = new LazyTreeSource[StructureNode]:
          override def isLeaf(value: StructureNode): Boolean = value.isLeaf
          override def children(value: StructureNode, deliver: Seq[StructureNode] => Unit): Unit = deliver(value.children)
        focusable(lazyTreeView(root, tree) {
          addClass("viewer-structure")
          vgrow = Priority.ALWAYS
          treeTextCells[StructureNode](_.label)
        })
      override def status(using I18nRuntime): String = i18n"$nodes nodes".resolveNow

  private def count(node: StructureNode): Int = 1 + node.children.iterator.map(count).sum

// --- Markdown and HTML ------------------------------------------------------------------------------

@Singleton
class DocumentMode extends ViewerMode:
  override val id = "document"
  override def title: RuntimeMessage = i18n"Document"
  override def accepts(probe: ContentProbe, limits: ViewerLimits): Option[Int] =
    Option.when(Set("md", "markdown", "mdown", "html", "htm", "xhtml").contains(probe.extension) && !probe.binary &&
      probe.size <= limits.parseBytes)(85)

  override def open(source: ContentSource, probe: ContentProbe, context: ViewerContext)(using Cancel): ModeView =
    val text   = ViewerMode.readText(source, context.limits.parseBytes)
    val blocks = if Set("html", "htm", "xhtml").contains(probe.extension) then HtmlDoc.parse(text) else MarkdownDoc.parse(text)
    new ModeView:
      override def render()(using AbstractComponent, I18nRuntime): Unit =
        focusable(scrollPane {
          addClass("viewer-document")
          fitToWidth = true
          vgrow = Priority.ALWAYS
          vbox {
            addClass("document-body")
            blocks.foreach(block => DocumentMode.renderBlock(block))
          }
        })
      override def status(using I18nRuntime): String =
        val count = blocks.size
        i18n"$count blocks".resolveNow

object DocumentMode:
  def renderBlock(block: DocBlock)(using AbstractComponent): Unit =
    textFlow {
      block.kind match
        case BlockKind.Paragraph     => addClass("doc-paragraph")
        case BlockKind.Heading(level) => addClass("doc-heading"); addClass(s"doc-h${math.min(level, 4)}")
        case BlockKind.Code          => addClass("doc-code")
        case BlockKind.Quote         => addClass("doc-quote")
        case BlockKind.Item(depth, marker) =>
          addClass("doc-item"); addClass(s"doc-depth-${math.min(depth, 4)}")
          if marker.nonEmpty then text(marker + "  ") { addClass("doc-marker") }
        case BlockKind.Rule => addClass("doc-rule")
      block.runs.foreach { run =>
        text(run.text) {
          addClass("doc-run")
          if run.bold then addClass("doc-bold")
          if run.italic then addClass("doc-italic")
          if run.code then addClass("doc-inline-code")
          if run.link.isDefined then addClass("doc-link")
        }
      }
    }

// --- code -------------------------------------------------------------------------------------------

@Singleton
class CodeMode extends ViewerMode:
  override val id = "code"
  override def title: RuntimeMessage = i18n"Code"
  override def accepts(probe: ContentProbe, limits: ViewerLimits): Option[Int] =
    Option.when(!probe.binary && probe.size <= limits.parseBytes && Syntax.forFileName(probe.name).isDefined)(65)

  override def open(source: ContentSource, probe: ContentProbe, context: ViewerContext)(using Cancel): ModeView =
    val text     = ViewerMode.readText(source, context.limits.parseBytes)
    val grammar  = Syntax.forFileName(probe.name).getOrElse(Syntax.Plain)
    // Counted like the text mode: a final line break does not start another line.
    val lines    = text.count(_ == '\n') + (if text.nonEmpty && !text.endsWith("\n") then 1 else 0)
    new ModeView with SearchableView:
      private var editor = Option.empty[CodeEditor]
      override def render()(using AbstractComponent, I18nRuntime): Unit =
        editor = Some(focusable(codeEditor {
          addClass("viewer-code")
          vgrow = Priority.ALWAYS
          syntax = grammar
          codeEditable = false
          lineNumbers = true
        }))
        editor.foreach(_.load(text))
      override def status(using I18nRuntime): String =
        val language = grammar.name
        i18n"$lines lines · $language".resolveNow
      override def find(query: String, matchCase: Boolean, backwards: Boolean)(done: Boolean => Unit): Unit =
        done(editor.exists(_.find(query, matchCase, backwards)))
