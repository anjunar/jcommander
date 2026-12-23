package com.anjunar.jcommander.vfs.archive

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import scala.util.Using

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*

import ArchiveTestSupport.*

final class ArchiveReadSpec extends AnyFunSuite:
  given Cancel = Cancel.Uncancelled

  private val sample = Seq(
    DirSpec("docs/"),
    FileSpec("docs/a.txt", "alpha"),
    FileSpec("readme.txt", "hello archive"),
    FileSpec("deep/nested/b.txt", "bravo") // no directory records: implied
  )

  test("ZIP: list, stat, read, implied directories and positioned reads of stored entries"):
    withTempDir { dir =>
      val f    = fixture(dir)
      val file = zip(dir.resolve("sample.zip"), sample, stored = Set("readme.txt"))
      Using.resource(f.provider.open(f.root(file))) { s =>
        assert(names(s, "/") == Vector("deep", "docs", "readme.txt"))
        assert(names(s, "deep") == Vector("nested"))
        assert(names(s, "deep/nested") == Vector("b.txt"))
        assert(readText(s, "docs/a.txt") == "alpha")
        assert(readText(s, "deep/nested/b.txt") == "bravo")

        val readme = s.stat(VfsPath.of("readme.txt"))
        assert(readme.kind == EntryKind.File)
        assert(readme.size.contains(13L))
        assert(readme.modified.contains(Time))
        assert(s.stat(VfsPath.of("deep")).kind == EntryKind.Directory)
        assert(s.stat(VfsPath.Root).kind == EntryKind.Directory)
        assert(s.stat(VfsPath.Root).name == "sample.zip")

        val random = s.openRandom(VfsPath.of("readme.txt"))
        assert(random.isDefined)
        Using.resource(random.get) { ch =>
          assert(ch.size == 13L)
          assert(readRandom(ch, 6, 7) == "archive")
        }
        assert(s.openRandom(VfsPath.of("docs/a.txt")).isEmpty) // deflated
        assert(s.capabilities.contains(VfsCapability.RandomAccess))
        assert(s.localPath(VfsPath.of("readme.txt")).isEmpty)

        assert(intercept[VfsException](s.stat(VfsPath.of("missing"))).error.isInstanceOf[VfsError.NotFound])
        assert(intercept[VfsException](s.list(VfsPath.of("readme.txt"))).error.isInstanceOf[VfsError.NotDirectory])
        assert(intercept[VfsException](s.read(VfsPath.of("docs"))).error.isInstanceOf[VfsError.NotFound])
      }
    }

  test("ZIP: Zip-Slip names are skipped, safe names survive"):
    withTempDir { dir =>
      val f = fixture(dir)
      val file = zip(
        dir.resolve("evil.zip"),
        Seq(
          FileSpec("../evil.txt", "x"),
          FileSpec("/abs.txt", "x"),
          FileSpec("C:/drive.txt", "x"),
          FileSpec("C:rel.txt", "x"),
          FileSpec("..\\win.txt", "x"),
          FileSpec("a/../../escape.txt", "x"),
          FileSpec("a\\..\\..\\escape2.txt", "x"),
          FileSpec("dots/.../x.txt", "x"),
          FileSpec("//server/share.txt", "x"),
          FileSpec("ok/./fine.txt", "fine"),
          FileSpec("win\\style.txt", "backslash")
        )
      )
      Using.resource(f.provider.open(f.root(file))) { s =>
        assert(names(s, "/") == Vector("ok", "win"))
        assert(readText(s, "ok/fine.txt") == "fine")
        assert(readText(s, "win/style.txt") == "backslash")
      }
    }

  test("ZIP: large directories are listed in batches"):
    withTempDir { dir =>
      val f    = fixture(dir)
      val file = zip(dir.resolve("many.zip"), (1 to 600).map(i => FileSpec(s"f$i.txt", i.toString)))
      Using.resource(f.provider.open(f.root(file))) { s =>
        val batches = s.list(VfsPath.Root).toVector
        assert(batches.map(_.size) == Vector(256, 256, 88))
      }
    }

  for kind <- TarKind.values do
    val ext = kind match
      case TarKind.Plain => "tar"
      case TarKind.Gzip  => "tar.gz"
      case TarKind.Bzip2 => "tbz2"
      case TarKind.Xz    => "tar.xz"
    test(s"TAR ($ext): list, stat, read, symlink and hard link"):
      withTempDir { dir =>
        val f    = fixture(dir)
        val file = tar(dir.resolve(s"sample.$ext"), kind, sample :+ FileSpec("../evil.txt", "x"))
        Using.resource(f.provider.open(f.root(file))) { s =>
          assert(names(s, "/") == Vector("deep", "docs", "hard.txt", "link.txt", "readme.txt"))
          assert(readText(s, "readme.txt") == "hello archive")
          assert(readText(s, "deep/nested/b.txt") == "bravo")
          val readme = s.stat(VfsPath.of("readme.txt"))
          assert(readme.size.contains(13L))
          assert(readme.attributes.posixPermissions.contains("rw-r--r--"))
          val link = s.stat(VfsPath.of("link.txt"))
          assert(link.kind == EntryKind.Symlink)
          assert(link.linkTarget.contains("docs/a.txt"))
          assert(readText(s, "link.txt") == "alpha")
          val hard = s.stat(VfsPath.of("hard.txt"))
          assert(hard.kind == EntryKind.File && hard.size.contains(5L))
          assert(readText(s, "hard.txt") == "alpha")
          assert(s.openRandom(VfsPath.of("readme.txt")).isDefined == (kind == TarKind.Plain))
          assert(s.capabilities.contains(VfsCapability.Write) == (kind == TarKind.Plain || kind == TarKind.Gzip))
        }
      }

  test("7z: list, stat and read"):
    withTempDir { dir =>
      val f    = fixture(dir)
      val file = sevenZip(dir.resolve("sample.7z"), sample :+ FileSpec("empty.txt", ""))
      Using.resource(f.provider.open(f.root(file))) { s =>
        assert(names(s, "/") == Vector("deep", "docs", "empty.txt", "readme.txt"))
        assert(readText(s, "docs/a.txt") == "alpha")
        assert(readText(s, "readme.txt") == "hello archive")
        assert(readText(s, "empty.txt") == "")
        assert(s.stat(VfsPath.of("readme.txt")).modified.contains(Time))
        assert(s.capabilities.contains(VfsCapability.Write)) // 7z is rewritten as a whole, see ArchiveWriteSpec
        // Concurrent reads borrow separate SevenZFile instances.
        val a = s.read(VfsPath.of("docs/a.txt"))
        val b = s.read(VfsPath.of("deep/nested/b.txt"))
        try
          assert(new String(b.readAllBytes(100), UTF_8) == "bravo")
          assert(new String(a.readAllBytes(100), UTF_8) == "alpha")
        finally
          a.close()
          b.close()
      }
    }

  test("RAR 4: list, stat and read stored entries"):
    withTempDir { dir =>
      val f = fixture(dir)
      val file = rar4(
        dir.resolve("sample.rar"),
        Seq(DirSpec("docs"), FileSpec("docs\\a.txt", "alpha"), FileSpec("readme.txt", "hello archive"))
      )
      assert(f.provider.detectsContainer("sample.rar", Files.readAllBytes(file).take(512)))
      Using.resource(f.provider.open(f.root(file))) { s =>
        assert(names(s, "/") == Vector("docs", "readme.txt"))
        assert(names(s, "docs") == Vector("a.txt"))
        assert(readText(s, "docs/a.txt") == "alpha")
        assert(readText(s, "readme.txt") == "hello archive")
        assert(s.stat(VfsPath.of("readme.txt")).size.contains(13L))
        assert(!s.capabilities.contains(VfsCapability.Write))
      }
    }

  test("RAR 5: list, stat, links and read stored entries"):
    withTempDir { dir =>
      val f    = fixture(dir)
      val file = rar5(
        dir.resolve("sample.rar"),
        Seq(DirSpec("docs"), FileSpec("docs/a.txt", "alpha"), FileSpec("readme.txt", "hello archive")),
        symlink = Some("link.txt" -> "readme.txt"),
        hardlink = Some("docs/hard.txt" -> "readme.txt")
      )
      assert(f.provider.detectsContainer("sample.rar", Files.readAllBytes(file).take(512)))
      assert(f.provider.detectsContainer("comic.cbr", Files.readAllBytes(file).take(512)))
      Using.resource(f.provider.open(f.root(file))) { s =>
        assert(names(s, "/") == Vector("docs", "link.txt", "readme.txt"))
        assert(readText(s, "docs/a.txt") == "alpha")
        assert(readText(s, "readme.txt") == "hello archive")
        assert(readText(s, "docs/hard.txt") == "hello archive")
        val link = s.stat(VfsPath.of("link.txt"))
        assert(link.kind == EntryKind.Symlink && link.linkTarget.contains("readme.txt"))
        assert(s.capabilities.contains(VfsCapability.Write))
      }
    }

  test("RAR 5: damaged and encrypted archives report why they cannot be opened"):
    withTempDir { dir =>
      val f       = fixture(dir)
      val damaged = Files.write(dir.resolve("damaged.rar"), Files.readAllBytes(rar5(dir.resolve("a.rar"), Nil)).take(8) ++ new Array[Byte](64))
      assert(intercept[VfsException](f.provider.open(f.root(damaged))).error.isInstanceOf[VfsError.IoFailure])
      assert(f.access.closedLocals.contains(damaged))
      val locked = rar5Locked(dir.resolve("locked.rar"))
      assert(intercept[VfsException](f.provider.open(f.root(locked))).error == VfsError.Cancelled)
      val unattended = Cancel.unattended(Cancel.Uncancelled)
      assert(intercept[VfsException](f.provider.open(f.root(locked))(using unattended)).error == VfsError.Unsupported("password of the archive"))
    }

  for joliet <- Seq(true, false) do
    test(s"ISO 9660 (joliet = $joliet): list, stat, read and positioned reads"):
      withTempDir { dir =>
        val f    = fixture(dir)
        val file = iso(dir.resolve("disc.iso"), joliet, "hello iso", "the guide", "0123456789")
        def n(s: String) = if joliet then s else s.toUpperCase
        Using.resource(f.provider.open(f.root(file))) { s =>
          assert(names(s, "/") == Vector(n("docs"), n("readme.txt")).sorted)
          assert(names(s, n("docs")) == Vector(n("deep"), n("guide.txt")).sorted)
          assert(readText(s, n("readme.txt")) == "hello iso")
          assert(readText(s, s"${n("docs")}/${n("deep")}/${n("data.bin")}") == "0123456789")
          val entry = s.stat(VfsPath.of(s"${n("docs")}/${n("guide.txt")}"))
          assert(entry.size.contains(9L))
          assert(entry.modified.contains(Time))
          Using.resource(s.openRandom(VfsPath.of(s"${n("docs")}/${n("deep")}/${n("data.bin")}")).get) { ch =>
            assert(ch.size == 10L)
            assert(readRandom(ch, 4, 3) == "456")
            assert(readRandom(ch, 8, 10) == "89")
          }
        }
      }

  test("Nested archive: a ZIP inside a ZIP opens through ContainerAccess and is read-only"):
    withTempDir { dir =>
      val f     = fixture(dir)
      val inner = zipBytes(Seq(FileSpec("inner.txt", "from the inside")))
      val outerFile = dir.resolve("outer.zip")
      Using.resource(new org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(outerFile.toFile)) { out =>
        out.putArchiveEntry(new org.apache.commons.compress.archivers.zip.ZipArchiveEntry("sub/inner.zip"))
        out.write(inner)
        out.closeArchiveEntry()
      }
      val outerLocation = Location(f.root(outerFile), VfsPath.of("sub/inner.zip"))
      val head = Using.resource(f.provider.open(f.root(outerFile)))(s => Using.resource(s.read(outerLocation.path))(_.readAllBytes(512)))
      assert(f.provider.detectsContainer("inner.zip", head))

      Using.resource(f.provider.open(RootRef.Archive(outerLocation))) { s =>
        assert(names(s, "/") == Vector("inner.txt"))
        assert(readText(s, "inner.txt") == "from the inside")
        assert(!s.capabilities.contains(VfsCapability.Write))
        val err = intercept[VfsException](s.createDirectory(VfsPath.of("x")))
        assert(err.error.isInstanceOf[VfsError.Unsupported])
      }
      // The temporary copy is removed with the session.
      assert(Files.list(dir.resolve("copies")).count() == 0)
    }

  test("Read-only formats refuse every mutation with Unsupported"):
    withTempDir { dir =>
      val f    = fixture(dir)
      val file = rar4(dir.resolve("ro.rar"), Seq(DirSpec("docs"), FileSpec("readme.txt", "hello archive")))
      Using.resource(f.provider.open(f.root(file))) { s =>
        val attempts: Seq[() => Unit] = Seq(
          () => s.createDirectory(VfsPath.of("new")),
          () => s.write(VfsPath.of("new.txt"), WriteMode.CreateNew).close(),
          () => s.delete(VfsPath.of("readme.txt")),
          () => s.rename(VfsPath.of("readme.txt"), VfsPath.of("other.txt"))
        )
        attempts.foreach { attempt =>
          assert(intercept[VfsException](attempt()).error.isInstanceOf[VfsError.Unsupported])
        }
        s.sync()
      }
    }

  test("Cancellation is honored by open and list"):
    withTempDir { dir =>
      val f     = fixture(dir)
      val file  = zip(dir.resolve("c.zip"), sample)
      val token = new CancelToken
      Using.resource(f.provider.open(f.root(file))) { s =>
        token.cancel()
        assert(intercept[VfsException](s.list(VfsPath.Root)(using token)).error == VfsError.Cancelled)
        assert(intercept[VfsException](s.read(VfsPath.of("readme.txt"))(using token)).error == VfsError.Cancelled)
      }
      assert(intercept[VfsException](f.provider.open(f.root(file))(using token)).error == VfsError.Cancelled)
    }

  test("Unknown and corrupt containers map to domain errors"):
    withTempDir { dir =>
      val f    = fixture(dir)
      val text = Files.writeString(dir.resolve("notes.txt"), "plain text")
      assert(intercept[VfsException](f.provider.open(f.root(text))).error.isInstanceOf[VfsError.Unsupported])
      val broken = Files.write(dir.resolve("broken.zip"), "PK\u0003\u0004garbage".getBytes(UTF_8))
      assert(intercept[VfsException](f.provider.open(f.root(broken))).error.isInstanceOf[VfsError.IoFailure])
      assert(f.access.closedLocals.count(_ == broken) == 1)
    }
