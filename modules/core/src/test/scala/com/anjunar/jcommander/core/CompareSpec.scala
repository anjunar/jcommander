package com.anjunar.jcommander.core

import java.time.Instant

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.VfsSession
import com.anjunar.jcommander.spi.testkit.MemoryVfsProvider

final class CompareSpec extends AnyFunSuite:
  private val t0    = Instant.parse("2026-03-01T08:00:00Z")
  private val left  = Location(RootRef.Local, VfsPath.of("C:/Left"))
  private val right = Location(RootRef.Local, VfsPath.of("C:/Right"))

  private def comparerOver(files: MemoryVfsProvider): DirectoryComparer =
    val mounts = new MountManager:
      override def withSession[A](root: RootRef)(use: VfsSession => A)(using Cancel): A = use(files.open(root))
      override def close(): Unit = ()
    new DefaultDirectoryComparer(new DefaultVfs(mounts), mounts)

  private def tree(): MemoryVfsProvider =
    val files = new MemoryVfsProvider(scheme = "file", batchSize = 2)
    files.putText(left.path / "same.txt", "same", modified = t0)
    files.putText(right.path / "same.txt", "same", modified = t0)
    files.putText(left.path / "copy.txt", "abcd", modified = t0.plusSeconds(3600))
    files.putText(right.path / "copy.txt", "abcd", modified = t0)
    files.putText(left.path / "changed.txt", "abcd", modified = t0)
    files.putText(right.path / "changed.txt", "abce", modified = t0)
    files.putText(left.path / "mine.txt", "m", modified = t0)
    files.putText(right.path / "theirs.txt", "t", modified = t0)
    files.putText(left.path / "docs" / "guide.md", "v2", modified = t0.plusSeconds(60))
    files.putText(right.path / "docs" / "guide.md", "v1", modified = t0)
    files.putText(left.path / "only" / "deep.txt", "d", modified = t0)
    files.putText(right.path / "Kind", "file", modified = t0)
    files.putDirectory(left.path / "Kind", modified = t0)
    files

  private def statuses(rows: Seq[CompareRow]): Map[String, CompareStatus] =
    rows.map(row => row.path.segments.mkString("/") -> row.status).toMap

  test("compares two trees by size and date, recursing into the folders both sides have"):
    given Cancel = Cancel.Uncancelled
    val seen = Vector.newBuilder[CompareProgress]
    val rows = comparerOver(tree()).compare(left, right, CompareOptions())(seen += _)
    assert(
      statuses(rows) == Map(
        "Kind"          -> CompareStatus.Mismatch,
        "only"          -> CompareStatus.LeftOnly,
        "changed.txt"   -> CompareStatus.Equal, // same size and date: only the content tells
        "copy.txt"      -> CompareStatus.LeftNewer,
        "mine.txt"      -> CompareStatus.LeftOnly,
        "same.txt"      -> CompareStatus.Equal,
        "theirs.txt"    -> CompareStatus.RightOnly,
        "docs/guide.md" -> CompareStatus.LeftNewer
      )
    )
    // The top level comes first, the shared folder "docs" after it; a one-sided folder is one row.
    assert(rows.last.path == VfsPath.of("docs/guide.md"))
    assert(seen.result().map(_.folders) == Vector(1L, 2L))
    assert(rows.find(_.name == "only").exists(_.isDirectory))

  test("the content compare finds changes of equal size and ignores a new date"):
    given Cancel = Cancel.Uncancelled
    val rows = statuses(comparerOver(tree()).compare(left, right, CompareOptions(byContent = true))(_ => ()))
    assert(rows("changed.txt") == CompareStatus.Different)
    assert(rows("copy.txt") == CompareStatus.Equal)
    assert(rows("same.txt") == CompareStatus.Equal)
    assert(rows("docs/guide.md") == CompareStatus.LeftNewer)

  test("without subfolders, shared folders are rows of their own"):
    given Cancel = Cancel.Uncancelled
    val rows = statuses(comparerOver(tree()).compare(left, right, CompareOptions(recursive = false))(_ => ()))
    assert(rows("docs") == CompareStatus.Equal)
    assert(!rows.contains("docs/guide.md"))

  test("a cancelled comparison stops with Cancelled"):
    val token = new CancelToken
    token.cancel()
    given Cancel = token
    val error = intercept[VfsException](comparerOver(tree()).compare(left, right, CompareOptions())(_ => ()))
    assert(error.error == VfsError.Cancelled)

