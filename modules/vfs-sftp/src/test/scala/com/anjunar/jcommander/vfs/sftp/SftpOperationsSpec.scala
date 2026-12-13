package com.anjunar.jcommander.vfs.sftp

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import java.util.concurrent.{Callable, Executors, TimeUnit}
import scala.jdk.CollectionConverters.*
import scala.util.Using

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*

final class SftpOperationsSpec extends AnyFunSuite:

  given Cancel = Cancel.Uncancelled

  private def withSession(directory: Option[String] = None)(body: (SftpFixture, VfsSession) => Unit): Unit =
    Using.resource(new SftpFixture) { f =>
      f.interaction.nextHostKey = HostKeyDecision.AcceptOnce
      f.secrets.values("sftp:pw") = "secret"
      Using.resource(f.provider().open(f.passwordProfile(directory = directory)))(session => body(f, session))
    }

  private def write(session: VfsSession, path: VfsPath, text: String, mode: WriteMode = WriteMode.Overwrite): Unit =
    Using.resource(session.write(path, mode))(_.writeAll(text.getBytes(UTF_8)))

  private def readText(session: VfsSession, path: VfsPath): String =
    Using.resource(session.read(path))(ch => new String(ch.readAllBytes(1 << 20), UTF_8))

  private def failure(body: => Any): VfsError = intercept[VfsException](body).error

  test("capabilities, home and profile directory"):
    withSession() { (f, session) =>
      assert(session.capabilities == Set(VfsCapability.Write, VfsCapability.Rename, VfsCapability.RandomAccess))
      assert(session.home.contains(VfsPath.Root))
      assert(session.localPath(VfsPath.of("/x")).isEmpty)
    }
    withSession(directory = Some("start")) { (f, session) =>
      // Missing directory falls back to the server's home.
      assert(session.home.contains(VfsPath.Root))
      session.createDirectory(VfsPath.of("/start"))
      assert(session.home.contains(VfsPath.of("/start")))
    }

  test("write modes, read, stat attributes"):
    withSession() { (f, session) =>
      val file = VfsPath.of("/notes.txt")
      write(session, file, "one", WriteMode.CreateNew)
      assert(failure(write(session, file, "x", WriteMode.CreateNew)).isInstanceOf[VfsError.AlreadyExists])
      write(session, file, "-two", WriteMode.Append)
      assert(readText(session, file) == "one-two")
      write(session, file, "new", WriteMode.Overwrite)
      assert(readText(session, file) == "new")
      write(session, VfsPath.of("/appended.txt"), "fresh", WriteMode.Append)
      assert(readText(session, VfsPath.of("/appended.txt")) == "fresh")

      val entry = session.stat(file)
      assert(entry.name == "notes.txt")
      assert(entry.kind == EntryKind.File)
      assert(entry.size.contains(3L))
      assert(entry.modified.exists(m => math.abs(m.getEpochSecond - java.time.Instant.now().getEpochSecond) < 120))
      assert(!entry.attributes.hidden)
      assert(entry.attributes.posixPermissions.forall(_.length == 9))
      assert(Files.readString(f.root.resolve("notes.txt"), UTF_8) == "new")

      write(session, VfsPath.of("/.profile"), "x")
      assert(session.stat(VfsPath.of("/.profile")).attributes.hidden)

      val rootEntry = session.stat(VfsPath.Root)
      assert(rootEntry.isDirectory && rootEntry.name == "/")
    }

  test("a copied file keeps the modification time of its source"):
    withSession() { (f, session) =>
      val file = VfsPath.of("/kopie [1].txt")
      write(session, file, "copied")
      val earlier = java.time.Instant.parse("2024-03-01T08:15:30Z")
      session.preserveCopyMetadata(file, Entry("kopie [1].txt", EntryKind.File, Some(6L), Some(earlier)))
      assert(session.stat(file).modified.contains(earlier))
      assert(Files.getLastModifiedTime(f.root.resolve("kopie [1].txt")).toInstant == earlier)
    }

  test("error mapping: missing, not a directory, directory as file, existing directory"):
    withSession() { (f, session) =>
      assert(failure(session.stat(VfsPath.of("/missing"))) == VfsError.NotFound("/missing"))
      assert(failure(session.read(VfsPath.of("/missing"))) == VfsError.NotFound("/missing"))
      assert(failure(session.list(VfsPath.of("/missing"))) == VfsError.NotFound("/missing"))
      assert(failure(session.delete(VfsPath.of("/missing"))) == VfsError.NotFound("/missing"))
      assert(failure(session.rename(VfsPath.of("/missing"), VfsPath.of("/x"))) == VfsError.NotFound("/missing"))
      assert(failure(session.createDirectory(VfsPath.of("/no/such/parent"))).isInstanceOf[VfsError.NotFound])

      write(session, VfsPath.of("/file"), "data")
      assert(failure(session.list(VfsPath.of("/file"))) == VfsError.NotDirectory("/file"))

      session.createDirectory(VfsPath.of("/dir"))
      assert(failure(session.createDirectory(VfsPath.of("/dir"))) == VfsError.AlreadyExists("/dir"))
      assert(failure(session.write(VfsPath.of("/dir"), WriteMode.Overwrite)) == VfsError.AlreadyExists("/dir"))
      assert(failure(session.read(VfsPath.of("/dir"))) == VfsError.NotFound("/dir"))
      assert(failure(session.rename(VfsPath.of("/file"), VfsPath.of("/dir"))) == VfsError.AlreadyExists("/dir"))
      assert(failure(session.delete(VfsPath.Root)) == VfsError.AccessDenied("/"))
    }

  test("list streams batches of 256, rename and delete"):
    withSession() { (f, session) =>
      val dir = VfsPath.of("/many")
      session.createDirectory(dir)
      (1 to 600).foreach(i => Files.writeString(f.root.resolve("many").resolve(f"file$i%03d.txt"), i.toString))
      val batches = session.list(dir).toVector
      assert(batches.map(_.size) == Vector(256, 256, 88))
      assert(batches.flatten.map(_.name).toSet == (1 to 600).map(i => f"file$i%03d.txt").toSet)
      assert(batches.flatten.forall(e => e.kind == EntryKind.File && e.size.isDefined))

      assert(session.list(VfsPath.of("/many/../many")).flatten.size == 600)
      session.rename(dir / "file001.txt", VfsPath.of("/moved.txt"))
      assert(readText(session, VfsPath.of("/moved.txt")) == "1")
      assert(failure(session.delete(dir)) == VfsError.DirectoryNotEmpty("/many"))
      session.list(dir).flatten.foreach(e => session.delete(dir / e.name))
      session.delete(dir)
      assert(failure(session.stat(dir)).isInstanceOf[VfsError.NotFound])
      assert(session.list(VfsPath.Root).flatten.map(_.name).toVector == Vector("moved.txt"))
    }

  test("names with glob characters, spaces and umlauts"):
    withSession() { (f, session) =>
      val names = Seq("star*name.txt", "what?.txt", "with space.txt", "Grüße.txt", "[brackets].txt")
      val usable = names.filter(n => scala.util.Try(Paths.get(f.root.toString, n)).isSuccess)
      val dir = VfsPath.of("/odd")
      session.createDirectory(dir)
      val created = usable.filter { n =>
        scala.util.Try(write(session, dir / n, n)).isSuccess
      }
      assert(created.contains("with space.txt") && created.contains("Grüße.txt"))
      created.foreach(n => assert(readText(session, dir / n) == n))
      assert(session.list(dir).flatten.map(_.name).toSet == created.toSet)
      created.foreach(n => session.delete(dir / n))
    }

  test("openRandom reads at arbitrary positions"):
    withSession() { (f, session) =>
      val data = Array.tabulate[Byte](300000)(i => (i * 31 + 7).toByte)
      Files.write(f.root.resolve("blob.bin"), data)
      Using.resource(session.openRandom(VfsPath.of("/blob.bin")).get) { ch =>
        assert(ch.size == data.length.toLong)
        def check(pos: Int, len: Int): Unit =
          val buf = ByteBuffer.allocate(len)
          var total = 0
          var eof   = false
          while buf.hasRemaining && !eof do
            val n = ch.read(pos.toLong + total, buf)
            if n < 0 then eof = true else total += n
          val expected = data.slice(pos, math.min(pos + len, data.length))
          assert(buf.array().take(total).sameElements(expected), s"at $pos")
        check(0, 1000)
        check(1000, 5000)       // continues the cached stream
        check(250000, 100000)   // jumps forward, reads to EOF
        check(10, 10)           // jumps backward
        assert(ch.read(data.length.toLong, ByteBuffer.allocate(4)) == -1)
      }
    }

  test("symlinks: lstat kind, link target and listable directory links"):
    withSession() { (f, session) =>
      Files.createDirectories(f.root.resolve("real"))
      Files.writeString(f.root.resolve("real").resolve("inside.txt"), "in")
      val linked =
        try
          Files.createSymbolicLink(f.root.resolve("link"), Paths.get("real"))
          true
        catch case _: Exception => false
      if !linked then cancel("symbolic links cannot be created on this machine")
      val entry = session.stat(VfsPath.of("/link"))
      assert(entry.kind == EntryKind.Symlink)
      assert(entry.attributes.directoryTarget)
      assert(entry.isDirectory)
      assert(entry.linkTarget.exists(_.endsWith("real")))
      assert(session.list(VfsPath.of("/link")).flatten.map(_.name).toVector == Vector("inside.txt"))
      val listed = session.list(VfsPath.Root).flatten.find(_.name == "link").get
      assert(listed.kind == EntryKind.Symlink && listed.attributes.directoryTarget)
      session.delete(VfsPath.of("/link"))
      assert(Files.exists(f.root.resolve("real").resolve("inside.txt")), "deleting a link keeps the target")
    }

  test("concurrent use of one session from several threads"):
    withSession() { (f, session) =>
      (1 to 20).foreach(i => Files.writeString(f.root.resolve(s"c$i.txt"), s"content $i"))
      val pool = Executors.newFixedThreadPool(12)
      try
        val tasks = (1 to 20).map { i =>
          new Callable[String]:
            override def call(): String =
              given Cancel = Cancel.Uncancelled
              val entry = session.stat(VfsPath.of(s"/c$i.txt"))
              assert(entry.size.contains(s"content $i".length.toLong))
              readText(session, VfsPath.of(s"/c$i.txt"))
        }
        val results = pool.invokeAll(tasks.asJava, 60, TimeUnit.SECONDS).asScala.map(_.get())
        assert(results.toSet == (1 to 20).map(i => s"content $i").toSet)
      finally pool.shutdownNow()
    }

  test("transparent reconnect after the server dropped the session"):
    withSession() { (f, session) =>
      write(session, VfsPath.of("/a.txt"), "alpha")
      assert(f.server.activeSessions == 1)
      f.server.dropSessions()
      assert(readText(session, VfsPath.of("/a.txt")) == "alpha")
      assert(session.list(VfsPath.Root).flatten.map(_.name).toVector == Vector("a.txt"))
      assert(f.interaction.secretRequests.isEmpty)
      assert(f.interaction.hostKeyQuestions.size == 1, "AcceptOnce holds for the reconnect of the same session")

      // A drop in the middle of a stream: the read channel reopens at its offset.
      // The file is far larger than JSch's read-ahead, so the rest must come from a new connection.
      val big = Array.tabulate[Byte](8 * 1024 * 1024)(i => (i % 251).toByte)
      Files.write(f.root.resolve("big.bin"), big)
      Using.resource(session.read(VfsPath.of("/big.bin"))) { ch =>
        val first = ByteBuffer.allocate(1000)
        while first.hasRemaining do ch.read(first)
        f.server.dropSessions()
        assert(f.server.activeSessions == 0)
        val rest = ch.readAllBytes(16 << 20)
        assert((first.array() ++ rest).sameElements(big))
      }
      assert(f.server.activeSessions == 1, "the stream reconnected")

      Using.resource(session.openRandom(VfsPath.of("/big.bin")).get) { ch =>
        val a = ByteBuffer.allocate(100)
        assert(ch.read(0L, a) > 0)
        f.server.dropSessions()
        val b = ByteBuffer.allocate(100)
        val n = ch.read(5000000L, b)
        assert(n > 0 && b.array().take(n).sameElements(big.slice(5000000, 5000000 + n)))
      }
    }

  test("cancellation"):
    withSession() { (f, session) =>
      val token = new CancelToken
      token.cancel()
      assert(failure(session.stat(VfsPath.Root)(using token)) == VfsError.Cancelled)
      assert(failure(session.list(VfsPath.Root)(using token)) == VfsError.Cancelled)

      (1 to 300).foreach(i => Files.writeString(f.root.resolve(s"x$i"), "x"))
      val live = new CancelToken
      val it   = session.list(VfsPath.Root)(using live)
      assert(it.hasNext)
      it.next()
      live.cancel()
      assert(intercept[VfsException](it.hasNext).error == VfsError.Cancelled)
      // The session stays usable.
      assert(session.list(VfsPath.Root).flatten.size == 300)
    }
