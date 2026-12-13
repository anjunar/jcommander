package com.anjunar.jcommander.domain

import java.time.{Instant, ZoneOffset}
import org.scalatest.funsuite.AnyFunSuite

final class MultiRenameSpec extends AnyFunSuite:
  private val at = Instant.parse("2026-07-04T09:05:03Z")

  private def file(name: String) = Entry(name, EntryKind.File, Some(1L), Some(at))
  private def dir(name: String)  = Entry(name, EntryKind.Directory, None, Some(at))

  private def names(
      entries: Seq[Entry],
      rule: RenameRule,
      existing: Seq[String] = Nil,
      windows: Boolean = true,
      ignoreCase: Boolean = true
  ): Vector[String] =
    preview(entries, rule, existing, windows, ignoreCase).fold(error => fail(s"unexpected $error"), _.map(_.newName))

  private def preview(
      entries: Seq[Entry],
      rule: RenameRule,
      existing: Seq[String] = Nil,
      windows: Boolean = true,
      ignoreCase: Boolean = true
  ) =
    MultiRename.preview(entries, rule, "Holiday", existing ++ entries.map(_.name), windows, ignoreCase, ZoneOffset.UTC)

  test("the plain rule keeps every name, folders and dot files have no extension"):
    val entries = Seq(file("photo.JPG"), file(".bashrc"), dir("src.old"), file("archive.tar.gz"), file("trailing."))
    assert(names(entries, RenameRule()) == entries.map(_.name).toVector)
    assert(MultiRename.split(file("archive.tar.gz")) == ("archive.tar", "gz"))
    assert(MultiRename.split(dir("src.old")) == ("src.old", ""))
    assert(preview(entries, RenameRule()).toOption.get.forall(row => !row.changed && row.problem.isEmpty))

  test("placeholders: ranges of the name, extension, counter, folder and date"):
    val entries = Seq(file("IMG_0001.jpg"), file("IMG_0002.jpg"), file("x.jpeg"))
    assert(names(entries, RenameRule(name = "[P]_[C]", counterStart = 9, counterStep = 2, counterDigits = 3)) ==
      Vector("Holiday_009.jpg", "Holiday_011.jpg", "Holiday_013.jpeg"))
    assert(names(entries, RenameRule(name = "[N5-]", extension = "[E1-2]")) == Vector("0001.jp", "0002.jp", ".jp"))
    assert(names(entries, RenameRule(name = "[N1]-[N2-3]")) == Vector("I-MG", "I-MG", "x-").map(_ + ".jpg").updated(2, "x-.jpeg"))
    assert(names(entries.take(1), RenameRule(name = "[Y]-[M]-[D] [h].[m].[s]")) == Vector("2026-07-04 09.05.03.jpg"))
    assert(names(entries.take(1), RenameRule(name = "[[[N]]]", extension = "")) == Vector("[IMG_0001]"))
    assert(names(entries.take(1), RenameRule(name = "c[C]", counterStart = -3, counterDigits = 2)) == Vector("c-03.jpg"))

  test("search and replace, literally or with a regular expression, and the case"):
    val entries = Seq(file("My Holiday Photo.JPG"), file("my holiday.txt"))
    assert(names(entries, RenameRule(search = "holiday", replace = "Trip")) == Vector("My Trip Photo.JPG", "my Trip.txt"))
    assert(names(entries, RenameRule(search = "holiday", replace = "Trip", matchCase = true)) ==
      Vector("My Holiday Photo.JPG", "my Trip.txt"))
    assert(names(entries, RenameRule(search = "(\\w+) (\\w+)", replace = "$2_$1", regex = true)) ==
      Vector("Holiday_My Photo.JPG", "holiday_my.txt"))
    assert(names(entries, RenameRule(search = "a.b", replace = "x")) == entries.map(_.name).toVector) // literal dot
    assert(names(entries, RenameRule(caseChange = CaseChange.Lower)) == Vector("my holiday photo.jpg", "my holiday.txt"))
    assert(names(entries, RenameRule(caseChange = CaseChange.Upper)) == Vector("MY HOLIDAY PHOTO.JPG", "MY HOLIDAY.TXT"))
    assert(names(Seq(file("it's a TEST-file.JPG")), RenameRule(caseChange = CaseChange.Title)) == Vector("It's A Test-File.jpg"))

  test("errors of the form are reported instead of a preview"):
    val entries = Seq(file("a.txt"))
    assert(preview(entries, RenameRule(name = "[N")).left.toOption.map(_.key).contains("rename.unclosed"))
    assert(preview(entries, RenameRule(name = "[X]")) == Left(Message.of("rename.unknownPlaceholder", "placeholder" -> "[X]")))
    assert(preview(entries, RenameRule(name = "[N5-2]")).left.toOption.map(_.key).contains("rename.unknownPlaceholder"))
    assert(preview(entries, RenameRule(search = "(", regex = true)).left.toOption.map(_.key).contains("rename.invalidRegex"))
    assert(preview(entries, RenameRule(search = "a", replace = "$7", regex = true)).left.toOption.map(_.key).contains("rename.invalidRegex"))

  test("problems: empty, not allowed, twice, and taken by an entry that stays"):
    def problems(rule: RenameRule, entries: Seq[Entry] = Seq(file("a.txt"), file("b.txt")), existing: Seq[String] = Seq("Taken.txt"), windows: Boolean = true, ignoreCase: Boolean = true) =
      preview(entries, rule, existing, windows, ignoreCase).toOption.get.map(_.problem)
    assert(problems(RenameRule(name = "", extension = "")) == Vector(Some(RenameProblem.Empty), Some(RenameProblem.Empty)))
    assert(problems(RenameRule(name = "x:[N]")) == Vector(Some(RenameProblem.Invalid), Some(RenameProblem.Invalid)))
    assert(problems(RenameRule(name = "x:[N]"), windows = false) == Vector(None, None))
    assert(problems(RenameRule(name = "[N]/")).forall(_.contains(RenameProblem.Invalid)))
    assert(problems(RenameRule(name = "same")) == Vector(Some(RenameProblem.Duplicate), Some(RenameProblem.Duplicate)))
    assert(problems(RenameRule(name = "taken", extension = "TXT"), entries = Seq(file("a.txt"))) == Vector(Some(RenameProblem.Exists)))
    assert(problems(RenameRule(name = "taken", extension = "TXT"), entries = Seq(file("a.txt")), ignoreCase = false) == Vector(None))
    // Swapping two names and changing only the case are fine: the job parks them on the way.
    assert(problems(RenameRule(search = "a", replace = "b")) == Vector(Some(RenameProblem.Duplicate), Some(RenameProblem.Duplicate)))
    assert(problems(RenameRule(name = "[N]", caseChange = CaseChange.Upper)) == Vector(None, None))
    val swapped = MultiRename.preview(
      Seq(file("a.txt"), file("b.txt")),
      RenameRule(search = "^(a|b)", replace = "x$1", regex = true),
      "f",
      Seq("a.txt", "b.txt", "xa.txt"),
      windows = true,
      ignoreCase = true
    )
    assert(swapped.toOption.get.map(_.problem) == Vector(Some(RenameProblem.Exists), None))
