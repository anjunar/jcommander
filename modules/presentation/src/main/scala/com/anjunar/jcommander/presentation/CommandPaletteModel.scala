package com.anjunar.jcommander.presentation

import java.text.Collator
import java.util.Locale

import com.anjunar.jcommander.domain.FuzzyMatch
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty, computed}

/** A command the palette offers: its title in the language of the UI and its shortcut, if any. */
final case class PaletteEntry(id: String, title: String, shortcut: String = "")

/** A command of the palette list; `positions` are the characters of the title the query matched. */
final case class PaletteLine(entry: PaletteEntry, positions: Vector[Int])

/** Command palette (Ctrl+Shift+P): every command that can run now, found by a few letters of its
  * title in any order of the words. Recently run commands come first.
  */
final class CommandPaletteModel(entries: Seq[PaletteEntry], recent: Seq[String], locale: Locale = Locale.getDefault):
  val query: Property[String] = Property("")

  val lines: ReadOnlyProperty[Vector[PaletteLine]] =
    computed(CommandPaletteModel.rank(entries, recent, query(), locale))

object CommandPaletteModel:
  final val RecentLimit = 8

  /** `recent` with `id` in front, as the palette remembers the commands run through it. */
  def remember(recent: Vector[String], id: String): Vector[String] =
    (id +: recent.filterNot(_ == id)).take(RecentLimit)

  /** The entries that fit `query`, best first. The title counts; the command ID (English, as
    * `file.copy`) is a fallback that scores lower. Ties go to recent commands, then the alphabet.
    */
  def rank(entries: Seq[PaletteEntry], recent: Seq[String], query: String, locale: Locale): Vector[PaletteLine] =
    val collator = Collator.getInstance(locale)
    collator.setStrength(Collator.SECONDARY)
    def recency(entry: PaletteEntry): Int =
      val at = recent.indexOf(entry.id)
      if at < 0 then Int.MaxValue else at
    val found = entries.iterator.flatMap { entry =>
      val byTitle = FuzzyMatch(query, entry.title)
      val byId    = FuzzyMatch(query, entry.id).map(found => FuzzyMatch(found.score / 2, Vector.empty))
      (byTitle ++ byId).maxByOption(_.score).map(best => (entry, best))
    }.toVector
    found
      .sortWith { case ((a, fitA), (b, fitB)) =>
        if fitA.score != fitB.score then fitA.score > fitB.score
        else if recency(a) != recency(b) then recency(a) < recency(b)
        else collator.compare(a.title, b.title) < 0
      }
      .map((entry, fit) => PaletteLine(entry, fit.positions))
