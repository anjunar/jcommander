package com.anjunar.jcommander.presentation

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.core.*
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.testkit.ManualAppThread

final class FileDiffModelSpec extends AnyFunSuite:
  private val folder = Location(RootRef.Local, VfsPath.of("C:/Docs"))

  private final class MemoryContent(files: Map[String, Array[Byte]]) extends ContentService:
    override def open(location: Location, onCopied: Long => Unit)(using Cancel): ContentSource =
      val bytes = files.getOrElse(location.name, throw VfsException(VfsError.NotFound(location.displayString)))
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
    override def save(location: Location, bytes: Array[Byte])(using Cancel): Unit = ()

  private def withModel(files: Map[String, Array[Byte]], left: String, right: String, limit: Long = 1L << 20)(
      test: (FileDiffModel, () => Unit) => Unit
  ): Unit =
    val appThread = new ManualAppThread()
    val tasks     = new VirtualThreadTasks(appThread)
    val model     = new FileDiffModel(folder / left, folder / right, new MemoryContent(files), tasks, limit)
    def settle(): Unit =
      val deadline = System.nanoTime() + 5_000_000_000L
      appThread.runAll()
      while model.status.get.key == "diff.loading" && System.nanoTime() < deadline do
        Thread.sleep(5)
        appThread.runAll()
    try test(model, settle)
    finally
      model.close()
      tasks.close()

  test("loads both files, compares them line by line and steps through the differences"):
    val files = Map(
      "old.txt" -> "one\ntwo\nthree\nfour\nfive\n".getBytes(UTF_8),
      "new.txt" -> "\uFEFFone\r\nTWO\r\nthree\r\nfive\r\nsix".getBytes(UTF_8)
    )
    withModel(files, "old.txt", "new.txt") { (model, settle) =>
      assert(model.status.get == Message.of("diff.loading"))
      settle()
      assert(model.texts.get.map(_.right).contains(Vector("one", "TWO", "three", "five", "six")))
      assert(model.rows.get.map(_.kind) == Vector(
        DiffKind.Same, DiffKind.Changed, DiffKind.Same, DiffKind.Deleted, DiffKind.Same, DiffKind.Inserted
      ))
      assert(model.status.get == Message.of("diff.summary", "blocks" -> 3, "changed" -> 1, "deleted" -> 1, "inserted" -> 1))
      assert(model.step(1).contains(1))
      assert(model.step(1).contains(3))
      assert(model.step(1).contains(5))
      assert(model.step(1).contains(5)) // stays on the last
      assert(model.step(-1).contains(3))
      model.ignoreCase.set(true)
      assert(model.rows.get.count(_.kind == DiffKind.Changed) == 0)
      assert(model.status.get.args.toMap.get("blocks").contains(2))
    }

  test("identical files, a binary file and a file above the limit"):
    val files = Map(
      "a.txt"   -> "same\n".getBytes(UTF_8),
      "b.txt"   -> "same".getBytes(UTF_8),
      "app.bin" -> Array[Byte](0x7f, 0x45, 0x4c, 0x46, 0, 0, 1),
      "big.log" -> Array.fill[Byte](2048)('x'.toByte)
    )
    withModel(files, "a.txt", "b.txt") { (model, settle) =>
      settle()
      assert(model.status.get == Message.of("diff.identical"))
      assert(model.step(1).isEmpty)
    }
    withModel(files, "a.txt", "app.bin") { (model, settle) =>
      settle()
      assert(model.status.get == Message.of("diff.binary", "name" -> "app.bin"))
      assert(model.rows.get.isEmpty)
    }
    withModel(files, "big.log", "a.txt", limit = 1024) { (model, settle) =>
      settle()
      assert(model.status.get.key == "diff.tooLarge")
      assert(model.problem.get.isDefined)
    }
    withModel(files, "a.txt", "missing.txt") { (model, settle) =>
      settle()
      assert(model.status.get == VfsError.NotFound((folder / "missing.txt").displayString).toMessage)
    }
