package com.anjunar.jcommander.viewer

import java.nio.ByteBuffer
import java.nio.charset.{Charset, StandardCharsets}
import java.util.Locale
import scala.collection.mutable

import com.anjunar.jcommander.core.{ContentSource, ContentText}
import com.anjunar.jcommander.domain.Cancel

/** What a viewer mode decides on (§10): the name, the size and the first bytes of a content. */
final case class ContentProbe(name: String, size: Long, head: Array[Byte]):
  val extension: String =
    val dot = name.lastIndexOf('.')
    if dot <= 0 || dot == name.length - 1 then "" else name.substring(dot + 1).toLowerCase(Locale.ROOT)

  lazy val binary: Boolean = ContentText.looksBinary(head)

  def startsWith(bytes: Int*): Boolean =
    head.length >= bytes.length && bytes.indices.forall(i => (head(i) & 0xff) == bytes(i))

  def isImage: Boolean =
    startsWith(0x89, 0x50, 0x4e, 0x47) || startsWith(0xff, 0xd8, 0xff) || startsWith(0x47, 0x49, 0x46, 0x38) ||
      startsWith(0x42, 0x4d)

  /** The text as far as the head reaches (for sniffing JSON, XML, HTML). */
  lazy val headText: String = ContentText.decode(head).dropWhile(_.isWhitespace)

/** Text encoding of a content, decided from its byte order mark (UTF-8 without one). */
enum TextEncoding(val charset: Charset, val bom: Array[Byte], val label: String):
  case Utf8    extends TextEncoding(StandardCharsets.UTF_8, Array.emptyByteArray, "UTF-8")
  case Utf8Bom extends TextEncoding(StandardCharsets.UTF_8, Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte), "UTF-8 BOM")
  case Utf16Le extends TextEncoding(StandardCharsets.UTF_16LE, Array(0xff.toByte, 0xfe.toByte), "UTF-16 LE")
  case Utf16Be extends TextEncoding(StandardCharsets.UTF_16BE, Array(0xfe.toByte, 0xff.toByte), "UTF-16 BE")

  def wide: Boolean = this == Utf16Le || this == Utf16Be

  def encode(text: String): Array[Byte] = bom ++ text.getBytes(charset)

object TextEncoding:
  def detect(head: Array[Byte]): TextEncoding =
    values.filter(_.bom.nonEmpty).find(enc => head.length >= enc.bom.length && enc.bom.indices.forall(i => head(i) == enc.bom(i)))
      .getOrElse(Utf8)

/** Text of an editor document: the line separator it came with and its encoding are kept on save. */
final case class EditorText(text: String, encoding: TextEncoding, lineSeparator: String):
  def encode(edited: String): Array[Byte] =
    val normalized = edited.replace("\r\n", "\n")
    encoding.encode(if lineSeparator == "\n" then normalized else normalized.replace("\n", lineSeparator))

object EditorText:
  def decode(bytes: Array[Byte]): EditorText =
    val encoding = TextEncoding.detect(bytes)
    val text     = new String(bytes, encoding.bom.length, bytes.length - encoding.bom.length, encoding.charset)
    val separator = if text.contains("\r\n") then "\r\n" else "\n"
    EditorText(text.replace("\r\n", "\n"), encoding, separator)

/** Start offsets of every line of a content, built by one pass in blocks (§10: very large files). Line
  * starts are kept in a growing `long` array; a wide encoding (UTF-16) counts two bytes per character.
  */
final class LineIndex private (val encoding: TextEncoding, starts: Array[Long], val lineCount: Int, val size: Long):
  def start(line: Int): Long = starts(line)

  /** End of the line's text without its separator. */
  def end(line: Int, source: ContentSource)(using Cancel): Long =
    val next = if line + 1 < lineCount then starts(line + 1) else size
    if line + 1 < lineCount then
      val unit = if encoding.wide then 2 else 1
      val tail = source.readBytes(math.max(start(line), next - 2 * unit), (2 * unit).toInt min (next - start(line)).toInt)
      val text = new String(tail, encoding.charset)
      next - (if text.endsWith("\r\n") then 2 * unit else unit)
    else next

