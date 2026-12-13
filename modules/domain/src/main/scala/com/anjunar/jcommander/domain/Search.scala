package com.anjunar.jcommander.domain

import java.nio.{ByteBuffer, CharBuffer}
import java.nio.charset.{CodingErrorAction, StandardCharsets}
import java.time.Instant
import java.util.Locale
import java.util.regex.{Pattern, PatternSyntaxException}

/** How the name pattern of a [[SearchRequest]] is read (§11). */
enum PatternSyntax:
  case Glob, Regex

/** Optional criteria beyond the name (§11). Size and date filters are cheap because listings carry
  * them; a content filter reads every file whose name and metadata match.
  */
enum SearchFilter:
  case Size(min: Option[Long] = None, max: Option[Long] = None)
  case Modified(after: Option[Instant] = None, before: Option[Instant] = None)

  /** Files whose text contains `text`; read as UTF-8, case as in the request. */
  case Content(text: String)

/** A file search over the virtual file system, which also covers archives and remote roots (§11).
  *
  * @param pattern  name pattern; several globs may be joined with `;`. A glob without wildcards
  *                 matches names containing it, an empty pattern matches everything.
  * @param excludes globs for names that are neither reported nor descended into (`target`, `.git`).
  * @param maxDepth subfolder levels below `root` to search; `None` is unlimited. Ignored unless
  *                 `recursive`.
  */
final case class SearchRequest(
    root: Location,
    pattern: String,
    syntax: PatternSyntax = PatternSyntax.Glob,
    excludes: Seq[String] = Nil,
    recursive: Boolean = true,
    maxDepth: Option[Int] = None,
    caseSensitive: Boolean = false,
    filters: Seq[SearchFilter] = Nil
)

/** Compiled form of a [[SearchRequest]]: decides which entries are hits and where the walk goes. */
final class SearchMatcher private (
    request: SearchRequest,
    names: Vector[Pattern],
    excludes: Vector[Pattern],
    fullMatch: Boolean
):
  /** Excluded names are neither hits nor searched further. */
  def excluded(name: String): Boolean =
    excludes.exists(_.matcher(name).matches())

  /** Name and metadata; with a content filter only files qualify, and [[contentFinder]] decides. */
  def matches(entry: Entry): Boolean =
    nameMatches(entry.name) && request.filters.forall(accepts(entry, _))

  /** Whether hits must also contain a text, which costs reading each candidate file. */
  val readsContent: Boolean = request.filters.exists {
    case SearchFilter.Content(_) => true
    case _                       => false
  }

  /** A fresh finder for one file's content, if the request filters by content. */
  def contentFinder: Option[TextFinder] =
    request.filters.collectFirst { case SearchFilter.Content(text) => new TextFinder(text, request.caseSensitive) }

  def nameMatches(name: String): Boolean =
    names.isEmpty || names.exists { pattern =>
      val m = pattern.matcher(name)
      if fullMatch then m.matches() else m.find()
    }

  /** Whether a subfolder `depth` levels below the root is searched (its direct children are at 1). */
  def descends(depth: Int): Boolean =
    request.recursive && request.maxDepth.forall(depth <= _)

  private def accepts(entry: Entry, filter: SearchFilter): Boolean = filter match
    case SearchFilter.Size(min, max) =>
      !entry.isDirectory && entry.size.exists(size => min.forall(size >= _) && max.forall(size <= _))
    case SearchFilter.Modified(after, before) =>
      entry.modified.exists(time => after.forall(!time.isBefore(_)) && before.forall(time.isBefore))
    case SearchFilter.Content(_) => !entry.isDirectory

/** Looks for literal text in a byte stream read chunk by chunk. Bytes are decoded as UTF-8 with
  * malformed input replaced, so binary files can be searched too; a match may span chunks.
  */
