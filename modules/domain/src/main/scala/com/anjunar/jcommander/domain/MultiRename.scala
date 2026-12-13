package com.anjunar.jcommander.domain

import java.time.{Instant, ZoneId}
import java.util.Locale
import java.util.regex.{Matcher, Pattern, PatternSyntaxException}

/** How the multi-rename changes the case of the new names. */
enum CaseChange:
  case Keep, Lower, Upper, Title

/** The form of the multi-rename ("Mehrfach-Umbenennen"): a pattern for the name and one for the
  * extension, an optional search and replace over the result, the case and the counter.
  *
  * Placeholders: `[N]` the name without extension, `[N2-5]` its characters 2 to 5, `[N3]` the third
  * one, `[N2-]` from the second to the end; `[E]` the extension, with the same ranges; `[C]` the
  * counter; `[P]` the name of the folder; `[Y]` `[M]` `[D]` `[h]` `[m]` `[s]` the parts of the date
  * the entry was modified. `[[` and `]]` write a bracket.
  */
final case class RenameRule(
    name: String = "[N]",
    extension: String = "[E]",
    search: String = "",
    replace: String = "",
    regex: Boolean = false,
    matchCase: Boolean = false,
    caseChange: CaseChange = CaseChange.Keep,
    counterStart: Long = 1L,
    counterStep: Long = 1L,
    counterDigits: Int = 1
)

/** Why a new name cannot be used. */
enum RenameProblem:
  case Empty, Invalid, Duplicate, Exists

/** The new name of one entry, and what is wrong with it. */
final case class RenamePreview(entry: Entry, newName: String, problem: Option[RenameProblem]):
  def changed: Boolean = newName != entry.name

