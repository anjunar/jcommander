package com.anjunar.jcommander.presentation

import java.util.Locale

import org.scalatest.funsuite.AnyFunSuite

final class CommandPaletteModelSpec extends AnyFunSuite:
  private val entries = Vector(
    PaletteEntry("tab.new", "Neuer Tab", "Strg+T"),
    PaletteEntry("tab.close", "Tab schließen", "Strg+W"),
    PaletteEntry("file.copy", "Kopieren", "F5"),
    PaletteEntry("file.move", "Verschieben", "F6"),
    PaletteEntry("compare.sync", "Ordner vergleichen und synchronisieren", "Umschalt+F2"),
    PaletteEntry("app.settings", "Einstellungen", "F1"),
    PaletteEntry("view.refresh", "Aktualisieren")
  )

  private def ids(lines: Seq[PaletteLine]): Seq[String] = lines.map(_.entry.id)

  test("without a query: the recent commands first, then all others by the alphabet"):
    val model = new CommandPaletteModel(entries, Seq("file.move", "tab.close"), Locale.GERMAN)
    assert(ids(model.lines.get) == Seq(
      "file.move", "tab.close", "view.refresh", "app.settings", "file.copy", "tab.new", "compare.sync"
    ))
    assert(model.lines.get.forall(_.positions.isEmpty))

  test("the query narrows and ranks the list; the command ID is a fallback"):
    val model = new CommandPaletteModel(entries, Nil, Locale.GERMAN)
    model.query.set("tab")
    assert(ids(model.lines.get) == Seq("tab.close", "tab.new"))
    assert(model.lines.get.head.positions == Vector(0, 1, 2))
    model.query.set("vergl sync")
    assert(ids(model.lines.get) == Seq("compare.sync"))
    model.query.set("file.co")
    assert(ids(model.lines.get) == Seq("file.copy"))
    assert(model.lines.get.head.positions.isEmpty) // found by the ID, nothing to highlight
    model.query.set("xyz")
    assert(model.lines.get.isEmpty)

  test("equal matches go to the command run more recently, else to the alphabet"):
    val columns = Vector(PaletteEntry("b.two", "Spalte B"), PaletteEntry("a.one", "Spalte A"))
    def ranked(recent: Seq[String]) =
      val model = new CommandPaletteModel(columns, recent, Locale.GERMAN)
      model.query.set("spalte")
      ids(model.lines.get)
    assert(ranked(Nil) == Seq("a.one", "b.two"))
    assert(ranked(Seq("b.two")) == Seq("b.two", "a.one"))

  test("the palette remembers the last commands, newest first and each once"):
    val recent = (1 to 10).foldLeft(Vector.empty[String])((acc, n) => CommandPaletteModel.remember(acc, s"c$n"))
    assert(recent == (10 to 3 by -1).map(n => s"c$n").toVector)
    assert(CommandPaletteModel.remember(recent, "c5").take(3) == Vector("c5", "c10", "c9"))
    assert(CommandPaletteModel.remember(recent, "c5").size == CommandPaletteModel.RecentLimit)
