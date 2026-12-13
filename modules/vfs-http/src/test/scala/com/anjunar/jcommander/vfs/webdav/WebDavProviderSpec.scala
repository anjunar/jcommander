package com.anjunar.jcommander.vfs.webdav

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import scala.util.{Random, Using}

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.VfsProviderContractSuite
import com.anjunar.jcommander.vfs.http.{HttpFixture, HttpTestKit}

final class WebDavProviderSpec extends VfsProviderContractSuite:

  private final class Setup(val fixture: HttpFixture, val server: FakeWebDavServer, val provider: WebDavVfsProvider, val files: Path):
    val root: RootRef = RootRef.Remote("webdav", "dav")

  private def withServer(scheme: String = "basic", storeSecret: Boolean = true, tls: Boolean = false, user: String = "tester")(
      run: Setup => Unit
  ): Unit =
    Using.resource(new HttpFixture) { fixture =>
      val files  = Files.createDirectories(fixture.base.resolve("served"))
      Files.createDirectories(files.resolve("work"))
      val secure = Option.when(tls)(HttpTestKit.selfSigned(fixture.base))
      Using.resource(new FakeWebDavServer(files, secure)) { server =>
        server.scheme = scheme
        fixture.profile(RemoteEndpoint("dav", "127.0.0.1", server.port, user, RemoteAuth.Password,
          directory = Some("dav"), protocol = "webdav", tls = tls))
        if storeSecret then fixture.secrets.store("webdav:dav", "secret".toCharArray)
        val provider = new WebDavVfsProvider(fixture.remoteProfiles, fixture.interaction, fixture.secrets, fixture.directories)
        provider.settings = fixture.settings
        run(new Setup(fixture, server, provider, files))
      }
    }

  override protected def withProviderSandbox(run: (VfsProvider, RootRef, VfsPath) => Unit): Unit =
    withServer()(setup => run(setup.provider, setup.root, VfsPath(Seq("work"))))

  private def write(session: VfsSession, path: VfsPath, bytes: Array[Byte], mode: WriteMode = WriteMode.CreateNew)(using Cancel): Unit =
    Using.resource(session.write(path, mode))(_.writeAll(bytes))

  private def read(session: VfsSession, path: VfsPath)(using Cancel): Array[Byte] =
    Using.resource(session.read(path))(_.readAllBytes(Int.MaxValue))

  test("Digest sign-in, a stale nonce renewed without asking, names that need escaping, ranges and uploads with a length"):
    withServer(scheme = "digest") { setup =>
      given Cancel = Cancel.Uncancelled
      Using.resource(setup.provider.open(setup.root)) { session =>
        val name  = "Grüße #1 50% [neu].txt"
        val bytes = new Array[Byte](300 * 1024)
        new Random(3).nextBytes(bytes)
        write(session, VfsPath(Seq("work", name)), bytes)
        assert(Files.readAllBytes(setup.files.resolve("work").resolve(name)).sameElements(bytes))
        assert(setup.server.chunkedPuts == 0)
        assert(setup.server.putLengths.last.contains(bytes.length.toString))

        setup.server.staleOnce = true
        val listed = session.list(VfsPath(Seq("work"))).toVector
        assert(listed.flatten.map(_.name) == Vector(name))
        assert(setup.fixture.interaction.secretRequests.isEmpty)

        for ranges <- Seq(true, false) do
          setup.server.ranges = ranges
          val channel = session.openRandom(VfsPath(Seq("work", name))).get
          try
            assert(channel.size == bytes.length.toLong)
            val buffer = ByteBuffer.allocate(500)
            assert(channel.read(200000L, buffer) > 0)
            buffer.flip()
            val part = new Array[Byte](buffer.remaining())
            buffer.get(part)
            assert(part.sameElements(bytes.slice(200000, 200000 + part.length)), s"ranges = $ranges")
            assert(channel.read(bytes.length.toLong, ByteBuffer.allocate(10)) == -1)
          finally channel.close()

        // Folders with more entries than one batch come in several.
        (1 to 7).foreach(i => write(session, VfsPath(Seq("work", s"f$i.txt")), Array[Byte](i.toByte)))
        val batches = session.list(VfsPath(Seq("work"))).toVector
        assert(batches.size >= 3)
        assert(batches.flatten.size == 8)
      }
    }

  test("rename, replacing commit and append; a file is no folder; folders are deleted only when empty"):
    withServer() { setup =>
      given Cancel = Cancel.Uncancelled
      Using.resource(setup.provider.open(setup.root)) { session =>
        val a = VfsPath(Seq("work", "a.txt"))
        val b = VfsPath(Seq("work", "b.txt"))
        write(session, a, "eins".getBytes(UTF_8))
        write(session, b, "zwei".getBytes(UTF_8))
        assert(intercept[VfsException](session.rename(a, b)).error.isInstanceOf[VfsError.AlreadyExists])
        assert(intercept[VfsException](session.commitCopy(a, b, replace = false)).error.isInstanceOf[VfsError.AlreadyExists])
        session.commitCopy(a, b, replace = true)
        assert(new String(read(session, b), UTF_8) == "eins")
        assert(intercept[VfsException](session.stat(a)).error.isInstanceOf[VfsError.NotFound])

        write(session, b, " und zwei".getBytes(UTF_8), WriteMode.Append)
        assert(new String(read(session, b), UTF_8) == "eins und zwei")
        write(session, b, "neu".getBytes(UTF_8), WriteMode.Overwrite)
        assert(new String(read(session, b), UTF_8) == "neu")

        assert(intercept[VfsException](session.list(b)).error.isInstanceOf[VfsError.NotDirectory])
        assert(intercept[VfsException](session.createDirectory(VfsPath(Seq("work")))).error.isInstanceOf[VfsError.AlreadyExists])
        assert(intercept[VfsException](session.createDirectory(VfsPath(Seq("missing", "x")))).error.isInstanceOf[VfsError.NotFound])

        val folder = VfsPath(Seq("work", "folder"))
        session.createDirectory(folder)
        session.rename(b, folder / "b.txt")
        val moved = VfsPath(Seq("work", "moved"))
        session.rename(folder, moved)
        assert(new String(read(session, moved / "b.txt"), UTF_8) == "neu")
        assert(intercept[VfsException](session.delete(moved)).error.isInstanceOf[VfsError.DirectoryNotEmpty])
        session.delete(moved / "b.txt")
        session.delete(moved)
        assert(session.list(VfsPath(Seq("work"))).flatten.isEmpty)
        assert(session.stat(VfsPath.Root).kind == EntryKind.Directory)
      }
    }

  test("the password comes from the user when the vault has none; a wrong one is asked again"):
    withServer(storeSecret = false) { setup =>
      given Cancel = Cancel.Uncancelled
      setup.fixture.answer("falsch")
      setup.fixture.answer("secret", remember = true)
      Using.resource(setup.provider.open(setup.root)) { session =>
        val requests = setup.fixture.interaction.secretRequests
        assert(requests.map(r => (r.kind, r.failedBefore)) == Seq((SecretKind.Password, false), (SecretKind.Password, true)))
        assert(setup.fixture.secrets.values.get("webdav:dav").contains("secret"))
        assert(session.list(VfsPath.Root).flatten.map(_.name).toVector == Vector("work"))
      }
    }

  test("a server without sign-in needs no user; one that wants a sign-in says so without a user"):
    withServer(scheme = "none", storeSecret = false, user = "") { setup =>
      given Cancel = Cancel.Uncancelled
      Using.resource(setup.provider.open(setup.root))(session => assert(session.list(VfsPath.Root).flatten.nonEmpty))
      setup.server.scheme = "basic"
      val error = intercept[VfsException](setup.provider.open(setup.root)).error
      assert(error == VfsError.AuthFailed("sign-in required"))
      assert(setup.fixture.interaction.secretRequests.isEmpty)
    }

  test("HTTPS with a certificate the system does not trust: asked once like a host key, remembered, then trusted"):
    withServer(tls = true) { setup =>
      given Cancel = Cancel.Uncancelled
      val interaction = setup.fixture.interaction
      interaction.nextHostKey = HostKeyDecision.Reject
      assert(intercept[VfsException](setup.provider.open(setup.root)).error == VfsError.AuthFailed("certificate rejected"))
      assert(interaction.hostKeyQuestions.size == 1)
      val question = interaction.hostKeyQuestions.head
      assert(question.keyType == HostKeyQuestion.TlsCertificate)
      assert(question.host == "127.0.0.1" && question.port == setup.server.port)
      assert(question.fingerprint.startsWith("SHA256:") && question.known.isEmpty)

      interaction.nextHostKey = HostKeyDecision.AcceptAndRemember
      Using.resource(setup.provider.open(setup.root))(session => assert(session.list(VfsPath.Root).flatten.map(_.name).toVector == Vector("work")))
      val known = Files.readString(setup.fixture.config.resolve("known_certificates"))
      assert(known.contains(s"127.0.0.1:${setup.server.port} ${question.fingerprint}"))

      interaction.nextHostKey = HostKeyDecision.Reject
      Using.resource(setup.provider.open(setup.root))(session => assert(session.stat(VfsPath(Seq("work"))).kind == EntryKind.Directory))
      assert(interaction.hostKeyQuestions.size == 2)

      // Another certificate for the same server: asked again, with the one known so far.
      Files.writeString(setup.fixture.config.resolve("known_certificates"), s"127.0.0.1:${setup.server.port} SHA256:other\n")
      assert(intercept[VfsException](setup.provider.open(setup.root)).error == VfsError.AuthFailed("certificate rejected"))
      assert(interaction.hostKeyQuestions.last.known.contains("SHA256:other"))
    }

  test("a closed port is a lost connection, not a hang"):
    withServer() { setup =>
      given Cancel = Cancel.Uncancelled
      val free = new java.net.ServerSocket(0)
      val port = free.getLocalPort
      free.close()
      setup.fixture.profile(RemoteEndpoint("dav", "127.0.0.1", port, "tester", RemoteAuth.Password, directory = Some("dav"),
        protocol = "webdav", tls = false))
      assert(intercept[VfsException](setup.provider.open(setup.root)).error.isInstanceOf[VfsError.ConnectionLost])
    }
