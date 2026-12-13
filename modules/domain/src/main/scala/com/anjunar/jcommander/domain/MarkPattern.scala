package com.anjunar.jcommander.domain

import java.util.regex.{Pattern, PatternSyntaxException}

/** A pattern of Num+ and Num− (mark and unmark by pattern), as in `*.jpg;*.png | thumb*`.
  *
  *  - globs are separated by `;`: `*` any run, `?` one character, `[a-c]`, `{jpg,png}`;
  *  - a glob without wildcards matches names that contain it, as in the search;
  *  - a glob matches files, one ending in `/` or `\` folders (`*\` all folders);
  *  - `*.*` means every file, also those without an extension;
  *  - globs after `|` exclude what they match; with nothing before it, every file is meant.
  *
  * Names are compared regardless of case.
  */
final class MarkPattern private (includes: Vector[MarkPattern.Glob], excludes: Vector[MarkPattern.Glob]):

  def matches(entry: Entry): Boolean =
    includes.exists(_.matches(entry)) && !excludes.exists(_.matches(entry))

object MarkPattern:

  private final case class Glob(pattern: Pattern, folders: Boolean):
    def matches(entry: Entry): Boolean =
      entry.isDirectory == folders && pattern.matcher(entry.name).matches()

  private val AllFiles = "*"

  def parse(text: String): Either[Message, MarkPattern] =
    val raw = Option(text).getOrElse("")
    val bar = raw.indexOf('|')
    val (included, excluded) = if bar < 0 then (raw, "") else (raw.substring(0, bar), raw.substring(bar + 1))
    try
      val includes = globs(included)
      val excludes = globs(excluded)
      if includes.isEmpty && excludes.isEmpty then Left(Message.of("mark.emptyPattern"))
      else Right(new MarkPattern(if includes.isEmpty then globs(AllFiles) else includes, excludes))
    catch
      case e: PatternSyntaxException =>
        Left(Message.of("mark.invalidPattern", "reason" -> e.getDescription))

  private def globs(part: String): Vector[Glob] =
    part.split(';').iterator.map(_.trim).filter(_.nonEmpty).flatMap(glob).toVector

  private def glob(text: String): Option[Glob] =
    val folders = text.endsWith("/") || text.endsWith("\\")
    val name    = if folders then text.dropRight(1).trim else text
    Option.when(name.nonEmpty || folders) {
      val wildcard = if name.isEmpty || name == "*.*" then "*" else name
      val glob =
        if wildcard.exists(c => c == '*' || c == '?' || c == '[' || c == '{') then wildcard else s"*$wildcard*"
      Glob(Pattern.compile(SearchMatcher.globToRegex(glob), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE), folders)
    }
