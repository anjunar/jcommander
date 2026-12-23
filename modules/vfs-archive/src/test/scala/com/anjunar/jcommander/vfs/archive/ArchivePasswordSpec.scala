package com.anjunar.jcommander.vfs.archive

import java.nio.file.{Files, Path}
import scala.util.Using

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.ScriptedInteraction

import ArchiveTestSupport.*

/** Encrypted RAR archives, made by RAR for the tests of the `rar` module. */
final class ArchivePasswordSpec extends AnyFunSuite:
  given Cancel = Cancel.Uncancelled

  private def answers(passwords: String*): ScriptedInteraction =
    val interaction = new ScriptedInteraction
    passwords.foreach(p => interaction.secretAnswers.enqueue(SecretAnswer(p.toCharArray, remember = false)))
    interaction

  private def copyOf(dir: Path, name: String): Path =
    Using.resource(getClass.getResourceAsStream(s"/rars/$name"))(in => Files.copy(in, dir.resolve("locked.rar")))
    dir.resolve("locked.rar")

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