object LineIndex:
  val BlockSize: Int = 1 << 20

  def build(source: ContentSource, onProgress: Long => Unit = _ => ())(using cancel: Cancel): LineIndex =
    val encoding = TextEncoding.detect(source.head(4))
    val wide     = encoding.wide
    var starts   = new Array[Long](1024)
    var count    = 1
    starts(0) = encoding.bom.length.toLong
    val buffer = ByteBuffer.allocate(BlockSize)
    var position = 0L
    val size = source.size
    while position < size do
      cancel.check()
      buffer.clear()
      val read = source.read(position, buffer)
      if read <= 0 then position = size
      else
        val bytes = buffer.array()
        var i = 0
        while i < read do
          val newline =
            if wide then
              val absolute = position + i
              // Code units start at the BOM's end, so only even offsets begin a character.
              (absolute % 2 == 0) && i + 1 < read && (
                (encoding == TextEncoding.Utf16Le && bytes(i) == '\n' && bytes(i + 1) == 0) ||
                  (encoding == TextEncoding.Utf16Be && bytes(i) == 0 && bytes(i + 1) == '\n')
              )
            else bytes(i) == '\n'
          if newline then
            if count == starts.length then starts = java.util.Arrays.copyOf(starts, starts.length * 2)
            starts(count) = position + i + (if wide then 2 else 1)
            count += 1
          i += 1
        position += (if wide && read % 2 == 1 then read - 1 else read)
        onProgress(position)
    // A trailing newline does not open another line.
    if count > 1 && starts(count - 1) >= size then count -= 1
    new LineIndex(encoding, starts, count, size)

/** Reads lines through a [[LineIndex]] and keeps recently read blocks of lines. */
final class LineReader(source: ContentSource, val index: LineIndex, maxLineChars: Int = 4000):
  private val BlockLines = 256
  private val cache = new java.util.LinkedHashMap[Int, Array[String]](32, 0.75f, true):
    override def removeEldestEntry(eldest: java.util.Map.Entry[Int, Array[String]]): Boolean = size() > 64

  def lineCount: Int = index.lineCount

  def line(number: Int): String =
    if number < 0 || number >= index.lineCount then ""
    else
      val block = number / BlockLines
      val lines = cache.synchronized(Option(cache.get(block))).getOrElse {
        val loaded = loadBlock(block)
        cache.synchronized(cache.put(block, loaded))
        loaded
      }
      lines(number - block * BlockLines)

  private def loadBlock(block: Int): Array[String] =
    given Cancel = Cancel.Uncancelled
    val first = block * BlockLines
    val last  = math.min(index.lineCount, first + BlockLines)
    val from  = index.start(first)
    val until = if last < index.lineCount then index.start(last) else index.size
    val limit = math.min(until - from, 64L * 1024 * 1024).toInt
    val text  = new String(source.readBytes(from, limit), index.encoding.charset)
    val parts = text.split("\n", -1)
    Array.tabulate(last - first) { i =>
      val raw  = if i < parts.length then parts(i) else ""
      val line = if raw.endsWith("\r") then raw.dropRight(1) else raw
      val clean = line.replace('\t', ' ')
      if clean.length > maxLineChars then clean.take(maxLineChars) + " …" else clean
    }

/** Hex dump rows of 16 bytes: offset, bytes and their printable characters. */
object HexFormat:
  val RowBytes = 16

  def rowCount(size: Long): Long = (size + RowBytes - 1) / RowBytes

  def row(offset: Long, bytes: Array[Byte]): (String, String, String) =
    val hex = new StringBuilder(RowBytes * 3)
    val text = new StringBuilder(RowBytes)
    var i = 0
    while i < RowBytes do
      if i < bytes.length then
        val b = bytes(i) & 0xff
        hex.append(Character.forDigit(b >> 4, 16).toUpper).append(Character.forDigit(b & 0xf, 16).toUpper)
        text.append(if b >= 0x20 && b < 0x7f then b.toChar else '.')
      else hex.append("  ")
      if i < RowBytes - 1 then hex.append(if i == 7 then "  " else " ")
      i += 1
    (f"$offset%08X", hex.toString, text.toString)

