package com.anjunar.jcommander.domain

import java.time.Instant
import org.scalatest.funsuite.AnyFunSuite

final class DomainSpec extends AnyFunSuite:

  test("Location round-trips local, remote, virtual, and nested archive URIs"):
    val samples = Seq(
      Location(RootRef.Local, VfsPath(Seq("C:", "Projekte", "JCommander"))),
      Location(RootRef.Local, VfsPath(Seq("C:"))),
      Location(RootRef.Local, VfsPath(Seq("home", "patrick", "my folder"))),
      Location(RootRef.Remote("sftp", "nas"), VfsPath(Seq("srv", "daten", "a b.txt"))),
      Location(
        RootRef.Archive(
          Location(
            RootRef.Archive(Location(RootRef.Local, VfsPath(Seq("C:", "outer.zip")))),
            VfsPath(Seq("nested", "inner.zip"))
          )
        ),
        VfsPath(Seq("docs", "readme.md"))
      ),
      Location(RootRef.Virtual("search", "42"), VfsPath.Root)
    )

    for loc <- samples do
      val uri = loc.toUri
      assert(Location.parseUri(uri) == Right(loc), s"Failed round-trip for $uri")

  test("Location.parent stops at drive root and exits archive containers at root"):
    val winRoot = Location(RootRef.Local, VfsPath(Seq("C:")))
    val winSub  = winRoot / "Projekte"
    assert(winSub.parent.contains(winRoot))
    assert(winRoot.parent.isEmpty)

    val zipFile = winSub / "bundle.zip"
    val inZip   = Location(RootRef.Archive(zipFile), VfsPath(Seq("docs")))
    val zipRoot = Location(RootRef.Archive(zipFile), VfsPath.Root)
    assert(inZip.parent.contains(zipRoot))
    assert(zipRoot.parent.contains(winSub))

  test("An entry is only newer than another by whole seconds"):
    val base = java.time.Instant.parse("2026-12-05T17:32:24Z")
    def file(at: java.time.Instant) = Entry("long.txt", EntryKind.File, Some(1L), Some(at))
    assert(!file(base.plusMillis(480)).newerThan(file(base)))
    assert(file(base.plusSeconds(1)).newerThan(file(base)))
    assert(!file(base).newerThan(file(base.plusSeconds(1))))
    assert(!file(base).newerThan(Entry("x", EntryKind.File, None, None)))

  test("An archive on a local disk reads like a folder and its path leads back into it"):
    val zipFile = Location(RootRef.Local, VfsPath(Seq("C:", "Temp", "bundle.zip")))
    val inZip   = Location(RootRef.Archive(zipFile), VfsPath(Seq("docs", "api")))
    val zipRoot = Location(RootRef.Archive(zipFile), VfsPath.Root)
    val sep     = if zipFile.displayString.contains('\\') then "\\" else "/"
    assert(inZip.displayString == zipFile.displayString + sep + "docs" + sep + "api")
    assert(zipRoot.displayString == zipFile.displayString)

    assert(Location.resolveUserInput(inZip.displayString, Some(inZip)) == Right(inZip))
    assert(Location.resolveUserInput(zipRoot.displayString, Some(inZip)) == Right(zipRoot))
    assert(Location.resolveUserInput("C:\\Temp\\bundle.zip\\docs", Some(zipRoot)) == Right(inZip.parent.get))
    assert(Location.resolveUserInput("\\Temp\\bundle.zip\\docs", Some(zipRoot)) == Right(inZip.parent.get))
    // Leaving the archive by path is a plain local folder again.
    assert(Location.resolveUserInput("C:\\Temp", Some(inZip)) == Right(Location(RootRef.Local, VfsPath(Seq("C:", "Temp")))))
    assert(Location.resolveUserInput(inZip.toUri, None) == Right(inZip))

  test("EntrySorting keeps '..' at top, folders first in both directions, and sorts naturally"):
    val base   = Location(RootRef.Local, VfsPath(Seq("C:", "work")))
    val parent = Item(base.parent.get, Entry("..", EntryKind.Directory, None, None), isParentLink = true)
    val dirB   = Item(base / "b-dir", Entry("b-dir", EntryKind.Directory, None, Some(Instant.ofEpochSecond(10))))
    val dirA   = Item(base / "a-dir", Entry("a-dir", EntryKind.Directory, None, Some(Instant.ofEpochSecond(20))))
    val f10    = Item(base / "file10.txt", Entry("file10.txt", EntryKind.File, Some(100L), Some(Instant.ofEpochSecond(30))))
    val f2     = Item(base / "file2.txt", Entry("file2.txt", EntryKind.File, Some(500L), Some(Instant.ofEpochSecond(40))))

    val asc = Seq(f10, dirB, parent, f2, dirA).sorted(using EntrySorting.ordering(SortSpec(SortKey.Name, descending = false)))
    assert(asc.map(_.name) == Seq("..", "a-dir", "b-dir", "file2.txt", "file10.txt"))

    val desc = Seq(f10, dirB, parent, f2, dirA).sorted(using EntrySorting.ordering(SortSpec(SortKey.Name, descending = true)))
    assert(desc.map(_.name) == Seq("..", "b-dir", "a-dir", "file10.txt", "file2.txt"))

    val bySizeDesc = Seq(f10, dirB, parent, f2, dirA).sorted(using EntrySorting.ordering(SortSpec(SortKey.Size, descending = true)))
    assert(bySizeDesc.map(_.name) == Seq("..", "b-dir", "a-dir", "file2.txt", "file10.txt"))
