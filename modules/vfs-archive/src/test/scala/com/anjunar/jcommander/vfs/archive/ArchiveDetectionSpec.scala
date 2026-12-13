package com.anjunar.jcommander.vfs.archive

import java.nio.charset.StandardCharsets.US_ASCII
import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import ArchiveTestSupport.*

final class ArchiveDetectionSpec extends AnyFunSuite:

  private def head(bytes: Array[Byte]): Array[Byte] = bytes.take(512)

  test("Extension confirmed by magic bytes; unknown extensions only for unambiguous signatures"):
    withTempDir { dir =>
      val f         = fixture(dir)
      val p         = f.provider
      val zipHead   = head(zipBytes(Seq(FileSpec("a.txt", "a"))))
      val sevenHead = head(Files.readAllBytes(sevenZip(dir.resolve("a.7z"), Seq(FileSpec("a.txt", "a")))))
      val rarHead   = head(Files.readAllBytes(rar4(dir.resolve("a.rar"), Seq(FileSpec("a.txt", "a")))))
      val tarHead   = head(Files.readAllBytes(tar(dir.resolve("a.tar"), TarKind.Plain, Seq(FileSpec("a.txt", "a")))))
      val tgzHead   = head(Files.readAllBytes(tar(dir.resolve("a.tgz"), TarKind.Gzip, Seq(FileSpec("a.txt", "a")))))
      val tbzHead   = head(Files.readAllBytes(tar(dir.resolve("a.tbz2"), TarKind.Bzip2, Seq(FileSpec("a.txt", "a")))))
      val txzHead   = head(Files.readAllBytes(tar(dir.resolve("a.txz"), TarKind.Xz, Seq(FileSpec("a.txt", "a")))))
      val text      = "just some text".getBytes(US_ASCII)

      // Known extension + matching magic.
      assert(p.detectsContainer("a.zip", zipHead))
      assert(p.detectsContainer("A.ZIP", zipHead))
      assert(p.detectsContainer("a.7z", sevenHead))
      assert(p.detectsContainer("a.rar", rarHead))
      assert(p.detectsContainer("a.tar", tarHead))
      assert(p.detectsContainer("a.tar.gz", tgzHead))
      assert(p.detectsContainer("a.tgz", tgzHead))
      assert(p.detectsContainer("a.tar.bz2", tbzHead))
      assert(p.detectsContainer("a.tar.xz", txzHead))
      assert(p.detectsContainer("disc.iso", Array.fill[Byte](512)(0)))
      // Known extension, contradicting magic.
      assert(!p.detectsContainer("a.zip", text))
      assert(!p.detectsContainer("a.7z", zipHead))
      assert(!p.detectsContainer("a.tar.gz", tbzHead))
      assert(!p.detectsContainer("a.rar", zipHead))
      // ZIP magic alone is not enough (.jar, .docx, .apk … stay files).
      assert(!p.detectsContainer("report.docx", zipHead))
      assert(!p.detectsContainer("library.jar", zipHead))
      // Unambiguous signatures are accepted without a known extension.
      assert(p.detectsContainer("backup.bin", sevenHead))
      assert(p.detectsContainer("comic.cbr", rarHead))
      assert(p.detectsContainer("noext", tarHead))
      // Plain gzip/bzip2/xz without a tar extension: could be anything.
      assert(!p.detectsContainer("data.gz", tgzHead))
      assert(!p.detectsContainer("notes.txt", text))
      // Empty head: the extension decides.
      assert(p.detectsContainer("a.zip", Array.emptyByteArray))
      assert(!p.detectsContainer("a.txt", Array.emptyByteArray))
      assert(!p.detectsContainer("a.txt", null))
    }

  test("Zip-Slip normalization rules"):
    import ArchivePaths.safeSegments
    assert(safeSegments("a/b/c.txt").contains(Vector("a", "b", "c.txt")))
    assert(safeSegments("a\\b\\c.txt").contains(Vector("a", "b", "c.txt")))
    assert(safeSegments("./a//b/./c.txt").contains(Vector("a", "b", "c.txt")))
    assert(safeSegments("dir/").contains(Vector("dir")))
    Seq("../x", "a/../../x", "a/..", "/etc/passwd", "\\x", "C:/x", "c:x", "//host/share", "a/.../b", "a/.. /b",
      "a/\u0000b", "", "./").foreach { bad =>
      assert(safeSegments(bad).isEmpty, bad)
    }
    assert(ArchivePaths.validName("ok.txt"))
    Seq("", ".", "..", "...", "a/b", "a\\b", "C:", "x\u0001").foreach(bad => assert(!ArchivePaths.validName(bad), bad))