/** Reads hex rows in blocks and keeps the recent ones. */
final class HexReader(source: ContentSource):
  private val BlockRows = 512
  private val cache = new java.util.LinkedHashMap[Long, Array[Byte]](16, 0.75f, true):
    override def removeEldestEntry(eldest: java.util.Map.Entry[Long, Array[Byte]]): Boolean = size() > 32

  val rowCount: Int = math.min(HexFormat.rowCount(source.size), Int.MaxValue.toLong).toInt

  def row(index: Int): (String, String, String) =
    val block = index.toLong / BlockRows
    val bytes = cache.synchronized(Option(cache.get(block))).getOrElse {
      given Cancel = Cancel.Uncancelled
      val loaded = source.readBytes(block * BlockRows * HexFormat.RowBytes, BlockRows * HexFormat.RowBytes)
      cache.synchronized(cache.put(block, loaded))
      loaded
    }
    val from = ((index.toLong - block * BlockRows) * HexFormat.RowBytes).toInt
    HexFormat.row(index.toLong * HexFormat.RowBytes, bytes.slice(from, from + HexFormat.RowBytes))

/** CSV and TSV after RFC 4180: quoted fields may hold separators, quotes (doubled) and line breaks. */
object Csv:
  def detectDelimiter(name: String, sample: String): Char =
    if name.toLowerCase(Locale.ROOT).endsWith(".tsv") then '\t'
    else
      val firstLine = sample.linesIterator.take(5).toVector
      Seq(',', ';', '\t', '|').maxBy(d => firstLine.map(_.count(_ == d)).filter(_ > 0).minOption.getOrElse(0))

  def parse(text: String, delimiter: Char, maxRows: Int = Int.MaxValue): Vector[Vector[String]] =
    val rows  = Vector.newBuilder[Vector[String]]
    var row   = Vector.newBuilder[String]
    val field = new StringBuilder
    var quoted = false
    var count = 0
    var i = 0
    var rowHasContent = false
    def endField(): Unit =
      row += field.toString
      field.clear()
    def endRow(): Unit =
      endField()
      val built = row.result()
      if rowHasContent || built.exists(_.nonEmpty) then
        rows += built
        count += 1
      row = Vector.newBuilder[String]
      rowHasContent = false
    while i < text.length && count < maxRows do
      val c = text.charAt(i)
      if quoted then
        if c == '"' then
          if i + 1 < text.length && text.charAt(i + 1) == '"' then
            field.append('"')
            i += 1
          else quoted = false
        else field.append(c)
      else if c == '"' && field.isEmpty then
        quoted = true
        rowHasContent = true
      else if c == delimiter then
        endField()
        rowHasContent = true
      else if c == '\n' then endRow()
      else if c != '\r' then field.append(c)
      i += 1
    if (field.nonEmpty || rowHasContent) && count < maxRows then endRow()
    rows.result()

/** A node of the structure view: a key (or index), the value of a leaf and the children of a container. */
final case class StructureNode(key: String, value: String, children: Vector[StructureNode] = Vector.empty):
  def isLeaf: Boolean = children.isEmpty
  def label: String =
    if value.isEmpty then key
    else if key.isEmpty then value
    else s"$key: $value"

