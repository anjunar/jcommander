package com.anjunar.jcommander.vfs.archive

import java.nio.file.{Files, Path}
import scala.util.Using

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.ScriptedInteraction

import ArchiveTestSupport.*

/** Encrypted archives: RAR, made by RAR for the tests of the `rar` module, and ZIP and 7z, made by 7-Zip,
  * Info-ZIP and pyzipper.
  */
final class ArchivePasswordSpec extends AnyFunSuite:
  given Cancel = Cancel.Uncancelled

  private def answers(passwords: String*): ScriptedInteraction =
    val interaction = new ScriptedInteraction
    passwords.foreach(p => interaction.secretAnswers.enqueue(SecretAnswer(p.toCharArray, remember = false)))
    interaction

  private def copyOf(dir: Path, name: String, folder: String = "rars"): Path =
    val target = dir.resolve("locked." + name.split('.').last)
    Using.resource(getClass.getResourceAsStream(s"/$folder/$name"))(in => Files.copy(in, target))
    target

  private def fileIn(session: VfsSession): VfsPath =
    def find(dir: VfsPath): Option[VfsPath] =
      val entries = session.list(dir).flatten.toVector
      entries.find(e => e.kind == EntryKind.File && e.size.exists(_ > 0)).map(e => dir / e.name)
        .orElse(entries.iterator.filter(_.isDirectory).map(e => find(dir / e.name)).collectFirst { case Some(path) => path })
    find(VfsPath.Root).get

  private def read(session: VfsSession, path: VfsPath)(using Cancel): Int =
    Using.resource(session.read(path))(_.readAllBytes(Int.MaxValue)).length

  private def error(body: => Any): VfsError = intercept[VfsException](body).error

  test("encrypted names: the password is asked on opening, again after a wrong one, and then kept"):
    Seq("rar50/header_encrypted.rar", "rar15_40/encrypted/header_rar420_password.rar").foreach { name =>
      withTempDir { dir =>
        val interaction = answers("wrong", "password")
        val f           = fixture(dir, interaction)
        val file        = copyOf(dir, name)
        Using.resource(f.provider.open(f.root(file))) { s =>
          assert(read(s, fileIn(s)) > 0, name)
          assert(!s.capabilities.contains(VfsCapability.Write))
        }
        assert(interaction.secretRequests.map(r => (r.kind, r.host, r.failedBefore)) ==
          Seq((SecretKind.Archive, "locked.rar", false), (SecretKind.Archive, "locked.rar", true)))
        // A later session of the same archive does not ask again.
        Using.resource(f.provider.open(f.root(file)))(s => assert(read(s, fileIn(s)) > 0))
        assert(interaction.secretRequests.size == 2)
      }
    }

  test("encrypted content: the list shows without a password, reading asks for it once"):
    Seq(
      "rar50/password_aes.rar"                               -> "password",
      "rar15_40/encrypted/rar4_encrypted_files_and_dirs.rar" -> "test"
    ).foreach { (name, password) =>
      withTempDir { dir =>
        val interaction = answers("wrong", password)
        val f           = fixture(dir, interaction)
        Using.resource(f.provider.open(f.root(copyOf(dir, name)))) { s =>
          val path = fileIn(s)
          assert(interaction.secretRequests.isEmpty)
          assert(!s.capabilities.contains(VfsCapability.Write))
          assert(read(s, path) == s.stat(path).size.get, name)
          assert(read(s, path) == s.stat(path).size.get, name)
          assert(interaction.secretRequests.map(_.failedBefore) == Seq(false, true))
        }
      }
    }

  test("cancelling and three wrong passwords end the attempt; the next one asks again"):
    withTempDir { dir =>
      val interaction = answers()
      val f           = fixture(dir, interaction)
      Using.resource(f.provider.open(f.root(copyOf(dir, "rar50/password_aes.rar")))) { s =>
        val path = fileIn(s)
        assert(error(read(s, path)) == VfsError.Cancelled)
        Seq("a", "b", "c", "password").foreach(p => interaction.secretAnswers.enqueue(SecretAnswer(p.toCharArray, remember = false)))
        assert(error(read(s, path)) == VfsError.AuthFailed("password rejected"))
        assert(read(s, path) > 0)
      }
    }

  test("work the user did not start never asks, but uses a password that is known"):
    withTempDir { dir =>
      val interaction = answers("password")
      val f           = fixture(dir, interaction)
      val unattended  = Cancel.unattended(Cancel.Uncancelled)
      Using.resource(f.provider.open(f.root(copyOf(dir, "rar50/password_aes.rar")))) { s =>
        val path = fileIn(s)
        assert(error(read(s, path)(using unattended)) == VfsError.Unsupported(s"password of ${path.name.get}"))
        assert(interaction.secretRequests.isEmpty)
        assert(read(s, path) > 0)
        assert(read(s, path)(using unattended) > 0)
      }
    }

  private val text = (0 until 200).map(i => s"line $i of the text\n").mkString

  private def textOf(session: VfsSession, path: String)(using Cancel): String =
    val target = path.split('/').foldLeft(VfsPath.Root)(_ / _)
    new String(Using.resource(session.read(target))(_.readAllBytes(Int.MaxValue)), "UTF-8")

  private val made = Seq(
    "aes256.zip", "aes128.zip", "aes-stored.zip", "bzip2.zip", "crypto.zip", "deflate64.zip", "info-zip.zip", "info-zip-stored.zip",
    "content-lzma2.7z", "lzma1.7z", "stored.7z", "blocks.7z"
  )

  test("ZIP and 7z: reading asks for the password once, and the content is right"):
    made.foreach { name =>
      withTempDir { dir =>
        val interaction = answers("wrong", "geheim")
        val f           = fixture(dir, interaction)
        Using.resource(f.provider.open(f.root(copyOf(dir, name, "encrypted")))) { s =>
          assert(interaction.secretRequests.isEmpty, name)
          assert(!s.capabilities.contains(VfsCapability.Write), name)
          assert(textOf(s, "docs/text.txt") == text, name)
          assert(read(s, VfsPath.Root / "docs" / "noise.bin") == 700, name)
          assert(textOf(s, "docs/empty.txt") == "", name)
          assert(textOf(s, "docs/text.txt") == text, name)
          assert(interaction.secretRequests.map(_.failedBefore) == Seq(false, true), name)
        }
      }
    }

  test("ZIP written as a stream: the check byte comes from the time"):
    withTempDir { dir =>
      val f = fixture(dir, answers("wrong", "geheim"))
      Using.resource(f.provider.open(f.root(copyOf(dir, "info-zip-stream.zip", "encrypted")))) { s =>
        assert(textOf(s, "docs/text.txt") == text)
      }
    }

  test("7z with encrypted names: the password is asked on opening"):
    withTempDir { dir =>
      val interaction = answers("wrong", "geheim")
      val f           = fixture(dir, interaction)
      Using.resource(f.provider.open(f.root(copyOf(dir, "names.7z", "encrypted")))) { s =>
        assert(interaction.secretRequests.size == 2)
        assert(!s.capabilities.contains(VfsCapability.Write))
        assert(textOf(s, "docs/text.txt") == text)
        assert(interaction.secretRequests.size == 2)
      }
    }

  test("ZIP and 7z: entries can have different passwords or none"):
    Seq("two-passwords.zip", "two-passwords.7z").foreach { name =>
      withTempDir { dir =>
        val interaction = answers("first", "second")
        val f           = fixture(dir, interaction)
        Using.resource(f.provider.open(f.root(copyOf(dir, name, "encrypted")))) { s =>
          assert(!s.capabilities.contains(VfsCapability.Write), name)
          assert(textOf(s, "plain.txt") == "plain\n", name)
          assert(interaction.secretRequests.isEmpty, name)
          assert(textOf(s, "one.txt") == "one\n", name)
          assert(textOf(s, "two.txt") == "two\n", name)
          assert(textOf(s, "one.txt") == "one\n", name)
          assert(interaction.secretRequests.size == 2, name)
        }
      }
    }

  test("ZIP: a password with umlauts fits in UTF-8 and in the Windows code page"):
    Seq("umlaut-utf8.zip", "umlaut-cp1252.zip").foreach { name =>
      withTempDir { dir =>
        val f = fixture(dir, answers("schl\u00fcssel"))
        Using.resource(f.provider.open(f.root(copyOf(dir, name, "encrypted"))))(s => assert(textOf(s, "one.txt") == "one\n", name))
      }
    }

  test("ZIP: changed data does not pass the authentication code"):
    withTempDir { dir =>
      val file  = copyOf(dir, "aes-stored.zip", "encrypted")
      val bytes = Files.readAllBytes(file)
      // The text, stored without compression, takes up most of the archive.
      bytes(2500) = (bytes(2500) ^ 1).toByte
      Files.write(file, bytes)
      val f = fixture(dir, answers("geheim"))
      Using.resource(f.provider.open(f.root(file)))(s => assert(error(textOf(s, "docs/text.txt")).isInstanceOf[VfsError.IoFailure]))
    }

  test("7z layout: only encrypted archives are read-only"):
    withTempDir { dir =>
      val file = sevenZip(dir.resolve("plain.7z"), Seq(FileSpec("a.txt", "a"), DirSpec("d"), FileSpec("b.txt", "b")))
      val layout = SevenZipLayout.read(file).get
      assert(layout.blocks.forall(!_.encrypted))
      assert(layout.blockOf.count(_ >= 0) == 2)
    }
