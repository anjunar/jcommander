package com.anjunar.jcommander.domain

import java.time.Instant
import org.scalatest.funsuite.AnyFunSuite

final class CompareSpec extends AnyFunSuite:
  private val t0 = Instant.parse("2026-01-01T10:00:00Z")

  private def file(name: String, size: Long = 10L, at: Instant = t0) =
    Entry(name, EntryKind.File, Some(size), Some(at))

  private def dir(name: String) = Entry(name, EntryKind.Directory, None, Some(t0))

  test("pair matches exact names, then names that differ only in case, folders first"):
    val pairs = DirectoryComparison.pair(
      Seq(file("b.txt"), dir("src"), file("Readme.md"), file("left.txt")),
      Seq(file("README.md"), file("b.txt"), dir("src"), file("right.txt"))
    )
    val names = pairs.map((l, r) => (l.map(_.name), r.map(_.name)))
    assert(
      names == Vector(
        (Some("src"), Some("src")),
        (Some("b.txt"), Some("b.txt")),
        (Some("left.txt"), None),
        (Some("Readme.md"), Some("README.md")),
        (None, Some("right.txt"))
      )
    )

  test("pair does not guess when the case-insensitive match is ambiguous"):
    val pairs = DirectoryComparison.pair(Seq(file("a.txt")), Seq(file("A.txt"), file("A.TXT")))
    assert(pairs.count(_._1.isDefined) == 1)
    assert(pairs.forall(pair => pair._1.isEmpty || pair._2.isEmpty))

  test("judge uses size, date within the tolerance, and the content only when it decides"):
    val options = CompareOptions()
    var asked   = 0
    def same(answer: Boolean) = { asked += 1; answer }
    assert(DirectoryComparison.judge(file("a"), file("a", at = t0.plusSeconds(1)), options, same(false)) == CompareStatus.Equal)
    assert(asked == 0)
    assert(DirectoryComparison.judge(file("a", at = t0.plusSeconds(60)), file("a"), options, same(true)) == CompareStatus.LeftNewer)
    assert(DirectoryComparison.judge(file("a"), file("a", at = t0.plusSeconds(60)), options, same(true)) == CompareStatus.RightNewer)
    assert(DirectoryComparison.judge(file("a", 10), file("a", 11), options, same(true)) == CompareStatus.Different)
    assert(DirectoryComparison.judge(file("a"), dir("a"), options, same(true)) == CompareStatus.Mismatch)
    assert(DirectoryComparison.judge(dir("a"), dir("a"), options, same(false)) == CompareStatus.Equal)
    assert(asked == 0)

    // With the content compare, a copy with a new date is equal, and the same date does not hide a change.
    val content = CompareOptions(byContent = true)
    assert(DirectoryComparison.judge(file("a", at = t0.plusSeconds(600)), file("a"), content, same(true)) == CompareStatus.Equal)
    assert(DirectoryComparison.judge(file("a"), file("a"), content, same(false)) == CompareStatus.Different)
    assert(DirectoryComparison.judge(file("a", at = t0.plusSeconds(600)), file("a"), content, same(false)) == CompareStatus.LeftNewer)
    assert(asked == 3)
    // Different sizes never need the bytes.
    assert(DirectoryComparison.judge(file("a", 1), file("a", 2), content, same(true)) == CompareStatus.Different)
    assert(asked == 3)

    val noDate = CompareOptions(ignoreDate = true)
    assert(DirectoryComparison.judge(file("a", at = t0.plusSeconds(600)), file("a"), noDate, same(true)) == CompareStatus.Equal)
    assert(DirectoryComparison.judge(file("a", 1, t0.plusSeconds(600)), file("a", 2), noDate, same(true)) == CompareStatus.Different)

  test("compareDates honours the tolerance and treats unknown dates as equal"):
    assert(DirectoryComparison.compareDates(Some(t0), Some(t0.plusSeconds(2)), 2) == 0)
    assert(DirectoryComparison.compareDates(Some(t0), Some(t0.plusSeconds(3)), 2) < 0)
    assert(DirectoryComparison.compareDates(Some(t0.plusSeconds(3)), Some(t0), 2) > 0)
    assert(DirectoryComparison.compareDates(None, Some(t0), 2) == 0)

  test("default actions: both ways the newer side wins, one way only mirror deletes and overwrites"):
    import CompareStatus.*
    import SyncAction.*
    import DirectoryComparison.defaultAction
    val both = SyncDirection.Both
    assert(Seq(LeftOnly, LeftNewer, RightOnly, RightNewer, Different, Equal, Mismatch).map(defaultAction(_, both, false)) ==
      Seq(CopyRight, CopyRight, CopyLeft, CopyLeft, Skip, Skip, Skip))
    val ltr = SyncDirection.LeftToRight
    assert(Seq(LeftOnly, LeftNewer, RightOnly, RightNewer, Different).map(defaultAction(_, ltr, false)) ==
      Seq(CopyRight, CopyRight, Skip, Skip, Skip))
    assert(Seq(LeftOnly, LeftNewer, RightOnly, RightNewer, Different, Equal).map(defaultAction(_, ltr, true)) ==
      Seq(CopyRight, CopyRight, DeleteRight, CopyRight, CopyRight, Skip))
    val rtl = SyncDirection.RightToLeft
    assert(Seq(RightOnly, RightNewer, LeftOnly, LeftNewer, Different).map(defaultAction(_, rtl, true)) ==
      Seq(CopyLeft, CopyLeft, DeleteLeft, CopyLeft, CopyLeft))
    assert(defaultAction(LeftOnly, rtl, false) == Skip)

  test("a row allows only the actions that fit it"):
    val only = CompareRow.at(VfsPath.of("a"), Some(file("a")), None, CompareStatus.LeftOnly)
    assert(only.allowedActions == Vector(SyncAction.CopyRight, SyncAction.DeleteLeft, SyncAction.Skip))
    val mismatch = CompareRow.at(VfsPath.of("a"), Some(file("a")), Some(dir("a")), CompareStatus.Mismatch)
    assert(mismatch.allowedActions == Vector(SyncAction.Skip))
    assert(only.name == "a")
    assert(!only.isDirectory)

  test("the sync plan builds exact targets, keeps the case of each side, and drops disallowed actions"):
    val left  = Location(RootRef.Local, VfsPath.of("C:/L"))
    val right = Location(RootRef.Local, VfsPath.of("C:/R"))
    val newer = CompareRow(VfsPath.of("docs/Readme.md"), VfsPath.of("docs/README.md"), Some(file("Readme.md")), Some(file("README.md")), CompareStatus.LeftNewer)
    val lonely = CompareRow.at(VfsPath.of("old.txt"), None, Some(file("old.txt")), CompareStatus.RightOnly)
    val folder = CompareRow.at(VfsPath.of("src"), Some(dir("src")), None, CompareStatus.LeftOnly)
    val plan = SyncPlan.of(
      left,
      right,
      Seq(
        newer  -> SyncAction.CopyRight,
        lonely -> SyncAction.DeleteRight,
        folder -> SyncAction.CopyRight,
        folder -> SyncAction.DeleteRight, // not allowed for a left-only row
        newer  -> SyncAction.Skip
      )
    )
    assert(
      plan.copies == Vector(
        (left / "docs" / "Readme.md") -> (right / "docs" / "README.md"),
        (left / "src") -> (right / "src")
      )
    )
    assert(plan.removals == Vector(right / "old.txt"))
    assert(!plan.isEmpty)
    assert(SyncPlan.of(left, right, Seq(newer -> SyncAction.Skip)).isEmpty)

  test("differing names on one level: alone, newer, or different on both"):
    val (here, there) = DirectoryComparison.differing(
      Seq(file("same.txt"), file("mine.txt"), file("newer.txt", at = t0.plusSeconds(60)), file("size.txt", 1), dir("both")),
      Seq(file("same.txt"), file("theirs.txt"), file("newer.txt"), file("size.txt", 2), dir("both"), file("older.txt")),
      CompareOptions(recursive = false)
    )
    assert(here == Set("mine.txt", "newer.txt", "size.txt"))
    assert(there == Set("theirs.txt", "size.txt", "older.txt"))