/** Small JSON reader that keeps the order of object members. */
object Json:
  final class ParseError(message: String, val position: Int) extends RuntimeException(s"$message at $position")

  def parse(text: String): StructureNode =
    val parser = new Parser(text)
    val node = parser.value("")
    parser.skip()
    if parser.pos < text.length then throw ParseError("unexpected content", parser.pos)
    node

  private final class Parser(text: String):
    var pos = 0
    def skip(): Unit = while pos < text.length && text.charAt(pos).isWhitespace do pos += 1
    private def expect(c: Char): Unit =
      skip()
      if pos >= text.length || text.charAt(pos) != c then throw ParseError(s"'$c' expected", pos)
      pos += 1

    def value(key: String): StructureNode =
      skip()
      if pos >= text.length then throw ParseError("value expected", pos)
      text.charAt(pos) match
        case '{' =>
          pos += 1
          val members = Vector.newBuilder[StructureNode]
          var size = 0
          skip()
          if pos < text.length && text.charAt(pos) == '}' then pos += 1
          else
            var more = true
            while more do
              skip()
              val name = string()
              expect(':')
              members += value(name)
              size += 1
              skip()
              if pos < text.length && text.charAt(pos) == ',' then pos += 1
              else
                expect('}')
                more = false
          StructureNode(key, if size == 0 then "{}" else s"{$size}", members.result())
        case '[' =>
          pos += 1
          val items = Vector.newBuilder[StructureNode]
          var index = 0
          skip()
          if pos < text.length && text.charAt(pos) == ']' then pos += 1
          else
            var more = true
            while more do
              items += value(s"[$index]")
              index += 1
              skip()
              if pos < text.length && text.charAt(pos) == ',' then pos += 1
              else
                expect(']')
                more = false
          StructureNode(key, if index == 0 then "[]" else s"[$index]", items.result())
        case '"' => StructureNode(key, "\"" + string() + "\"")
        case _ =>
          val start = pos
          while pos < text.length && !",]} \t\r\n".contains(text.charAt(pos)) do pos += 1
          val literal = text.substring(start, pos)
          if literal == "true" || literal == "false" || literal == "null" || literal.toDoubleOption.isDefined then
            StructureNode(key, literal)
          else throw ParseError(s"invalid literal '$literal'", start)

    def string(): String =
      skip()
      if pos >= text.length || text.charAt(pos) != '"' then throw ParseError("string expected", pos)
      pos += 1
      val out = new StringBuilder
      var done = false
      while !done do
        if pos >= text.length then throw ParseError("unterminated string", pos)
        val c = text.charAt(pos)
        pos += 1
        c match
          case '"' => done = true
          case '\\' =>
            if pos >= text.length then throw ParseError("unterminated escape", pos)
            val e = text.charAt(pos)
            pos += 1
            e match
              case 'n' => out.append('\n')
              case 't' => out.append('\t')
              case 'r' => out.append('\r')
              case 'b' => out.append('\b')
              case 'f' => out.append('\f')
              case 'u' =>
                if pos + 4 > text.length then throw ParseError("short unicode escape", pos)
                out.append(Integer.parseInt(text.substring(pos, pos + 4), 16).toChar)
                pos += 4
              case other => out.append(other)
          case other => out.append(other)
      out.toString

/** XML as a tree of elements; attributes and text become leaves. External entities stay off (§12.6). */
object XmlStructure:
  def parse(text: String): StructureNode =
    val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance()
    factory.setNamespaceAware(false)
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
    factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
    factory.setXIncludeAware(false)
    factory.setExpandEntityReferences(false)
    val builder = factory.newDocumentBuilder()
    builder.setErrorHandler(null)
    val document = builder.parse(new org.xml.sax.InputSource(new java.io.StringReader(text)))
    element(document.getDocumentElement)

  private def element(node: org.w3c.dom.Element): StructureNode =
    val attributes = node.getAttributes
    val attrNodes = (0 until attributes.getLength).map { i =>
      val attr = attributes.item(i)
      StructureNode("@" + attr.getNodeName, attr.getNodeValue)
    }
    val children = node.getChildNodes
    val childNodes = (0 until children.getLength).flatMap { i =>
      children.item(i) match
        case child: org.w3c.dom.Element => Some(element(child))
        case text: org.w3c.dom.CharacterData if !text.isInstanceOf[org.w3c.dom.Comment] && text.getData.trim.nonEmpty =>
          Some(StructureNode("", text.getData.trim))
        case _ => None
    }
    val all = (attrNodes ++ childNodes).toVector
    all match
      case Vector(StructureNode("", value, _)) => StructureNode(s"<${node.getTagName}>", value)
      case _                                   => StructureNode(s"<${node.getTagName}>", "", all)

