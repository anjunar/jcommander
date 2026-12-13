package com.anjunar.jcommander.core

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*

final class FileDiffSpec extends AnyFunSuite:
  private val here  = Location(RootRef.Local, VfsPath.of("C:/Here"))
  private val there = Location(RootRef.Local, VfsPath.of("C:/There"))

  private def file(folder: Location, name: String) = Item(folder / name, Entry(name, EntryKind.File, Some(1L), None))
  private def dir(folder: Location, name: String)  = Item(folder / name, Entry(name, EntryKind.Directory, None, None))
  private def up(folder: Location)                 = Item(folder, Entry("..", EntryKind.Directory, None, None), isParentLink = true)

  test("two marked files are compared with each other"):
    val (a, b) = (file(here, "a.txt"), file(here, "b.txt"))
    assert(FileDiffCommands.pick(Seq(a, b), Some(file(there, "x.txt")), Nil).contains(a.location -> b.location))
    assert(FileDiffCommands.pick(Seq(a, b, file(here, "c.txt")), None, Nil).isEmpty)
    assert(FileDiffCommands.pick(Seq(a, dir(here, "src")), None, Nil).isEmpty) // folders do not count

  test("one file goes with the file under the other cursor, else with the one of the same name"):
    val mine = file(here, "Notes.txt")
    assert(FileDiffCommands.pick(Seq(mine), Some(file(there, "other.txt")), Nil).contains(mine.location -> (there / "other.txt")))
    val theirs = Seq(up(there), dir(there, "docs"), file(there, "notes.TXT"))
    assert(FileDiffCommands.pick(Seq(mine), Some(up(there)), theirs).contains(mine.location -> (there / "notes.TXT")))
    assert(FileDiffCommands.pick(Seq(mine), Some(dir(there, "docs")), Seq(dir(there, "docs"))).isEmpty)
    // The same file on both sides is no comparison.
    assert(FileDiffCommands.pick(Seq(mine), Some(mine), Nil).isEmpty)
    assert(FileDiffCommands.pick(Seq(up(here)), Some(file(there, "x")), Nil).isEmpty)
