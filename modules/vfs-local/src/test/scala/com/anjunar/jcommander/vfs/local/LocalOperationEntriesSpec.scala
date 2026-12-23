package com.anjunar.jcommander.vfs.local

import java.nio.file.{Files, Path}
import java.util.Comparator
import scala.util.Try

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*

final class LocalOperationEntriesSpec extends AnyFunSuite:
  private given Cancel = Cancel.Uncancelled

  private def withFolder(test: Path => Unit): Unit =
    val folder = Files.createTempDirectory("jcommander-entries").toRealPath()
    try test(folder)
    finally Files.walk(folder).sorted(Comparator.reverseOrder()).forEach(Files.deleteIfExists(_))

  test("the entries of a folder are the ones asked for one by one, links included"):
    withFolder { base =>
      val folder = Files.createDirectory(base.resolve("folder"))
      Files.writeString(folder.resolve("file.txt"), "content")
      Files.writeString(folder.resolve(".hidden"), "")
      Files.writeString(Files.createDirectory(folder.resolve("sub")).resolve("below.txt"), "not listed")
      val outside = Files.createDirectory(base.resolve("outside"))
      Try(Files.createSymbolicLink(folder.resolve("link"), outside))
      Try(Files.createSymbolicLink(folder.resolve("broken"), base.resolve("nothing")))
      val session = new LocalVfsProvider().open(RootRef.Local)
      val path = Location.fromLocalPath(folder).path

      val entries = session.operationEntries(path)
      assert(entries.map(_.name).toSet.intersect(Set("file.txt", ".hidden", "sub")).size == 3)
      assert(!entries.exists(_.name == "below.txt"))
      entries.foreach(entry => assert(entry == session.operationEntry(path / entry.name)))
      entries.find(_.name == "link").foreach(link => assert(link.kind == EntryKind.Symlink))
    }

  test("a folder behind a link, a file and a missing folder are refused"):
    withFolder { base =>
      val outside = Files.createDirectory(base.resolve("outside"))
      Files.writeString(outside.resolve("keep.txt"), "keep")
      val file = Files.writeString(base.resolve("file.txt"), "")
      val session = new LocalVfsProvider().open(RootRef.Local)
      def refused(path: Path): VfsError =
        intercept[VfsException](session.operationEntries(Location.fromLocalPath(path).path)).error

      assert(refused(file).isInstanceOf[VfsError.NotDirectory])
      assert(refused(base.resolve("missing")).isInstanceOf[VfsError.NotFound])
      val link = base.resolve("link")
      if Try(Files.createSymbolicLink(link, outside)).isSuccess then
        assert(refused(link).isInstanceOf[VfsError.Unsupported])
    }