/** YAML documents through snakeyaml-engine; mappings keep their order. */
object YamlStructure:
  def parse(text: String): StructureNode =
    val settings = org.snakeyaml.engine.v2.api.LoadSettings.builder().setAllowDuplicateKeys(true).build()
    val load = new org.snakeyaml.engine.v2.api.Load(settings)
    val documents = load.loadAllFromString(text).iterator()
    val nodes = Vector.newBuilder[StructureNode]
    var index = 0
    while documents.hasNext do
      nodes += convert(if index == 0 then "" else s"--- $index", documents.next())
      index += 1
    nodes.result() match
      case Vector(single) => single
      case many           => StructureNode("", s"${many.size} documents", many)

  private def convert(key: String, value: Any): StructureNode = value match
    case map: java.util.Map[?, ?] =>
      val entries = map.entrySet().iterator()
      val children = Vector.newBuilder[StructureNode]
      while entries.hasNext do
        val entry = entries.next()
        children += convert(String.valueOf(entry.getKey), entry.getValue)
      StructureNode(key, s"{${map.size}}", children.result())
    case list: java.util.List[?] =>
      StructureNode(key, s"[${list.size}]", Vector.tabulate(list.size)(i => convert(s"[$i]", list.get(i))))
    case null => StructureNode(key, "null")
    case other => StructureNode(key, String.valueOf(other))

/** TOML tables and key/value pairs (basic form: `[table]`, `[[array]]`, `key = value`). */
object TomlStructure:
  def parse(text: String): StructureNode =
    final class Table(val name: String):
      val children = mutable.ArrayBuffer.empty[Either[StructureNode, Table]]
      def node: StructureNode =
        StructureNode(name, "", children.iterator.map {
          case Left(leaf)  => leaf
          case Right(table) => table.node
        }.toVector)
    val root = new Table("")
    var current = root
    def tableAt(path: Seq[String], append: Boolean): Table =
      var table = root
      path.zipWithIndex.foreach { (segment, i) =>
        val last = i == path.size - 1
        val existing = table.children.collectFirst { case Right(child) if child.name == segment && !(last && append) => child }
        table = existing.getOrElse {
          val created = new Table(segment)
          table.children += Right(created)
          created
        }
      }
      table
    text.linesIterator.zipWithIndex.foreach { (raw, number) =>
      val line = stripComment(raw).trim
      if line.startsWith("[[") && line.endsWith("]]") then
        current = tableAt(splitKey(line.drop(2).dropRight(2)), append = true)
      else if line.startsWith("[") && line.endsWith("]") then
        current = tableAt(splitKey(line.drop(1).dropRight(1)), append = false)
      else if line.nonEmpty then
        val eq = line.indexOf('=')
        if eq <= 0 then throw IllegalArgumentException(s"line ${number + 1}: key = value expected")
        current.children += Left(StructureNode(line.substring(0, eq).trim.stripPrefix("\"").stripSuffix("\""), line.substring(eq + 1).trim))
    }
    root.node

  private def splitKey(key: String): Seq[String] = key.split('.').map(_.trim.stripPrefix("\"").stripSuffix("\"")).toSeq

  private def stripComment(line: String): String =
    var quoted = false
    var i = 0
    while i < line.length do
      val c = line.charAt(i)
      if c == '"' then quoted = !quoted
      else if c == '#' && !quoted then return line.substring(0, i)
      i += 1
    line

/** Reduced document for Markdown and HTML (§10): blocks of styled runs, shown in a `TextFlow`. */
final case class Run(text: String, bold: Boolean = false, italic: Boolean = false, code: Boolean = false, link: Option[String] = None)

enum BlockKind:
  case Paragraph
  case Heading(level: Int)
  case Code
  case Quote
  case Item(depth: Int, marker: String)
  case Rule

final case class DocBlock(kind: BlockKind, runs: Vector[Run])

