package com.anjunar.jcommander.vfs.sftp

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import scala.util.Using

import com.jcraft.jsch.{JSch, KeyPair as JSchKeyPair}
import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*

final class SftpAuthSpec extends AnyFunSuite:

  given Cancel = Cancel.Uncancelled

  private def withFixture(body: SftpFixture => Unit): Unit =
    Using.resource(new SftpFixture) { f =>
      f.interaction.nextHostKey = HostKeyDecision.AcceptAndRemember
      body(f)
    }

  private def failure(body: => Any): VfsError =
    intercept[VfsException](body).error

  test("password auth asks once, after the host key, and connects"):
    withFixture { f =>
      val root = f.passwordProfile()
      f.answer("secret")
      Using.resource(f.provider().open(root)) { session =>
        assert(session.list(VfsPath.Root).flatten.toVector.isEmpty)
      }
      assert(f.interaction.hostKeyQuestions.size == 1)
      val requests = f.interaction.secretRequests.toVector
      assert(requests == Vector(SecretRequest("pw", "tester", "127.0.0.1", SecretKind.Password, failedBefore = false)))
      assert(f.secrets.values.isEmpty, "not remembered without the remember flag")
    }

  test("wrong password is asked again with failedBefore; remembered password is reused"):
    withFixture { f =>
      val root = f.passwordProfile()
      f.answer("wrong")
      f.answer("secret", remember = true)
      Using.resource(f.provider().open(root))(_ => ())
      assert(f.interaction.secretRequests.map(_.failedBefore) == Seq(false, true))
      assert(f.secrets.values.get("sftp:pw").contains("secret"))

      Using.resource(f.provider().open(root))(_ => ())
      assert(f.interaction.secretRequests.size == 2, "stored password used without asking")
    }

  test("a wrong stored password is removed and the user is asked"):
    withFixture { f =>
      val root = f.passwordProfile()
      f.secrets.values("sftp:pw") = "outdated"
      f.answer("secret")
      Using.resource(f.provider().open(root))(_ => ())
      assert(f.secrets.removed.contains("sftp:pw"))
      assert(!f.secrets.values.contains("sftp:pw"))
      assert(f.interaction.secretRequests.map(_.failedBefore) == Seq(true))
    }

  test("unsupported secret store: never loads or stores"):
    withFixture { f =>
      val root = f.passwordProfile()
      f.secrets.supported = false
      f.secrets.values("sftp:pw") = "secret"
      f.answer("secret", remember = true)
      Using.resource(f.provider().open(root))(_ => ())
      assert(f.interaction.secretRequests.size == 1)
      assert(f.secrets.removed.isEmpty)
    }

  test("three wrong passwords end in AuthFailed; a dismissed prompt cancels"):
    withFixture { f =>
      val root = f.passwordProfile()
      Seq("a", "b", "c").foreach(f.answer(_))
      assert(failure(f.provider().open(root)) == VfsError.AuthFailed("password rejected"))
      assert(f.interaction.secretRequests.size == 3)

      assert(failure(f.provider().open(root)) == VfsError.Cancelled)
    }

  test("unknown profile is NotFound"):
    withFixture { f =>
      assert(failure(f.provider().open(RootRef.Remote("sftp", "nope"))) == VfsError.NotFound("sftp profile 'nope'"))
    }

  test("unreachable host is ConnectionLost"):
    withFixture { f =>
      val port = f.server.port
      f.server.close()
      val root = f.passwordProfile()
      assert(failure(f.provider().open(root)).isInstanceOf[VfsError.ConnectionLost])
      assert(port > 0)
    }

  test("host key: asked and remembered once, changed key asks with the old fingerprint, reject fails"):
    withFixture { f =>
      val root     = f.passwordProfile()
      val provider = f.provider()
      f.secrets.values("sftp:pw") = "secret"

      Using.resource(provider.open(root))(_ => ())
      val first = f.interaction.hostKeyQuestions.toVector
      assert(first.size == 1)
      val oldFingerprint = SftpSupport.sha256Fingerprint(TestSftpServer.blob(f.hostKey.getPublic))
      assert(first.head == HostKeyQuestion("127.0.0.1", f.server.port, "ecdsa-sha2-nistp256", oldFingerprint, None))
      val line = Files.readString(f.appKnownHosts, UTF_8)
      assert(line.startsWith(s"[127.0.0.1]:${f.server.port} ecdsa-sha2-nistp256 "))

      Using.resource(provider.open(root))(_ => ())
      assert(f.interaction.hostKeyQuestions.size == 1, "remembered key is not asked again")

      val newKey = TestSftpServer.newHostKey()
      f.server.setHostKey(newKey)
      f.interaction.nextHostKey = HostKeyDecision.Reject
      assert(failure(provider.open(root)) == VfsError.AuthFailed("host key rejected"))
      val changed = f.interaction.hostKeyQuestions.last
      assert(changed.known.contains(oldFingerprint))
      assert(changed.fingerprint == SftpSupport.sha256Fingerprint(TestSftpServer.blob(newKey.getPublic)))

      f.interaction.nextHostKey = HostKeyDecision.AcceptOnce
      Using.resource(provider.open(root))(_ => ())
      Using.resource(provider.open(root))(_ => ())
      assert(f.interaction.hostKeyQuestions.size == 4, "AcceptOnce is not remembered across connections")

      f.interaction.nextHostKey = HostKeyDecision.AcceptAndRemember
      Using.resource(provider.open(root))(_ => ())
      Using.resource(provider.open(root))(_ => ())
      assert(f.interaction.hostKeyQuestions.size == 5)
      val lines = Files.readAllLines(f.appKnownHosts, UTF_8)
      assert(lines.size == 1, "the changed key replaced the old entry")
    }

  test("rejecting an unknown host key fails before any password prompt"):
    withFixture { f =>
      val root = f.passwordProfile()
      f.interaction.nextHostKey = HostKeyDecision.Reject
      f.answer("secret")
      assert(failure(f.provider().open(root)) == VfsError.AuthFailed("host key rejected"))
      assert(f.interaction.secretRequests.isEmpty)
      assert(!Files.exists(f.appKnownHosts))
    }

  test("user known_hosts is honoured read-only"):
    withFixture { f =>
      val blob = TestSftpServer.blob(f.hostKey.getPublic)
      val entry = s"[127.0.0.1]:${f.server.port} ecdsa-sha2-nistp256 ${java.util.Base64.getEncoder.encodeToString(blob)}\n"
      Files.writeString(f.userSsh.resolve("known_hosts"), entry, UTF_8)
      val root = f.passwordProfile()
      f.secrets.values("sftp:pw") = "secret"
      Using.resource(f.provider().open(root))(_ => ())
      assert(f.interaction.hostKeyQuestions.isEmpty)
      assert(!Files.exists(f.appKnownHosts))
    }

  private def generateKey(f: SftpFixture, file: java.nio.file.Path, passphrase: Option[String]): Unit =
    val jsch = new JSch()
    val kp   = JSchKeyPair.genKeyPair(jsch, JSchKeyPair.ECDSA, 256)
    passphrase match
      case Some(p) => kp.writeOpenSSHv1PrivateKey(file.toString, p.getBytes(UTF_8))
      case None    => kp.writeOpenSSHv1PrivateKey(file.toString)
    f.server.authorizedKey = Some(kp.getPublicKeyBlob)
    kp.dispose()

  test("public key auth with an encrypted key file asks for the passphrase"):
    withFixture { f =>
      val keyFile = f.base.resolve("client_key")
      generateKey(f, keyFile, Some("kp-secret"))
      val root = f.keyProfile("key", Some(keyFile.toString))
      f.answer("wrong")
      f.answer("kp-secret", remember = true)
      Using.resource(f.provider().open(root)) { session =>
        assert(session.stat(VfsPath.Root).isDirectory)
      }
      assert(f.interaction.secretRequests.map(r => (r.kind, r.failedBefore)) ==
        Seq(SecretKind.KeyPassphrase -> false, SecretKind.KeyPassphrase -> true))
      assert(f.secrets.values.get("sftp:key:passphrase").contains("kp-secret"))

      Using.resource(f.provider().open(root))(_ => ())
      assert(f.interaction.secretRequests.size == 2)
    }

  test("public key auth falls back to the default keys in ~/.ssh"):
    withFixture { f =>
      generateKey(f, f.userSsh.resolve("id_ecdsa"), None)
      val root = f.keyProfile("default-key", None)
      Using.resource(f.provider().open(root))(_ => ())
      assert(f.interaction.secretRequests.isEmpty)
    }

  test("public key auth: missing key file or rejected key"):
    withFixture { f =>
      val missing = f.keyProfile("missing", Some(f.base.resolve("nope").toString))
      assert(failure(f.provider().open(missing)).isInstanceOf[VfsError.AuthFailed])

      assert(failure(f.provider().open(f.keyProfile("none", None))) == VfsError.AuthFailed("no private key found"))

      generateKey(f, f.userSsh.resolve("id_ed25519"), None)
      f.server.authorizedKey = None
      assert(failure(f.provider().open(f.keyProfile("rejected", None))) == VfsError.AuthFailed("public key rejected"))
    }
