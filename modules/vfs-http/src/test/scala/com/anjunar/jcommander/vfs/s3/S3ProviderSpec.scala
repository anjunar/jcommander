package com.anjunar.jcommander.vfs.s3

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import scala.util.{Random, Using}

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.VfsProviderContractSuite
import com.anjunar.jcommander.vfs.http.HttpFixture

final class S3ProviderSpec extends VfsProviderContractSuite:

  private final class Setup(val fixture: HttpFixture, val server: FakeS3Server, val provider: S3VfsProvider):
    val root: RootRef = RootRef.Remote("s3", "s3")

  private def withServer(storeSecret: Boolean = true)(run: Setup => Unit): Unit =
    Using.resource(new HttpFixture) { fixture =>
      Using.resource(new FakeS3Server()) { server =>
        server.createBucket("photos")
        server.createBucket("other")
        fixture.profile(RemoteEndpoint("s3", "127.0.0.1", server.port, server.accessKey, RemoteAuth.Password,
          directory = Some("photos"), protocol = "s3", tls = false))
        if storeSecret then fixture.secrets.store("s3:s3", "secret".toCharArray)
        val provider = new S3VfsProvider(fixture.remoteProfiles, fixture.interaction, fixture.secrets, fixture.directories)
        provider.settings = fixture.settings.copy(partSize = 64 * 1024, copyPartSize = 40 * 1024, singleCopyLimit = 100 * 1024)
        run(new Setup(fixture, server, provider))
      }
    }

  override protected def withProviderSandbox(run: (VfsProvider, RootRef, VfsPath) => Unit): Unit =
    withServer()(setup => run(setup.provider, setup.root, VfsPath(Seq("photos", "work"))))

  private def write(session: VfsSession, path: VfsPath, bytes: Array[Byte], mode: WriteMode = WriteMode.CreateNew)(using Cancel): Unit =
    Using.resource(session.write(path, mode))(_.writeAll(bytes))

  private def read(session: VfsSession, path: VfsPath)(using Cancel): Array[Byte] =
    Using.resource(session.read(path))(_.readAllBytes(Int.MaxValue))

  test("large files go up in parts and come back in ranges; folders page, move and copy on the server"):
    withServer() { setup =>
      given Cancel = Cancel.Uncancelled
      Using.resource(setup.provider.open(setup.root)) { session =>
        val big = new Array[Byte](200 * 1024)
        new Random(7).nextBytes(big)
        val bigPath = VfsPath(Seq("photos", "big.bin"))
        write(session, bigPath, big)
        assert(setup.server.requestCount("POST /photos/big.bin?uploads") == 1)
        assert(setup.server.openUploads == 0)
        assert(read(session, bigPath).sameElements(big))
        assert(session.stat(bigPath).size.contains(big.length.toLong))

        val random = session.openRandom(bigPath).get
        try
          val buffer = ByteBuffer.allocate(1000)
          assert(random.read(150000L, buffer) > 0)
          buffer.flip()
          val part = new Array[Byte](buffer.remaining())
          buffer.get(part)
          assert(part.sameElements(big.slice(150000, 150000 + part.length)))
        finally random.close()

        val folder = VfsPath(Seq("photos", "dir"))
        session.createDirectory(folder)
        (1 to 7).foreach(i => write(session, folder / s"file $i.txt", s"Inhalt $i".getBytes(UTF_8)))
        session.createDirectory(folder / "sub")
        val listed = session.list(folder).toVector
        assert(listed.size > 1) // the server pages by three
        assert(listed.flatten.map(_.name).sorted == ((1 to 7).map(i => s"file $i.txt") :+ "sub").sorted)
        assert(listed.flatten.find(_.name == "sub").exists(_.kind == EntryKind.Directory))

        val moved = VfsPath(Seq("photos", "moved"))
        session.rename(folder, moved)
        assert(intercept[VfsException](session.stat(folder)).error.isInstanceOf[VfsError.NotFound])
        assert(new String(read(session, moved / "file 3.txt"), UTF_8) == "Inhalt 3")
        assert(session.stat(moved / "sub").kind == EntryKind.Directory)

        // Bigger than one copy request may take: copied in parts on the server.
        val renamed = VfsPath(Seq("other", "big copy.bin"))
        session.rename(bigPath, renamed)
        assert(setup.server.content("other", "big copy.bin").exists(_.sameElements(big)))
        assert(setup.server.content("photos", "big.bin").isEmpty)

        write(session, VfsPath(Seq("other", "staged.part")), "neu".getBytes(UTF_8))
        val exists = intercept[VfsException](session.commitCopy(VfsPath(Seq("other", "staged.part")), renamed, replace = false))
        assert(exists.error.isInstanceOf[VfsError.AlreadyExists])
        session.commitCopy(VfsPath(Seq("other", "staged.part")), renamed, replace = true)
        assert(new String(read(session, renamed), UTF_8) == "neu")

        write(session, renamed, " und mehr".getBytes(UTF_8), WriteMode.Append)
        assert(new String(read(session, renamed), UTF_8) == "neu und mehr")
        assert(intercept[VfsException](session.list(renamed)).error.isInstanceOf[VfsError.NotDirectory])
      }
    }

  test("the secret comes from the user when the vault has none; a wrong one is asked again; the root lists the buckets"):
    withServer(storeSecret = false) { setup =>
      given Cancel = Cancel.Uncancelled
      setup.fixture.answer("falsch")
      setup.fixture.answer("secret", remember = true)
      Using.resource(setup.provider.open(setup.root)) { session =>
        val requests = setup.fixture.interaction.secretRequests
        assert(requests.map(r => (r.kind, r.failedBefore)) == Seq((SecretKind.AccessSecret, false), (SecretKind.AccessSecret, true)))
        assert(setup.fixture.secrets.values.get("s3:s3").contains("secret"))
        assert(session.list(VfsPath.Root).flatten.map(_.name).toVector == Vector("other", "photos"))
        assert(session.home.contains(VfsPath(Seq("photos"))))
      }
    }

  test("without an answer the sign-in ends; a wrong secret three times is rejected"):
    withServer(storeSecret = false) { setup =>
      given Cancel = Cancel.Uncancelled
      val cancelled = intercept[VfsException](setup.provider.open(setup.root))
      assert(cancelled.error == VfsError.Cancelled)
      (1 to 3).foreach(_ => setup.fixture.answer("falsch"))
      val rejected = intercept[VfsException](setup.provider.open(setup.root))
      assert(rejected.error.isInstanceOf[VfsError.AuthFailed])
    }

  test("a bucket in another region is asked there; a busy server once more"):
    withServer() { setup =>
      given Cancel = Cancel.Uncancelled
      setup.server.createBucket("ireland", region = "eu-west-1")
      setup.server.put("ireland", "a.txt", "Dublin")
      Using.resource(setup.provider.open(setup.root)) { session =>
        assert(new String(read(session, VfsPath(Seq("ireland", "a.txt"))), UTF_8) == "Dublin")
        setup.server.failNext = Some(503)
        assert(session.list(VfsPath(Seq("ireland"))).flatten.map(_.name).toVector == Vector("a.txt"))
      }
    }

  test("a cancelled upload leaves neither an object nor an open upload"):
    withServer() { setup =>
      Using.resource(setup.provider.open(setup.root)(using Cancel.Uncancelled)) { session =>
        val token = new CancelToken
        val path  = VfsPath(Seq("photos", "half.bin"))
        val channel = session.write(path, WriteMode.CreateNew)(using token)
        channel.writeAll(new Array[Byte](100 * 1024))(using token)
        assert(setup.server.openUploads == 1)
        token.cancel()
        channel.close()
        assert(setup.server.openUploads == 0)
        assert(setup.server.aborted == 1)
        given Cancel = Cancel.Uncancelled
        assert(intercept[VfsException](session.stat(path)).error.isInstanceOf[VfsError.NotFound])
      }
    }

  test("buckets are made and removed like folders of the root"):
    withServer() { setup =>
      given Cancel = Cancel.Uncancelled
      Using.resource(setup.provider.open(setup.root)) { session =>
        session.createDirectory(VfsPath(Seq("fresh")))
        assert(session.stat(VfsPath(Seq("fresh"))).kind == EntryKind.Directory)
        write(session, VfsPath(Seq("fresh", "x.txt")), "x".getBytes(UTF_8))
        assert(intercept[VfsException](session.delete(VfsPath(Seq("fresh")))).error.isInstanceOf[VfsError.DirectoryNotEmpty])
        session.delete(VfsPath(Seq("fresh", "x.txt")))
        session.delete(VfsPath(Seq("fresh")))
        assert(!session.list(VfsPath.Root).flatten.exists(_.name == "fresh"))
      }
    }