object MarkdownDoc:
  import org.commonmark.node as md

  def parse(text: String): Vector[DocBlock] =
    val document = org.commonmark.parser.Parser.builder().build().parse(text)
    val blocks = Vector.newBuilder[DocBlock]
    def runsOf(node: md.Node, bold: Boolean, italic: Boolean, link: Option[String], out: mutable.ArrayBuffer[Run]): Unit =
      var child = node.getFirstChild
      while child != null do
        child match
          case t: md.Text         => out += Run(t.getLiteral, bold, italic, link = link)
          case c: md.Code         => out += Run(c.getLiteral, bold, italic, code = true, link = link)
          case _: md.SoftLineBreak => out += Run(" ", bold, italic, link = link)
          case _: md.HardLineBreak => out += Run("\n", bold, italic, link = link)
          case e: md.Emphasis     => runsOf(e, bold, true, link, out)
          case s: md.StrongEmphasis => runsOf(s, true, italic, link, out)
          case l: md.Link         => runsOf(l, bold, italic, Some(l.getDestination), out)
          case i: md.Image        => out += Run(s"[${Option(i.getTitle).getOrElse(i.getDestination)}]", bold, true)
          case h: md.HtmlInline   => ()
          case other              => runsOf(other, bold, italic, link, out)
        child = child.getNext
    def inlineRuns(node: md.Node): Vector[Run] =
      val out = mutable.ArrayBuffer.empty[Run]
      runsOf(node, false, false, None, out)
      out.toVector
    def visit(node: md.Node, depth: Int, quote: Boolean): Unit =
      var child = node.getFirstChild
      while child != null do
        child match
          case h: md.Heading       => blocks += DocBlock(BlockKind.Heading(h.getLevel), inlineRuns(h))
          case p: md.Paragraph     => blocks += DocBlock(if quote then BlockKind.Quote else BlockKind.Paragraph, inlineRuns(p))
          case f: md.FencedCodeBlock => blocks += DocBlock(BlockKind.Code, Vector(Run(f.getLiteral.stripSuffix("\n"), code = true)))
          case c: md.IndentedCodeBlock => blocks += DocBlock(BlockKind.Code, Vector(Run(c.getLiteral.stripSuffix("\n"), code = true)))
          case _: md.ThematicBreak => blocks += DocBlock(BlockKind.Rule, Vector.empty)
          case q: md.BlockQuote    => visit(q, depth, quote = true)
          case list: md.ListBlock =>
            var item = list.getFirstChild
            var number = list match
              case ordered: md.OrderedList => Option(ordered.getMarkerStartNumber).map(_.intValue).getOrElse(1)
              case _                       => 0
            while item != null do
              val marker = list match
                case _: md.OrderedList => s"$number."
                case _                 => "•"
              number += 1
              // The first paragraph carries the marker; nested blocks follow one level deeper.
              val first = item.getFirstChild
              first match
                case p: md.Paragraph => blocks += DocBlock(BlockKind.Item(depth, marker), inlineRuns(p))
                case _               => blocks += DocBlock(BlockKind.Item(depth, marker), Vector.empty)
              var rest = if first != null then first.getNext else null
              while rest != null do
                rest match
                  case nested: md.ListBlock =>
                    val holder = new md.Document
                    val copy = rest
                    rest = rest.getNext
                    holder.appendChild(copy)
                    visit(holder, depth + 1, quote)
                  case p: md.Paragraph =>
                    blocks += DocBlock(BlockKind.Item(depth + 1, ""), inlineRuns(p))
                    rest = rest.getNext
                  case other =>
                    rest = rest.getNext
              item = item.getNext
          case html: md.HtmlBlock => blocks ++= HtmlDoc.parse(html.getLiteral)
          case other => visit(other, depth, quote)
        child = child.getNext
    visit(document, 0, quote = false)
    blocks.result()

