package com.anjunar.jcommander.domain

import org.scalatest.funsuite.AnyFunSuite

final class MarkPatternSpec extends AnyFunSuite:
  private def file(name: String) = Entry(name, EntryKind.File, Some(1L), None)
  private def dir(name: String)  = Entry(name, EntryKind.Directory, None, None)

  private val entries = Vector(
    file("Photo.JPG"),
    file("photo.png"),
    file("thumb_photo.jpg"),
    file("README"),
    file("notes.txt"),
    file("notes.txt.bak"),
    dir("photos"),
    dir("src.old")
  )

  private def matching(pattern: String): Vector[String] =
    MarkPattern.parse(pattern).fold(problem => fail(s"unexpected $problem"), p => entries.filter(p.matches).map(_.name))

  test("globs mark files regardless of case; a trailing slash means folders"):
    assert(matching("*.jpg") == Vector("Photo.JPG", "thumb_photo.jpg"))
    assert(matching("*.jpg;*.PNG") == Vector("Photo.JPG", "photo.png", "thumb_photo.jpg"))
    assert(matching("*.{jpg,png}") == Vector("Photo.JPG", "photo.png", "thumb_photo.jpg"))
    assert(matching("?????.txt") == Vector("notes.txt"))
    assert(matching("*") == entries.filterNot(_.isDirectory).map(_.name))
    assert(matching("*.*") == entries.filterNot(_.isDirectory).map(_.name)) // also README
    assert(matching("*/") == Vector("photos", "src.old"))
    assert(matching("*\\") == Vector("photos", "src.old"))
    assert(matching("*.old\\;*.txt") == Vector("notes.txt", "src.old"))

  test("a name without wildcards is found inside names; after | comes what is left out"):
    assert(matching("photo") == Vector("Photo.JPG", "photo.png", "thumb_photo.jpg"))
    assert(matching("photo/") == Vector("photos"))
    assert(matching("*.jpg | thumb*") == Vector("Photo.JPG"))
    assert(matching("| *.txt*; *.jpg") == Vector("photo.png", "README"))
    assert(matching(" *.txt ; ; ") == Vector("notes.txt"))

  test("an empty or broken pattern is reported"):
    assert(MarkPattern.parse("").left.toOption.map(_.key).contains("mark.emptyPattern"))
    assert(MarkPattern.parse(" ; | ").left.toOption.map(_.key).contains("mark.emptyPattern"))
    assert(MarkPattern.parse("[z-a]").left.toOption.map(_.key).contains("mark.invalidPattern"))
