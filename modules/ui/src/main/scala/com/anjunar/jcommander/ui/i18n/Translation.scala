package com.anjunar.jcommander.ui.i18n

import com.anjunar.scalaee.ui.i18n.{I18nLocale, RuntimeMessage, i18n, i18nc}

/** One UI language: the English `i18n"..."` messages with their translation.
  *
  * A new language is one more `object` like [[German]], listed in [[Languages.all]]. Messages it leaves
  * out fall back to English.
  */
trait Translation:
  def locale: I18nLocale

  /** The language's own name, as the settings dialog lists it ("Deutsch", "Français"). */
  def languageName: String

  def entries: Seq[(RuntimeMessage, String)]

/** English is the language of the source texts: it only needs entries where a count chooses the
  * singular (`{count|# entry|# entries}`).
  */
object English extends Translation:
  override val locale: I18nLocale = I18nLocale.En
  override val languageName: String = "English"

  // Placeholder names of the messages below; only their names matter.
  private val bytes, columns, count, encoding, files, folders, hits, language, lines, nodes, rows, sep, target = ()
  private val differences = ()
  private val blocks, changed, deleted, inserted = ()
  private val done, total, failed, algorithm, percent = ()

  override val entries: Seq[(RuntimeMessage, String)] = Seq(
    i18n"Loading… $count entries so far" -> "Loading… {count|# entry|# entries} so far",
    i18n"$count hits" -> "{count|# hit|# hits}",
    i18n"$count entries" -> "{count|# entry|# entries}",
    i18n"Destination folder for $count entries" -> "Destination folder for {count|# entry|# entries}",
    i18n"Move $count entries to the trash?" -> "Move {count|# entry|# entries} to the trash?",
    i18n"Permanently delete $count entries?" -> "Permanently delete {count|# entry|# entries}?",
    i18n"$count entries to $target" -> "{count|# entry|# entries} to {target}",
    i18n"$count entries to the trash" -> "{count|# entry|# entries} to the trash",
    i18n"$count entries, permanently" -> "{count|# entry|# entries}, permanently",
    i18n"$hits hits · $folders folders" -> "{hits|# hit|# hits} · {folders|# folder|# folders}",
    i18n"$lines lines · $encoding" -> "{lines|# line|# lines} · {encoding}",
    i18n"$bytes bytes" -> "{bytes|# byte|# bytes}",
    i18n"$rows rows · $columns columns · separator “$sep”" ->
      "{rows|# row|# rows} · {columns|# column|# columns} · separator “{sep}”",
    i18n"$nodes nodes" -> "{nodes|# node|# nodes}",
    i18n"$count blocks" -> "{count|# block|# blocks}",
    i18n"$lines lines · $language" -> "{lines|# line|# lines} · {language}",
    i18n"$files files in $folders folders" -> "{files|# file|# files} in {folders|# folder|# folders}",
    i18n"$files files in $folders folders so far …" -> "{files|# file|# files} in {folders|# folder|# folders} so far …",
    i18n"$count jobs" -> "{count|# job|# jobs}",
    i18n"skipped $count" -> "{count} skipped",
    i18n"$count entries compared, $differences differ" -> "{count|# entry|# entries} compared, {differences} differ",
    i18n"Both folders are equal ($count entries)" -> "Both folders are equal ({count|# entry|# entries})",
    i18n"Synchronizing moves $count entries to the trash. Continue?" ->
      "Synchronizing moves {count|# entry|# entries} to the trash. Continue?",
    i18n"Synchronizing permanently deletes $count entries. Continue?" ->
      "Synchronizing permanently deletes {count|# entry|# entries}. Continue?",
    i18n"$count differing entries marked" -> "{count|# differing entry|# differing entries} marked",
    i18n"$count new names cannot be used" -> "{count|# new name cannot|# new names cannot} be used",
    i18n"Rename $count entries" -> "Rename {count|# entry|# entries}",
    i18n"Undo: $count entries" -> "Undo: {count|# entry|# entries}",
    i18n"$count entries back from the trash" -> "{count|# entry|# entries} back from the trash",
    i18n"$blocks differences: $changed changed, $deleted removed, $inserted added lines" ->
      "{blocks|# difference|# differences}: {changed} changed, {deleted} removed, {inserted} added lines",
    i18n"$percent % · $done of $total entries" -> "{percent} % · {done} of {total|# entry|# entries}",
    i18n"$percent % · $done of $total entries checked" -> "{percent} % · {done} of {total|# entry|# entries} checked",
    i18n"Hashing $done of $total files …" -> "Hashing {done} of {total|# file|# files} …",
    i18n"All $count files are intact" -> "{count|The file is|All # files are} intact",
    i18n"$count files hashed, $failed could not be read" -> "{count|# file|# files} hashed, {failed} could not be read",
    i18n"$count files hashed with $algorithm" -> "{count|# file|# files} hashed with {algorithm}",
    // Key names as English keyboards print them.
    i18nc"Delete"("key") -> "Del",
    i18nc"Insert"("key") -> "Ins",
    i18nc"PageUp"("key") -> "PgUp",
    i18nc"PageDown"("key") -> "PgDn",
    i18nc"Menu key"("key") -> "Menu"
  )