object HtmlDoc:
  import org.jsoup.nodes as js

  /** Reduces HTML to blocks: scripts, styles and forms are dropped, links keep their target. */
  def parse(html: String): Vector[DocBlock] =
    val document = org.jsoup.Jsoup.parse(html)
    document.select("script, style, noscript, iframe, object, embed, form, svg").remove()
    val blocks = Vector.newBuilder[DocBlock]
    val pending = mutable.ArrayBuffer.empty[Run]
    var listDepth = -1
    def flush(kind: BlockKind): Unit =
      val runs = normalize(pending.toVector)
      if runs.exists(_.text.trim.nonEmpty) then blocks += DocBlock(kind, runs)
      pending.clear()
    def inlineRuns(node: js.Node, bold: Boolean, italic: Boolean, code: Boolean, link: Option[String]): Unit =
      node match
        case text: js.TextNode => pending += Run(if code then text.getWholeText else text.text(), bold, italic, code, link)
        case element: js.Element =>
          element.tagName match
            case "br" => pending += Run("\n", bold, italic, code, link)
            case "b" | "strong" => element.childNodes().forEach(c => inlineRuns(c, true, italic, code, link))
            case "i" | "em"     => element.childNodes().forEach(c => inlineRuns(c, bold, true, code, link))
            case "code" | "kbd" | "tt" => element.childNodes().forEach(c => inlineRuns(c, bold, italic, true, link))
            case "a" => element.childNodes().forEach(c => inlineRuns(c, bold, italic, code, Option(element.absUrl("href")).filter(_.nonEmpty).orElse(Option(element.attr("href")).filter(_.nonEmpty))))
            case "img" => pending += Run(s"[${Option(element.attr("alt")).filter(_.nonEmpty).getOrElse("image")}]", bold, true)
            case _ => block(element)
        case _ => ()
    def block(element: js.Element): Unit =
      element.tagName match
        case h if h.length == 2 && h.head == 'h' && h(1).isDigit =>
          flush(BlockKind.Paragraph)
          element.childNodes().forEach(c => inlineRuns(c, false, false, false, None))
          flush(BlockKind.Heading(h(1).asDigit))
        case "pre" =>
          flush(BlockKind.Paragraph)
          blocks += DocBlock(BlockKind.Code, Vector(Run(element.wholeText().stripSuffix("\n"), code = true)))
        case "hr" =>
          flush(BlockKind.Paragraph)
          blocks += DocBlock(BlockKind.Rule, Vector.empty)
        case "ul" | "ol" =>
          flush(BlockKind.Paragraph)
          listDepth += 1
          var number = 1
          element.children().forEach { child =>
            if child.tagName == "li" then
              child.childNodes().forEach(c => inlineRuns(c, false, false, false, None))
              flush(BlockKind.Item(listDepth, if element.tagName == "ol" then s"$number." else "•"))
              number += 1
            else block(child)
          }
          listDepth -= 1
        case "blockquote" =>
          flush(BlockKind.Paragraph)
          element.childNodes().forEach(c => inlineRuns(c, false, true, false, None))
          flush(BlockKind.Quote)
        case "p" | "div" | "section" | "article" | "header" | "footer" | "main" | "nav" | "aside" | "table" | "tr" |
            "body" | "html" | "dl" | "dt" | "dd" | "figure" | "figcaption" | "li" =>
          flush(BlockKind.Paragraph)
          element.childNodes().forEach(c => inlineRuns(c, false, false, false, None))
          flush(BlockKind.Paragraph)
        case "td" | "th" =>
          element.childNodes().forEach(c => inlineRuns(c, element.tagName == "th", false, false, None))
          pending += Run("  ")
        case "head" | "title" => ()
        case _ => element.childNodes().forEach(c => inlineRuns(c, false, false, false, None))
    block(document.body())
    flush(BlockKind.Paragraph)
    blocks.result()

  /** Collapses whitespace between runs the way a browser would, outside of code. */
  private def normalize(runs: Vector[Run]): Vector[Run] =
    val out = mutable.ArrayBuffer.empty[Run]
    var lastSpace = true
    runs.foreach { run =>
      if run.code || run.text == "\n" then
        out += run
        lastSpace = run.text == "\n"
      else
        val collapsed = run.text.replaceAll("\\s+", " ")
        val text = if lastSpace then collapsed.stripLeading() else collapsed
        if text.nonEmpty then
          out += run.copy(text = text)
          lastSpace = text.endsWith(" ")
    }
    out.toVector
