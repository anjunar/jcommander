package com.anjunar.jcommander.rar

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, IOException}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.time.Instant
import java.util.HexFormat
import scala.jdk.CollectionConverters.*
import scala.util.{Random, Using}

import org.scalatest.funsuite.AnyFunSuite

/** Reads back what [[RarWriter]] writes. That rars reads it as well was checked by hand. */
class RarWriterSpec extends AnyFunSuite:

  private def fixture(name: String): Path = Path.of(getClass.getResource(s"/rars/rar50/$name").toURI)

  private def withDir[A](body: Path => A): A =
    val dir = Files.createTempDirectory("jc-rar-test")
    try body(dir)
    finally
      Using.resource(Files.list(dir))(_.iterator.asScala.toVector).foreach(Files.delete)
      Files.delete(dir)

  private def read(archive: RarArchive, entry: RarEntry): Array[Byte] =
    val out = new ByteArrayOutputStream
    archive.extract(entry, out)
    out.toByteArray

  private def contents(archive: RarArchive): Vector[(String, Seq[Byte])] =
    archive.entries.map(entry => entry.name -> read(archive, entry).toSeq)

  private def add(writer: RarWriter, name: String, content: Array[Byte], modified: Option[Instant] = None): Unit =
    writer.addFile(name, modified, content.length, () => new ByteArrayInputStream(content))

  private def copy(writer: RarWriter, archive: RarArchive, entry: RarEntry): Unit =
    writer.copy(entry, entry.name, entry.modified, () => new ByteArrayInputStream(read(archive, entry)))

  /** Writes an archive again with all of its entries, and `more`. */
  private def rewrite(archive: RarArchive, target: Path)(more: RarWriter => Unit = _ => ()): Unit =
    val size = archive.entries.flatMap(_.size).sum
    Using.resource(RarWriter.rewrite(target, archive, size)) { writer =>
      archive.entries.foreach(copy(writer, archive, _))
      more(writer)
      writer.finish()
    }

  private val random = new Random(5)

  private def bytes(size: Int)(value: Int => Int): Array[Byte] = Array.tabulate(size)(i => value(i).toByte)

  private lazy val text =
    val words = Vector.fill(500)(random.alphanumeric.take(2 + random.nextInt(8)).mkString)
    Iterator.continually(words(random.nextInt(words.length))).take(60000).mkString(" ").getBytes(UTF_8)

  /** Stereo sound with 16 bits. */
  private lazy val sound =
    bytes(300000) { i =>
      val sample = (math.sin(i / 4 / 40.0 + (i & 2)) * 9000 + random.nextInt(9)).toInt
      if (i & 1) == 0 then sample else sample >> 8
    }

  /** Calls to a few functions, as in machine code. */
  private lazy val code =
    val out = new ByteArrayOutputStream
    while out.size < 200000 do
      val target = (random.nextInt(40) * 4096) - out.size - 5
      out.write(0xe8)
      (0 until 4).foreach(i => out.write(target >> (8 * i)))
      out.write(Array[Byte](0x48, 0x89.toByte, random.nextInt(8).toByte, 0x90.toByte))
    out.toByteArray

  private lazy val samples = Vector(
    "empty"      -> Array.emptyByteArray,
    "one"        -> Array[Byte](42),
    "short"      -> "abcabcabcabc".getBytes(UTF_8),
    "text"       -> text,
    "sound"      -> sound,
    "code"       -> code,
    "noise"      -> random.nextBytes(150000),
    "zeros"      -> new Array[Byte](1000000),
    "one block"  -> text.take(64 << 10),
    "two blocks" -> (text.take(100000) ++ random.nextBytes(20000) ++ text.take((128 << 10) - 120000)),
    "far"        -> { val far = random.nextBytes(300000); far ++ far }
  )

  test("content of all kinds comes back, and is smaller where it can be"):
    withDir { dir =>
      Seq(None, Some(samples.map(_._2.length.toLong).sum)).foreach { solid =>
        val file = dir.resolve(s"$solid.rar")
        Using.resource(RarWriter.create(file, solid)) { writer =>
          samples.foreach((name, content) => add(writer, name, content))
          writer.finish()
        }
        val archive = RarArchive.open(file)
        assert(archive.isSolid == solid.isDefined)
        assert(contents(archive) == samples.map((name, content) => name -> content.toSeq))
        val packed = archive.entries.map(entry => entry.name -> entry.packedSize).toMap
        assert(packed("text") < text.length / 2)
        assert(packed("sound") < sound.length * 0.6, "delta filter")
        assert(packed("code") < code.length * 0.3, "x86 filter")
        assert(packed("zeros") < 1000)
        assert(packed("far") < 310000, "dictionary")
        if solid.isEmpty then assert(packed("noise") == 150000, "stored")
      }
    }

  test("a dictionary that is smaller than the content moves along"):
    withDir { dir =>
      val file = dir.resolve("a.rar")
      val part = random.nextBytes(90000)
      val much = Array.concat(Vector.fill(20)(random.nextBytes(70000) ++ part)*)
      // Solid archives take the size on trust, which gives a dictionary of 128 KiB here.
      Using.resource(RarWriter.create(file, Some(1))) { writer =>
        add(writer, "a", much)
        add(writer, "b", part)
        writer.finish()
      }
      val archive = RarArchive.open(file)
      assert(contents(archive) == Vector("a" -> much.toSeq, "b" -> part.toSeq))
      assert(archive.entries.head.packedSize > much.length)
      assert(archive.entries(1).packedSize < 1000)
    }

  test("names, times and directories are kept"):
    withDir { dir =>
      val file   = dir.resolve("a.rar")
      val second = Instant.parse("2024-02-29T12:34:56Z")
      val exact  = Instant.parse("2031-05-06T07:08:09.123456789Z")
      Using.resource(RarWriter.create(file)) { writer =>
        writer.addDirectory("Ordner", Some(second))
        add(writer, "Ordner/größe 日本 🎉.txt", "x".getBytes(UTF_8), Some(exact))
        add(writer, "whole", "y".getBytes(UTF_8), Some(second))
        add(writer, "none", "z".getBytes(UTF_8), None)
        add(writer, "too old", "z".getBytes(UTF_8), Some(Instant.parse("1950-01-01T00:00:00Z")))
        writer.finish()
      }
      val archive = RarArchive.open(file)
      assert(archive.entries.map(e => (e.name, e.isDirectory, e.modified)) == Vector(
        ("Ordner", true, Some(second)),
        ("Ordner/größe 日本 🎉.txt", false, Some(exact)),
        ("whole", false, Some(second)),
        ("none", false, None),
        ("too old", false, None)
      ))
    }

  test("an archive without entries has the bytes that RAR gives it"):
    withDir { dir =>
      val file = dir.resolve("a.rar")
      Using.resource(RarWriter.create(file))(_.finish())
      assert(HexFormat.of.formatHex(Files.readAllBytes(file)) == "526172211a070100" + "c51a3332" + "03010000" + "1d77565103050400")
      assert(RarArchive.open(file).entries.isEmpty)
      assert(RarArchive.open(file).canRewrite)
    }

  test("content that changes its size and a cancelled job stop the writer"):
    withDir { dir =>
      Using.resource(RarWriter.create(dir.resolve("a.rar"))) { writer =>
        intercept[IOException](writer.addFile("a", None, 5, () => new ByteArrayInputStream(new Array[Byte](4))))
      }
      Using.resource(RarWriter.create(dir.resolve("b.rar"))) { writer =>
        intercept[InterruptedException](
          writer.addFile("a", None, 5, () => new ByteArrayInputStream(new Array[Byte](5)), () => throw new InterruptedException)
        )
      }
    }

  for name <- Seq(
      "empty_file", "filter_arm", "filter_delta", "filter_e8e9", "flat_links", "m3_default", "rar723_rar5_compat_solid", "solid",
      "stored_blake2", "with_comment"
    )
  do
    test(s"$name can be written again, with another file"):
      withDir { dir =>
        val before = RarArchive.open(fixture(s"$name.rar"))
        val file   = dir.resolve("a.rar")
        rewrite(before, file)(add(_, "added", text))
        val after = RarArchive.open(file)
        assert(after.isSolid == before.isSolid)
        assert(contents(after) == contents(before) :+ ("added" -> text.toSeq))
        def rest(archive: RarArchive) =
          archive.entries.take(before.entries.length).map(e => (e.modified, e.size, e.link, e.unixMode, e.dosAttributes))
        assert(rest(after) == rest(before))
        assert(after.canRewrite)
      }

  test("encrypted entries and a comment are taken over as they are"):
    withDir { dir =>
      val file = dir.resolve("a.rar")
      rewrite(RarArchive.open(fixture("password_aes.rar")), file)()
      val original = RarArchive.open(fixture("password_aes.rar"), Some("password"))
      assert(contents(RarArchive.open(file, Some("password"))) == contents(original))
      assert(RarArchive.open(file).entries.forall(_.isEncrypted))

      val commented = dir.resolve("b.rar")
      rewrite(RarArchive.open(fixture("with_comment.rar")), commented)()
      assert(RarArchive.open(commented).layout.get.comments.map(_.length) == RarArchive.open(fixture("with_comment.rar")).layout.get.comments.map(_.length))
      assert(RarArchive.open(commented).layout.get.comments.nonEmpty)
    }

  test("entries can be renamed, left out, dated anew and linked"):
    withDir { dir =>
      val first = dir.resolve("a.rar")
      Using.resource(RarWriter.create(first)) { writer =>
        add(writer, "a", text, Some(Instant.ofEpochSecond(1000)))
        add(writer, "b", sound)
        writer.finish()
      }
      val before = RarArchive.open(first)
      val second = dir.resolve("b.rar")
      val time   = Some(Instant.ofEpochSecond(2000, 5))
      Using.resource(RarWriter.rewrite(second, before, text.length)) { writer =>
        writer.copy(before.entries.head, "new/a", time, () => throw new AssertionError("must not unpack"))
        writer.link(before.entries.head, "new/a", "again", time)
        writer.finish()
      }
      val after = RarArchive.open(second)
      assert(after.entries.map(e => (e.name, e.modified, e.link)) == Vector(("new/a", time, None), ("again", time, Some(RarLink.Copy("new/a")))))
      assert(contents(after).map(_._2).distinct == Vector(text.toSeq))
      assert(after.entries.head.packedSize == before.entries.head.packedSize)
    }

  test("archives that would lose something cannot be written again"):
    Seq(
      "with_recovery.rar", "rar723_unix_qo_rr_comment.rar", "solid_multivol.part01.rar", "encrypted_members_multivol.part1.rar"
    ).foreach(name => assert(!RarArchive.open(fixture(name)).canRewrite, name))
    assert(!RarArchive.open(fixture("header_encrypted.rar"), Some("password")).canRewrite)
    withDir { dir =>
      val whole = Files.readAllBytes(fixture("m3_default.rar"))
      val cut   = Files.write(dir.resolve("cut.rar"), whole.dropRight(3))
      assert(!RarArchive.open(cut).canRewrite)
      val longer = Files.write(dir.resolve("longer.rar"), whole ++ "tail".getBytes(UTF_8))
      assert(!RarArchive.open(longer).canRewrite)
      val stub = Files.write(dir.resolve("stub.exe"), "MZ program".getBytes(UTF_8) ++ whole)
      assert(!RarArchive.open(stub).canRewrite)
      val old = Path.of(getClass.getResource("/rars/rar15_40/rar250/SOLID.RAR").toURI)
      assert(!RarArchive.open(old).canRewrite)
      intercept[RarException](RarWriter.rewrite(dir.resolve("x.rar"), RarArchive.open(old), 0))
    }

  test("an archive that was opened to be kept can be read after another file took its place"):
    withDir { dir =>
      val file = Files.copy(fixture("solid.rar"), dir.resolve("a.rar"))
      Using.resource(RarArchive.open(file, keepOpen = true)) { before =>
        val expected = contents(before)
        val fresh    = dir.resolve("b.rar")
        Using.resource(RarWriter.create(fresh))(_.finish())
        Files.move(fresh, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        assert(contents(before) == expected)
        assert(RarArchive.open(file).entries.isEmpty)
      }
    }