final class TextFinder(text: String, caseSensitive: Boolean):
  private val pattern =
    Pattern.compile(Pattern.quote(text), if caseSensitive then 0 else Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
  // Case folding may change lengths slightly; twice the text is always enough overlap.
  private val overlap = text.length * 2

  /** Reads with `read` (bytes into the buffer, `-1` at the end) until the text is found. */
  def find(read: ByteBuffer => Int)(using Cancel): Boolean =
    if text.isEmpty then true
    else
      val decoder = StandardCharsets.UTF_8
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
      val bytes = ByteBuffer.allocate(TextFinder.ChunkSize)
      val chars = CharBuffer.allocate(TextFinder.ChunkSize)
      var carry = ""
      var end   = false
      var found = false
      while !found && !end do
        summon[Cancel].check()
        if read(bytes) < 0 then end = true
        bytes.flip()
        decoder.decode(bytes, chars, end)
        if end then decoder.flush(chars)
        bytes.compact()
        chars.flip()
        val window = carry + chars.toString
        chars.clear()
        found = pattern.matcher(window).find()
        carry = window.takeRight(overlap)
      found

object TextFinder:
  final val ChunkSize = 64 * 1024

object SearchMatcher:

  /** Compiles the request; `Left` carries the reason for an invalid pattern. */
  def compile(request: SearchRequest): Either[String, SearchMatcher] =
    val flags = if request.caseSensitive then 0 else Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    def build(regex: String): Pattern = Pattern.compile(regex, flags)
    try
      val names = request.syntax match
        case PatternSyntax.Regex =>
          if request.pattern.isEmpty then Vector.empty else Vector(build(request.pattern))
        case PatternSyntax.Glob =>
          splitList(request.pattern, Set(';')).map(glob => build(globToRegex(asSubstring(glob))))
      val excludes = request.excludes.iterator.map(_.trim).filter(_.nonEmpty).map(glob => build(globToRegex(glob))).toVector
      Right(new SearchMatcher(request, names, excludes, fullMatch = request.syntax == PatternSyntax.Glob))
    catch case e: PatternSyntaxException => Left(e.getDescription)

  /** Splits a typed list such as `target, .git; .idea` at commas and semicolons outside braces. */
  def splitExcludes(raw: String): Vector[String] = splitList(raw, Set(',', ';'))

  /** A glob without any wildcard matches names that contain it. */
  private def asSubstring(glob: String): String =
    if glob.exists(c => c == '*' || c == '?' || c == '[' || c == '{') then glob else s"*$glob*"

  private def splitList(raw: String, separators: Set[Char]): Vector[String] =
    val parts = Vector.newBuilder[String]
    val current = new java.lang.StringBuilder
    var braces = 0
    Option(raw).getOrElse("").foreach { c =>
      if c == '{' then braces += 1
      else if c == '}' then braces = math.max(0, braces - 1)
      if braces == 0 && separators.contains(c) then
        parts += current.toString
        current.setLength(0)
      else current.append(c)
    }
    parts += current.toString
    parts.result().map(_.trim).filter(_.nonEmpty)

  /** Translates a name glob into a regular expression: `*` any run, `?` one character, `[...]` and
    * `[!...]` classes, `{a,b}` alternatives; everything else is literal.
    */
  def globToRegex(glob: String): String =
    val out = new java.lang.StringBuilder
    var i = 0
    var braces = 0
    while i < glob.length do
      val c = glob.charAt(i)
      c match
        case '*' => out.append(".*")
        case '?' => out.append('.')
        case '[' =>
          val close = glob.indexOf(']', i + 2)
          if close < 0 then out.append("\\[")
          else
            val body = glob.substring(i + 1, close)
            val negated = body.startsWith("!") || body.startsWith("^")
            val chars = (if negated then body.drop(1) else body).replace("\\", "\\\\").replace("[", "\\[")
            out.append('[').append(if negated then "^" else "").append(chars).append(']')
            i = close
        case '{' =>
          braces += 1
          out.append("(?:")
        case '}' if braces > 0 =>
          braces -= 1
          out.append(')')
        case ',' if braces > 0 => out.append('|')
        case other =>
          if "\\.^$|+()[]{}".indexOf(other) >= 0 then out.append('\\')
          out.append(other)
      i += 1
    while braces > 0 do
      out.append(')')
      braces -= 1
    out.toString

  /** Display text of the folder holding `hit`, relative to the search `root` (`.` for the root). */
  def place(root: Location, hit: Location): String =
    relativeFolder(root, hit.parent.getOrElse(hit))

  /** Display text of `folder` relative to the search `root` (`.` for the root itself). */
  def relativeFolder(root: Location, folder: Location): String =
    if folder.root != root.root then folder.displayString
    else
      root.path.relativize(folder.path) match
        case Some(relative) if relative.isEmpty => "."
        case Some(relative) =>
          val windows = root.root == RootRef.Local &&
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")
          relative.segments.mkString(if windows then "\\" else "/")
        case None => folder.displayString
