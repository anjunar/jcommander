package com.anjunar.jcommander.vfs.archive

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.zip.ZipFile as JdkZipFile
import scala.jdk.CollectionConverters.*
import scala.util.Using

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.rar.{RarArchive, RarLink, RarWriter}
import com.anjunar.jcommander.spi.*

import ArchiveTestSupport.*

final class ArchiveWriteSpec extends AnyFunSuite:
  given Cancel = Cancel.Uncancelled

  private val EmptyZip: Array[Byte] = Array[Byte]('P', 'K', 5, 6) ++ Array.fill[Byte](18)(0)

  private def writeText(s: VfsSession, path: String, text: String, mode: WriteMode = WriteMode.CreateNew): Unit =
    Using.resource(s.write(VfsPath.of(path), mode))(_.writeAll(text.getBytes(UTF_8)))

  private def jdkEntries(file: Path): Map[String, String] =
    Using.resource(new JdkZipFile(file.toFile)) { z =>
      z.entries().asScala.map { e =>
        e.getName -> (if e.isDirectory then "<dir>" else new String(z.getInputStream(e).readAllBytes(), UTF_8))
      }.toMap
    }

  test("ZIP: a brand-new 22-byte archive opens writable; changes survive sync and reopen"):
    withTempDir { dir =>
      val f    = fixture(dir)
      val file = Files.write(dir.resolve("new.zip"), EmptyZip)
      assert(f.provider.detectsContainer("new.zip", EmptyZip))
      Using.resource(f.provider.open(f.root(file))) { s =>
        assert(s.capabilities.contains(VfsCapability.Write))
        assert(s.capabilities.contains(VfsCapability.Rename))
        assert(s.list(VfsPath.Root).isEmpty)
        s.createDirectory(VfsPath.of("docs"))
        writeText(s, "docs/a.txt", "alpha")
        writeText(s, "top.txt", "top")
        // Buffered: visible in the session before sync, file unchanged.
        assert(readText(s, "docs/a.txt") == "alpha")
        assert(Files.size(file) == 22L)
        s.sync()
        assert(Files.size(file) > 22L)
        assert(jdkEntries(file) == Map("docs/" -> "<dir>", "docs/a.txt" -> "alpha", "top.txt" -> "top"))
        // Still usable after sync, now backed by the rewritten file.
        assert(readText(s, "docs/a.txt") == "alpha")
        writeText(s, "docs/a.txt", "-more", WriteMode.Append)
        assert(readText(s, "docs/a.txt") == "alpha-more")
      }
      // close() made the append durable.
      Using.resource(f.provider.open(f.root(file))) { s =>
        assert(names(s, "/") == Vector("docs", "top.txt"))
        assert(readText(s, "docs/a.txt") == "alpha-more")
      }
      assert(Files.list(dir).iterator().asScala.forall(p => !p.getFileName.toString.endsWith(".jctmp")))
    }

  test("tar and tar.gz: the empty archives of archive.pack open writable and keep what is written"):
    val emptyTar = Array.fill[Byte](1024)(0)
    val gzipped =
      val bytes = new java.io.ByteArrayOutputStream()
      Using.resource(new java.util.zip.GZIPOutputStream(bytes))(_.write(emptyTar))
      bytes.toByteArray
    withTempDir { dir =>
      val f = fixture(dir)
      Seq("new.tar" -> emptyTar, "new.tar.gz" -> gzipped).foreach { (name, empty) =>
        val file = Files.write(dir.resolve(name), empty)
        Using.resource(f.provider.open(f.root(file))) { s =>
          assert(s.capabilities.contains(VfsCapability.Write), name)
          assert(s.list(VfsPath.Root).isEmpty, name)
          writeText(s, "packed.txt", "packed")
        }
        Using.resource(f.provider.open(f.root(file))) { s =>
          assert(names(s, "/") == Vector("packed.txt"), name)
          assert(readText(s, "packed.txt") == "packed", name)
        }
      }
    }

  test("ZIP: rename, delete and overwrite keep untouched entries intact (raw copy)"):
    withTempDir { dir =>
      val f = fixture(dir)
      val file = zip(
        dir.resolve("edit.zip"),
        Seq(DirSpec("src/"), FileSpec("src/main.txt", "main"), FileSpec("src/util.txt", "util"), FileSpec("keep.txt", "keep")),
        stored = Set("keep.txt")
      )
      Using.resource(f.provider.open(f.root(file))) { s =>
        s.rename(VfsPath.of("src"), VfsPath.of("source"))
        s.rename(VfsPath.of("source/util.txt"), VfsPath.of("helpers.txt"))
        writeText(s, "source/main.txt", "main v2", WriteMode.Overwrite)
        assert(intercept[VfsException](writeText(s, "keep.txt", "x")).error.isInstanceOf[VfsError.AlreadyExists])
        assert(intercept[VfsException](s.rename(VfsPath.of("source"), VfsPath.of("source/inner"))).error.isInstanceOf[VfsError.WithinSource])
        assert(intercept[VfsException](s.rename(VfsPath.of("nope"), VfsPath.of("x"))).error.isInstanceOf[VfsError.NotFound])
        assert(intercept[VfsException](s.createDirectory(VfsPath.of("missing/dir"))).error.isInstanceOf[VfsError.NotFound])
        assert(intercept[VfsException](s.createDirectory(VfsPath.of("keep.txt/dir"))).error.isInstanceOf[VfsError.NotDirectory])
        s.createDirectory(VfsPath.of("bad...")) // trailing dots are fine as long as the name is not only dots
        assert(intercept[VfsException](s.createDirectory(VfsPath.of("..."))).error == VfsError.InvalidName("..."))
        s.sync()
      }
      assert(jdkEntries(file) == Map(
        "source/" -> "<dir>",
        "source/main.txt" -> "main v2",
        "helpers.txt" -> "util",
        "keep.txt" -> "keep",
        "bad.../" -> "<dir>"
      ))
      Using.resource(f.provider.open(f.root(file))) { s =>
        // The stored entry stayed stored: positioned reads still work.
        Using.resource(s.openRandom(VfsPath.of("keep.txt")).get)(ch => assert(readRandom(ch, 0, 4) == "keep"))
        s.delete(VfsPath.of("helpers.txt"))
        s.delete(VfsPath.of("bad..."))
      }
      assert(jdkEntries(file).keySet == Set("source/", "source/main.txt", "keep.txt"))
    }

  test("ZIP: commitCopy replaces an existing file, preserveCopyMetadata sets the time"):
    withTempDir { dir =>
      val f    = fixture(dir)
      val file = zip(dir.resolve("copy.zip"), Seq(FileSpec("target.txt", "old")))
      Using.resource(f.provider.open(f.root(file))) { s =>
        writeText(s, "target.txt.part", "new")
        s.commitCopy(VfsPath.of("target.txt.part"), VfsPath.of("target.txt"), replace = true)
        s.preserveCopyMetadata(VfsPath.of("target.txt"), Entry("x", EntryKind.File, None, Some(Time)))
        assert(names(s, "/") == Vector("target.txt"))
        assert(readText(s, "target.txt") == "new")
      }
      Using.resource(f.provider.open(f.root(file))) { s =>
        assert(readText(s, "target.txt") == "new")
        assert(s.stat(VfsPath.of("target.txt")).modified.contains(Time))
      }
    }

  test("ZIP: sync while a reader is still open replaces the file; the reader keeps the old data"):
    withTempDir { dir =>
      val f    = fixture(dir)
      val file = zip(dir.resolve("busy.zip"), Seq(FileSpec("big.txt", "x" * 100000)), stored = Set("big.txt"))
      Using.resource(f.provider.open(f.root(file))) { s =>
        val reader = s.read(VfsPath.of("big.txt"))
        val random = s.openRandom(VfsPath.of("big.txt")).get
        try
          writeText(s, "new.txt", "fresh")
          s.sync()
          assert(reader.readAllBytes(Int.MaxValue).length == 100000)
          assert(readRandom(random, 99990, 10) == "x" * 10)
        finally
          reader.close()
          random.close()
        assert(readText(s, "new.txt") == "fresh")
      }
      assert(jdkEntries(file).keySet == Set("big.txt", "new.txt"))
      assert(Files.list(dir).iterator().asScala.forall(p => !p.getFileName.toString.endsWith(".jcold")))
    }

  test("ZIP: a zero-byte .zip file is an empty, writable archive"):
    withTempDir { dir =>
      val f    = fixture(dir)
      val file = Files.write(dir.resolve("zero.zip"), Array.emptyByteArray)
      assert(f.provider.detectsContainer("zero.zip", Array.emptyByteArray))
      Using.resource(f.provider.open(f.root(file))) { s =>
        assert(s.list(VfsPath.Root).isEmpty)
        writeText(s, "a.txt", "a")
      }
      assert(jdkEntries(file) == Map("a.txt" -> "a"))
    }

  for (ext, kind) <- Seq("tar" -> TarKind.Plain, "tgz" -> TarKind.Gzip) do
    test(s"TAR ($ext): write, rename and delete survive reopen; links are kept"):
      withTempDir { dir =>
        val f    = fixture(dir)
        val file = tar(dir.resolve(s"w.$ext"), kind, Seq(DirSpec("docs/"), FileSpec("docs/a.txt", "alpha"), FileSpec("old.txt", "old")))
        Using.resource(f.provider.open(f.root(file))) { s =>
          assert(s.capabilities.contains(VfsCapability.Write))
          writeText(s, "docs/new.txt", "new")
          s.rename(VfsPath.of("old.txt"), VfsPath.of("docs/moved.txt"))
          s.createDirectory(VfsPath.of("empty"))
        }
        Using.resource(f.provider.open(f.root(file))) { s =>
          assert(names(s, "/") == Vector("docs", "empty", "hard.txt", "link.txt"))
          assert(names(s, "docs") == Vector("a.txt", "moved.txt", "new.txt"))
          assert(readText(s, "docs/moved.txt") == "old")
          assert(readText(s, "docs/new.txt") == "new")
          assert(s.stat(VfsPath.of("link.txt")).kind == EntryKind.Symlink)
          assert(readText(s, "link.txt") == "alpha")
          assert(readText(s, "hard.txt") == "alpha")
          assert(s.stat(VfsPath.of("docs/moved.txt")).attributes.posixPermissions.contains("rw-r--r--"))
          s.delete(VfsPath.of("docs/new.txt"))
        }
        Using.resource(f.provider.open(f.root(file))) { s =>
          assert(names(s, "docs") == Vector("a.txt", "moved.txt"))
        }
      }

  test("7z: the empty archive of archive.pack opens writable; renames, deletes and new files survive reopen"):
    val empty =
      val crc = new java.util.zip.CRC32
      crc.update(new Array[Byte](20))
      val value = crc.getValue
      Array[Byte]('7', 'z', 0xbc.toByte, 0xaf.toByte, 0x27, 0x1c, 0, 4) ++
        (0 until 4).map(i => ((value >>> (8 * i)) & 0xff).toByte) ++ Array.fill[Byte](20)(0)
    withTempDir { dir =>
      val f    = fixture(dir)
      val file = Files.write(dir.resolve("new.7z"), empty)
      assert(f.provider.detectsContainer("new.7z", empty))
      Using.resource(f.provider.open(f.root(file))) { s =>
        assert(s.capabilities.contains(VfsCapability.Write))
        assert(s.list(VfsPath.Root).isEmpty)
        s.createDirectory(VfsPath.of("docs"))
        writeText(s, "docs/a.txt", "alpha")
        writeText(s, "top.txt", "top")
        writeText(s, "empty.txt", "")
      }
      def entries(): Map[String, String] =
        Using.resource(org.apache.commons.compress.archivers.sevenz.SevenZFile.builder().setPath(file).get()) { z =>
          z.getEntries.asScala.map { e =>
            e.getName -> (if e.isDirectory then "<dir>" else new String(z.getInputStream(e).readAllBytes(), UTF_8))
          }.toMap
        }
      assert(entries() == Map("docs" -> "<dir>", "docs/a.txt" -> "alpha", "top.txt" -> "top", "empty.txt" -> ""))

      Using.resource(f.provider.open(f.root(file))) { s =>
        assert(names(s, "/") == Vector("docs", "empty.txt", "top.txt"))
        s.rename(VfsPath.of("docs"), VfsPath.of("texts"))
        s.delete(VfsPath.of("empty.txt"))
        writeText(s, "top.txt", "top v2", WriteMode.Overwrite)
      }
      assert(entries() == Map("texts" -> "<dir>", "texts/a.txt" -> "alpha", "top.txt" -> "top v2"))
      // An archive of another tool keeps its entries when one is added
      val other = sevenZip(dir.resolve("other.7z"), Seq(DirSpec("src"), FileSpec("src/main.txt", "main")))
      Using.resource(f.provider.open(f.root(other))) { s =>
        assert(s.capabilities.contains(VfsCapability.Write))
        writeText(s, "src/added.txt", "added")
      }
      Using.resource(f.provider.open(f.root(other))) { s =>
        assert(readText(s, "src/main.txt") == "main")
        assert(readText(s, "src/added.txt") == "added")
      }
      // A zero-byte .7z is an empty archive too
      val zero = Files.write(dir.resolve("zero.7z"), Array.emptyByteArray)
      Using.resource(f.provider.open(f.root(zero)))(s => assert(s.list(VfsPath.Root).isEmpty))
    }

  /** The entries as the `rar` module reads them. */
  private def rarEntries(file: Path): Map[String, String] =
    val archive = RarArchive.open(file)
    archive.entries.map { e =>
      val out = new java.io.ByteArrayOutputStream()
      archive.extract(e, out)
      e.name -> (if e.isDirectory then "<dir>" else out.toString(UTF_8))
    }.toMap

  test("RAR: the empty archive of archive.pack opens writable; renames, deletes and new files survive reopen"):
    withTempDir { dir =>
      val f     = fixture(dir)
      val empty = java.util.HexFormat.of.parseHex("526172211a070100c51a3332030100001d77565103050400")
      Seq("new.rar" -> empty, "zero.rar" -> Array.emptyByteArray).foreach { (name, start) =>
        val file = Files.write(dir.resolve(name), start)
        Using.resource(f.provider.open(f.root(file))) { s =>
          assert(s.capabilities.contains(VfsCapability.Write))
          assert(s.list(VfsPath.Root).isEmpty)
          s.createDirectory(VfsPath.of("docs"))
          writeText(s, "docs/a.txt", "alpha")
          writeText(s, "top.txt", "top")
          writeText(s, "empty.txt", "")
        }
        assert(rarEntries(file) == Map("docs" -> "<dir>", "docs/a.txt" -> "alpha", "top.txt" -> "top", "empty.txt" -> ""))
        Using.resource(f.provider.open(f.root(file))) { s =>
          s.rename(VfsPath.of("docs"), VfsPath.of("texts"))
          s.delete(VfsPath.of("empty.txt"))
          writeText(s, "top.txt", "top v2", WriteMode.Overwrite)
          s.sync()
          assert(readText(s, "texts/a.txt") == "alpha")
          writeText(s, "texts/a.txt", "bet", WriteMode.Append)
        }
        assert(rarEntries(file) == Map("texts" -> "<dir>", "texts/a.txt" -> "alphabet", "top.txt" -> "top v2"))
      }
    }

  test("RAR 5 of other tools: links are kept when a file is added, and open readers see the old content"):
    withTempDir { dir =>
      val f    = fixture(dir)
      val file = rar5(
        dir.resolve("links.rar"),
        Seq(DirSpec("src/"), FileSpec("src/main.txt", "main")),
        symlink = Some("sym" -> "src/main.txt"),
        hardlink = Some("hard" -> "src/main.txt")
      )
      Using.resource(f.provider.open(f.root(file))) { s =>
        assert(s.capabilities.contains(VfsCapability.Write))
        writeText(s, "a.txt", "added")
        Using.resource(s.read(VfsPath.of("src/main.txt"))) { reader =>
          s.sync()
          val buffer = java.nio.ByteBuffer.allocate(4)
          while buffer.hasRemaining && reader.read(buffer) >= 0 do ()
          assert(new String(buffer.array(), UTF_8) == "main")
        }
        assert(s.stat(VfsPath.of("sym")).kind == EntryKind.Symlink)
        assert(readText(s, "sym") == "main")
        assert(readText(s, "hard") == "main")
      }
      val entries = RarArchive.open(file).entries
      assert(entries.count(_.link.exists { case RarLink.Hard(_) => true; case _ => false }) == 1)
      assert(entries.exists(_.link.contains(RarLink.Symbolic("src/main.txt"))))
      // The target of a hard link can go; its other name keeps the content.
      Using.resource(f.provider.open(f.root(file)))(_.delete(VfsPath.of("src/main.txt")))
      Using.resource(f.provider.open(f.root(file)))(s => assert(readText(s, "hard") == "main"))
    }

  test("Solid RAR archives are packed again as solid ones"):
    withTempDir { dir =>
      val f    = fixture(dir)
      val file = dir.resolve("solid.rar")
      Using.resource(RarWriter.create(file, Some(100))) { writer =>
        Seq("z.txt" -> "one and two", "m/x.txt" -> "one and two and three", "a.txt" -> "two and three").foreach { (name, text) =>
          writer.addFile(name, None, text.length, () => new java.io.ByteArrayInputStream(text.getBytes(UTF_8)))
        }
        writer.finish()
      }
      Using.resource(f.provider.open(f.root(file))) { s =>
        s.delete(VfsPath.of("m/x.txt"))
        writeText(s, "m/new.txt", "one and two and four")
      }
      assert(RarArchive.open(file).isSolid)
      assert(rarEntries(file) ==
        Map("m" -> "<dir>", "z.txt" -> "one and two", "a.txt" -> "two and three", "m/new.txt" -> "one and two and four"))
    }

  test("RAR 4 stays read-only"):
    withTempDir { dir =>
      val f    = fixture(dir)
      val file = rar4(dir.resolve("ro.rar"), Seq(FileSpec("a.txt", "a")))
      Using.resource(f.provider.open(f.root(file))) { s =>
        assert(!s.capabilities.contains(VfsCapability.Write))
        assert(readText(s, "a.txt") == "a")
      }
    }

  test("Compressed tar formats other than gzip are read-only"):
    withTempDir { dir =>
      val f    = fixture(dir)
      val file = tar(dir.resolve("ro.tar.xz"), TarKind.Xz, Seq(FileSpec("a.txt", "a")))
      Using.resource(f.provider.open(f.root(file))) { s =>
        assert(!s.capabilities.contains(VfsCapability.Write))
        assert(intercept[VfsException](writeText(s, "b.txt", "b")).error.isInstanceOf[VfsError.Unsupported])
      }
    }

  test("A cancelled sync leaves the container untouched and the changes pending"):
    withTempDir { dir =>
      val f      = fixture(dir)
      val file   = zip(dir.resolve("cancel.zip"), Seq(FileSpec("a.txt", "a")))
      val before = Files.readAllBytes(file)
      Using.resource(f.provider.open(f.root(file))) { s =>
        writeText(s, "b.txt", "b")
        val token = new CancelToken
        token.cancel()
        assert(intercept[VfsException](s.sync()(using token)).error == VfsError.Cancelled)
        assert(java.util.Arrays.equals(Files.readAllBytes(file), before))
        assert(Files.list(dir).iterator().asScala.forall(p => !p.getFileName.toString.endsWith(".jctmp")))
      }
      assert(jdkEntries(file) == Map("a.txt" -> "a", "b.txt" -> "b"))
    }