object MultiRename:

  private enum Token:
    case Text(value: String)
    case Name(from: Int, to: Option[Int])
    case Extension(from: Int, to: Option[Int])
    case Counter
    case Parent
    case Date(field: Char)

  /** Characters Windows does not allow in names; other systems only forbid the slash. */
  private val windowsForbidden = "<>:\"|?*"

  private val RangePlaceholder = """([NnEe])(?:(\d+)(?:-(\d*))?)?""".r

  /** The name of `entry` and its extension: a folder or a dot file has no extension. */
  def split(entry: Entry): (String, String) =
    val dot = entry.name.lastIndexOf('.')
    if entry.isDirectory || dot <= 0 || dot == entry.name.length - 1 then (entry.name, "")
    else (entry.name.substring(0, dot), entry.name.substring(dot + 1))

  /** The new names of `entries` (in their order, which numbers the counter) and their problems.
    *
    * @param folder     name of the folder the entries are in, for `[P]`
    * @param existing   names of everything in that folder, renamed or not
    * @param windows    whether Windows' rules for names apply
    * @param ignoreCase whether the file system treats names that differ in case as the same
    */
  def preview(
      entries: Seq[Entry],
      rule: RenameRule,
      folder: String,
      existing: Iterable[String],
      windows: Boolean,
      ignoreCase: Boolean,
      zone: ZoneId = ZoneId.systemDefault()
  ): Either[Message, Vector[RenamePreview]] =
    for
      nameTokens      <- parse(rule.name)
      extensionTokens <- parse(rule.extension)
      replacing       <- replacer(rule)
      names <- newNames(entries, rule, folder, zone, nameTokens, extensionTokens, replacing)
    yield
      val key: String => String = if ignoreCase then _.toLowerCase(Locale.ROOT) else identity
      val renamed  = entries.iterator.map(entry => key(entry.name)).toSet
      val occupied = existing.iterator.map(key).filterNot(renamed.contains).toSet
      val counts   = names.groupMapReduce(key)(_ => 1)(_ + _)
      entries.toVector.zip(names).map { (entry, newName) =>
        // A name that stays is fine as it is, unless another entry wants it too.
        val problem =
          if newName == entry.name then Option.when(counts(key(newName)) > 1)(RenameProblem.Duplicate)
          else if newName.isEmpty then Some(RenameProblem.Empty)
          else if !valid(newName, windows) then Some(RenameProblem.Invalid)
          else if counts(key(newName)) > 1 then Some(RenameProblem.Duplicate)
          else if newName != entry.name && occupied.contains(key(newName)) then Some(RenameProblem.Exists)
          else None
        RenamePreview(entry, newName, problem)
      }

  private def newNames(
      entries: Seq[Entry],
      rule: RenameRule,
      folder: String,
      zone: ZoneId,
      nameTokens: Vector[Token],
      extensionTokens: Vector[Token],
      replacing: String => String
  ): Either[Message, Vector[String]] =
    try
      Right(entries.toVector.zipWithIndex.map { (entry, index) =>
        val (base, ext) = split(entry)
        def expand(tokens: Vector[Token]) = tokens.iterator.map {
          case Token.Text(value)         => value
          case Token.Name(from, to)      => slice(base, from, to)
          case Token.Extension(from, to) => slice(ext, from, to)
          case Token.Counter             => counter(rule, index)
          case Token.Parent              => folder
          case Token.Date(field)         => date(entry.modified, field, zone)
        }.mkString
        val newBase = expand(nameTokens)
        val newExt  = expand(extensionTokens)
        val joined  = if newExt.isEmpty then newBase else s"$newBase.$newExt"
        changeCase(replacing(joined), rule.caseChange)
      })
    catch
      // A group the replacement refers to that the expression does not have shows up only when replacing.
      case e @ (_: IllegalArgumentException | _: IndexOutOfBoundsException) =>
        Left(Message.of("rename.invalidRegex", "reason" -> Option(e.getMessage).getOrElse(e.getClass.getSimpleName)))

  /** Whether `name` can name an entry. */
  def valid(name: String, windows: Boolean): Boolean =
    name.nonEmpty && name != "." && name != ".." &&
      !name.exists(c => c == '/' || c == '\\' || c == '\u0000') &&
      (!windows || (!name.exists(c => c < ' ' || windowsForbidden.indexOf(c) >= 0) && !name.endsWith(".") && !name.endsWith(" ")))

  /** The placeholders a pattern uses, or what is wrong with it. */
  private def parse(pattern: String): Either[Message, Vector[Token]] =
    val tokens = Vector.newBuilder[Token]
    val text   = new StringBuilder
    def flush(): Unit =
      if text.nonEmpty then
        tokens += Token.Text(text.toString)
        text.clear()
    var i = 0
    var error = Option.empty[Message]
    while error.isEmpty && i < pattern.length do
      val c = pattern.charAt(i)
      if c == '[' && pattern.startsWith("[[", i) then
        text += '['
        i += 2
      else if c == ']' && pattern.startsWith("]]", i) then
        text += ']'
        i += 2
      else if c == '[' then
        val end = pattern.indexOf(']', i + 1)
        if end < 0 then error = Some(Message.of("rename.unclosed"))
        else
          placeholder(pattern.substring(i + 1, end)) match
            case Some(token) =>
              flush()
              tokens += token
            case None => error = Some(Message.of("rename.unknownPlaceholder", "placeholder" -> pattern.substring(i, end + 1)))
          i = end + 1
      else
        text += c
        i += 1
    flush()
    error.toLeft(tokens.result())

  private def placeholder(body: String): Option[Token] = body match
    case RangePlaceholder(kind, from, to) =>
      val range =
        if from == null then (1, None)
        else if to == null then (from.toInt, Some(from.toInt))
        else (from.toInt, Option.when(to.nonEmpty)(to.toInt))
      Option.when(range._1 >= 1 && range._2.forall(_ >= range._1)) {
        if kind.equalsIgnoreCase("N") then Token.Name(range._1, range._2) else Token.Extension(range._1, range._2)
      }
    case "C" | "c" => Some(Token.Counter)
    case "P" | "p" => Some(Token.Parent)
    case "Y" | "y" => Some(Token.Date('Y'))
    case "M"       => Some(Token.Date('M'))
    case "D" | "d" => Some(Token.Date('D'))
    case "h" | "H" => Some(Token.Date('h'))
    case "m"       => Some(Token.Date('m'))
    case "s" | "S" => Some(Token.Date('s'))
    case _         => None

  private def slice(value: String, from: Int, to: Option[Int]): String =
    val start = math.min(from - 1, value.length)
    val end   = math.min(to.getOrElse(value.length), value.length)
    if end <= start then "" else value.substring(start, end)

  private def counter(rule: RenameRule, index: Int): String =
    val value  = rule.counterStart + index.toLong * rule.counterStep
    val digits = math.max(1, math.min(rule.counterDigits, 18))
    val padded = math.abs(value).toString.reverse.padTo(digits, '0').reverse
    if value < 0 then s"-$padded" else padded

  private def date(modified: Option[Instant], field: Char, zone: ZoneId): String =
    modified.fold("") { instant =>
      val at = instant.atZone(zone)
      field match
        case 'Y' => f"${at.getYear}%04d"
        case 'M' => f"${at.getMonthValue}%02d"
        case 'D' => f"${at.getDayOfMonth}%02d"
        case 'h' => f"${at.getHour}%02d"
        case 'm' => f"${at.getMinute}%02d"
        case _   => f"${at.getSecond}%02d"
    }

  /** Search and replace of the rule, or what is wrong with its regular expression. */
  private def replacer(rule: RenameRule): Either[Message, String => String] =
    if rule.search.isEmpty then Right(identity)
    else
      val flags = if rule.matchCase then 0 else Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
      try
        val pattern     = Pattern.compile(if rule.regex then rule.search else Pattern.quote(rule.search), flags)
        val replacement = if rule.regex then rule.replace else Matcher.quoteReplacement(rule.replace)
        Right(name => pattern.matcher(name).replaceAll(replacement))
      catch
        case e: PatternSyntaxException => Left(Message.of("rename.invalidRegex", "reason" -> e.getDescription))

  private def changeCase(name: String, change: CaseChange): String = change match
    case CaseChange.Keep  => name
    case CaseChange.Lower => name.toLowerCase(Locale.ROOT)
    case CaseChange.Upper => name.toUpperCase(Locale.ROOT)
    case CaseChange.Title =>
      // Each word of the name starts upper case; the extension stays lower case.
      val dot             = name.lastIndexOf('.')
      val (words, suffix) = if dot > 0 then (name.substring(0, dot), name.substring(dot)) else (name, "")
      val out             = new StringBuilder(name.length)
      var wordStart       = true
      words.foreach { c =>
        out += (if wordStart then c.toUpper else c.toLower)
        wordStart = !c.isLetterOrDigit && c != '\''
      }
      out.toString + suffix.toLowerCase(Locale.ROOT)
