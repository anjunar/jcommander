package com.anjunar.jcommander.domain

import org.scalatest.funsuite.AnyFunSuite

final class FuzzyMatchSpec extends AnyFunSuite:
  private def score(query: String, text: String): Int = FuzzyMatch(query, text).map(_.score).getOrElse(-1)

  test("the letters of the query appear in order, regardless of case"):
    assert(FuzzyMatch("kop", "Kopieren").map(_.positions).contains(Vector(0, 1, 2)))
    assert(FuzzyMatch("KOP", "kopieren").isDefined)
    assert(FuzzyMatch("pok", "Kopieren").isEmpty)
    assert(FuzzyMatch("kopieren!", "Kopieren").isEmpty)
    assert(FuzzyMatch("", "Kopieren").contains(FuzzyMatch(0, Vector.empty)))
    assert(FuzzyMatch("   ", "Kopieren").contains(FuzzyMatch(0, Vector.empty)))

  test("starts of words and letters in a row count more"):
    // "ab" takes the start of the second word, not the letters inside the first.
    assert(FuzzyMatch("ab", "xab Ab").map(_.positions).contains(Vector(4, 5)))
    assert(score("tab", "Tab schließen") > score("tab", "Datei kopieren und betrachten"))
    assert(score("ver", "Verschieben") > score("ver", "Ordner vergleichen"))
    assert(score("ver", "Ordner vergleichen") > score("ver", "Server"))
    assert(score("sf", "showFolders") > score("sf", "safe"))

  test("several words match in any order, each anywhere in the text"):
    val found = FuzzyMatch("tab neu", "Neuer Tab")
    assert(found.map(_.positions).contains(Vector(0, 1, 2, 6, 7, 8)))
    assert(FuzzyMatch("tab neu", "Tab schließen").isEmpty)
