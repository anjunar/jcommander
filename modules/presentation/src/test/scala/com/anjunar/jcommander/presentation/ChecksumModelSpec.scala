package com.anjunar.jcommander.presentation

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.core.*
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.{VfsSession, WriteMode}
import com.anjunar.jcommander.spi.testkit.{ManualAppThread, MemoryVfsProvider, ScriptedInteraction}

final class ChecksumModelSpec extends AnyFunSuite:
  private val folder = Location(RootRef.Local, VfsPath.of("C:/Data"))
  private val abcMd5    = "900150983cd24fb0d6963f7d28e17f72"
  private val abcSha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
  private val bSha256   = "3b64db95cb55c763391c707108489ae18b4112d783300de38e033b4c98c3deaf" // "bb"
  private val emptySha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

  /** Reads and writes the files of the memory file system whole. */
  private final class MemoryContent(files: MemoryVfsProvider) extends ContentService:
    override def open(location: Location, onCopied: Long => Unit)(using Cancel): ContentSource =
      val bytes  = files.open(location.root).read(location.path).readAllBytes(1 << 24)
      val opened = location
      new ContentSource:
        override def location: Location = opened
        override def size: Long = bytes.length.toLong
        override def localPath: Option[Path] = None
        override def read(position: Long, dst: ByteBuffer)(using Cancel): Int =
          if position >= bytes.length then -1
          else
            val count = math.min(dst.remaining, bytes.length - position.toInt)
            dst.put(bytes, position.toInt, count)
            count
        override def close(): Unit = ()
    override def save(location: Location, bytes: Array[Byte])(using Cancel): Unit =
      val out = files.open(location.root).write(location.path, WriteMode.Overwrite)
      try out.writeAll(bytes)
      finally out.close()

  private final class Env(val files: MemoryVfsProvider, val interaction: ScriptedInteraction, val model: ChecksumModel, appThread: ManualAppThread):
    def settle(): Unit =
      val deadline = System.nanoTime() + 5_000_000_000L
      appThread.runAll()
      while (model.running.get || appThread.pendingCount > 0) && System.nanoTime() < deadline do
        Thread.sleep(5)
        appThread.runAll()
      assert(!model.running.get, "timed out waiting for the checksums")

    def await(condition: => Boolean): Unit =
      val deadline = System.nanoTime() + 5_000_000_000L
      appThread.runAll()
      while !condition && System.nanoTime() < deadline do
        Thread.sleep(5)
        appThread.runAll()
      assert(condition, "timed out")

    def text(name: String): Option[String] =
      given Cancel = Cancel.Uncancelled
      try Some(new String(files.open(RootRef.Local).read((folder / name).path).readAllBytes(1 << 20), UTF_8))
      catch case _: VfsException => None

    def names: Vector[String] = model.rows.snapshot.map(_.name)
    def states: Vector[ChecksumState] = model.rows.snapshot.map(model.stateOf)

  private def withModel(source: (MemoryVfsProvider, Vfs) => ChecksumSource)(test: Env => Unit): Unit =
    val files = new MemoryVfsProvider(scheme = "file", batchSize = 2)
    files.putText(folder.path / "abc.txt", "abc")
    files.putText(folder.path / "photos" / "b.jpg", "bb")
    files.putText(folder.path / "photos" / "empty.jpg", "")
    val mounts = new MountManager:
      override def withSession[A](root: RootRef)(use: VfsSession => A)(using Cancel): A = use(files.open(root))
      override def close(): Unit = ()
    val vfs         = new DefaultVfs(mounts)
    val appThread   = new ManualAppThread()
    val tasks       = new VirtualThreadTasks(appThread)
    val interaction = new ScriptedInteraction()
    val model = new ChecksumModel(
      source(files, vfs),
      new DefaultChecksumService(vfs, mounts),
      new MemoryContent(files),
      tasks,
      interaction
    )
    try test(new Env(files, interaction, model, appThread))
    finally
      model.close()
      tasks.close()

  private def items(vfs: Vfs, names: String*): Seq[Item] =
    given Cancel = Cancel.Uncancelled
    names.map(name => Item(folder / name, vfs.stat(folder / name)))

  test("hashes files and folders, compares with a pasted hash and follows its algorithm"):
    withModel((_, vfs) => ChecksumSource.Files(folder, items(vfs, "abc.txt", "photos"))) { env =>
      import env.model
      model.start()
      env.settle()
      assert(env.names == Vector("abc.txt", "photos/b.jpg", "photos/empty.jpg"))
      assert(model.rows.snapshot.map(_.hex.getOrElse("")) == Vector(abcSha256, bSha256, emptySha256))
      assert(env.states.forall(_ == ChecksumState.Done))
      assert(model.status.get == Message.of("checksum.done", "count" -> 3, "algorithm" -> "SHA-256"))
      assert(model.progress.get.fraction == 1.0)

      model.expected.set(s"SHA-256: ${bSha256.toUpperCase}")
      assert(model.status.get == Message.of("checksum.match", "name" -> "photos/b.jpg"))
      assert(env.states == Vector(ChecksumState.Done, ChecksumState.Match, ChecksumState.Done))

      // An MD5 hash switches to MD5 and hashes again.
      model.expected.set(abcMd5)
      assert(model.algorithm.get == HashAlgorithm.Md5)
      env.settle()
      assert(model.rows.snapshot.head.hex.contains(abcMd5))
      assert(model.status.get == Message.of("checksum.match", "name" -> "abc.txt"))

      model.expected.set("d41d8cd98f00b204e9800998ecf8427f0")
      assert(model.status.get == Message.of("checksum.invalidHash"))
      model.expected.set("ffffffffffffffffffffffffffffffff")
      assert(model.status.get == Message.of("checksum.noMatch"))
      assert(env.states.forall(_ == ChecksumState.Done)) // with several files a miss marks none of them
    }

  test("copies one hash or checksum lines and saves them as a checksum file"):
    withModel((_, vfs) => ChecksumSource.Files(folder, items(vfs, "abc.txt", "photos"))) { env =>
      import env.model
      model.start()
      env.settle()
      val rows = model.rows.snapshot
      assert(model.copyText(Seq(rows.head)).contains(abcSha256))
      assert(model.copyText(Nil).contains(model.listing))
      assert(model.listing == s"$abcSha256 *abc.txt\n$bSha256 *photos/b.jpg\n$emptySha256 *photos/empty.jpg\n")
      assert(model.suggestedName == "Data.sha256")
      assert(model.canSave.get)

      env.interaction.nextText = Some("Data.sha256")
      model.save()
      env.settle()
      env.await(model.status.get == Message.of("checksum.saved", "name" -> "Data.sha256"))
      assert(env.text("Data.sha256").contains(model.listing))

      // An existing file is replaced only on request.
      env.files.putText(folder.path / "Data.sha256", "old")
      env.interaction.nextConfirm = false
      model.save()
      Thread.sleep(200)
      env.settle()
      assert(env.text("Data.sha256").contains("old"))
      env.interaction.nextConfirm = true
      model.save()
      awaitText(env, "Data.sha256", model.listing)
    }

  test("checks a checksum file: intact, damaged, missing and unreadable lines"):
    withModel { (files, _) =>
      files.putText(
        folder.path / "Data.sha256",
        s"$abcSha256 *abc.txt\n" +
          s"$abcSha256  photos/b.jpg\n" +
          s"$abcSha256 *gone.txt\n" +
          s"SHA384 (photos/empty.jpg) = $abcSha256\n"
      )
      ChecksumSource.Listing(folder / "Data.sha256")
    } { env =>
      import env.model
      assert(model.verifying)
      assert(!model.canSave.get)
      model.start()
      env.settle()
      assert(env.names == Vector("abc.txt", "photos/b.jpg", "gone.txt", "photos/empty.jpg"))
      assert(env.states == Vector(ChecksumState.Match, ChecksumState.Mismatch, ChecksumState.Missing, ChecksumState.Failed))
      assert(model.rows.snapshot(3).problem.contains(Message.of("checksum.unknownAlgorithm")))
      assert(model.status.get == Message.of("checksum.verified", "good" -> 1, "bad" -> 2, "missing" -> 1))
    }

  test("an intact list, an empty list, one file against a wrong hash, and stopping"):
    withModel { (files, _) =>
      files.putText(folder.path / "MD5SUMS", s"$abcMd5  abc.txt\n")
      ChecksumSource.Listing(folder / "MD5SUMS")
    } { env =>
      env.model.start()
      env.settle()
      assert(env.model.status.get == Message.of("checksum.allGood", "count" -> 1))
    }
    withModel { (files, _) =>
      files.putText(folder.path / "notes.txt", "nothing to check here")
      ChecksumSource.Listing(folder / "notes.txt")
    } { env =>
      env.model.start()
      env.settle()
      assert(env.model.status.get == Message.of("checksum.emptyList"))
    }
    withModel((_, vfs) => ChecksumSource.Files(folder, items(vfs, "abc.txt"))) { env =>
      env.model.expected.set(bSha256)
      env.model.start()
      env.settle()
      assert(env.states == Vector(ChecksumState.Mismatch))
      assert(env.model.status.get == Message.of("checksum.noMatch"))
      assert(env.model.suggestedName == "abc.txt.sha256")
      env.model.start()
      env.model.stop()
      env.settle()
      assert(env.model.status.get == Message.of("checksum.stopped"))
    }

  private def awaitText(env: Env, name: String, expected: String): Unit =
    env.await(env.text(name).contains(expected))
