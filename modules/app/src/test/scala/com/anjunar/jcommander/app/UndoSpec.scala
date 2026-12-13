package com.anjunar.jcommander.app

import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.concurrent.TimeUnit
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.core.*
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.{TrashService, VfsSession}
import com.anjunar.jcommander.spi.testkit.{ManualAppThread, ScriptedInteraction}
import com.anjunar.jcommander.vfs.local.LocalVfsProvider

/** `edit.undo` against real files: the operations record what they did, the history takes it back. */
final class UndoSpec extends AnyFunSuite:

  /** A trash in a folder of its own that remembers where its entries came from. */
  private final class FolderTrash(folder: Path, override val restorable: Boolean = true) extends TrashService:
    private val held = mutable.ArrayBuffer.empty[(Path, Path, Instant)]
    override def supported: Boolean = true
    override def moveToTrash(path: Path): Unit = synchronized {
      val place = folder.resolve(s"${held.size}-${path.getFileName}")
      Files.move(path, place)
      held += ((path, place, Instant.now()))
    }
    override def restore(original: Path, since: Instant): Boolean = synchronized {
      held.reverseIterator.find((from, place, at) => from == original && !at.isBefore(since) && Files.exists(place)) match
        case None => false
        case Some((_, place, _)) =>
          if Files.exists(original) then throw VfsException(VfsError.AlreadyExists(original.toString))
          Files.move(place, original)
          true
    }

  private final class Fixture(base: Path, restorable: Boolean):
    val appThread   = new ManualAppThread
    val interaction = new ScriptedInteraction
    val jobs        = new DefaultJobManager(appThread, interaction, new DefaultVfsChangeBus(appThread))
    private val local = new LocalVfsProvider
    private val mounts = new MountManager:
      override def withSession[A](root: RootRef)(use: VfsSession => A)(using Cancel): A = Using.resource(local.open(root))(use)
      override def close(): Unit = ()
    private val trash = new FolderTrash(Files.createDirectories(base.resolve(".trash")), restorable)
    val engine = new StreamOperationEngine(mounts, trash)
    val operations = new OperationService:
      override def submit(request: OperationRequest): Unit = jobs.enqueue(request, engine)
    val history = new DefaultUndoHistory(jobs, operations, trash)

    /** Runs `request` like a command does and waits until it and what it started are done. */
    def run(request: OperationRequest): Unit =
      operations.submit(request)
      settle()

    def undo(): UndoResult =
      val result = history.undo()
      settle()
      result

    def settle(): Unit =
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      appThread.runAll()
      while jobs.active.get && System.nanoTime() < deadline do
        Thread.sleep(5)
        appThread.runAll()
      appThread.runAll()
      assert(!jobs.active.get, "operation did not finish")

  private def withFiles(restorable: Boolean = true)(test: (Path, Fixture) => Unit): Unit =
    val directory = Files.createTempDirectory("jcommander-undo")
    val fixture = new Fixture(directory, restorable)
    try test(directory, fixture)
    finally
      fixture.jobs.close()
      Using.resource(Files.walk(directory))(_.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists))

  private def loc(path: Path): Location = Location.fromLocalPath(path)

  test("a rename, a move into another folder and a trashing are taken back newest first"):
    withFiles() { (base, env) =>
      val docs  = Files.createDirectory(base.resolve("docs"))
      val other = Files.createDirectory(base.resolve("other"))
      Files.writeString(docs.resolve("a.txt"), "a")
      Files.writeString(docs.resolve("b.txt"), "b")
      Files.createDirectories(docs.resolve("folder").resolve("deep"))

      env.run(OperationRequest.Rename(loc(docs.resolve("a.txt")), "renamed.txt"))
      env.run(OperationRequest.Transfer(Vector(loc(docs.resolve("b.txt")), loc(docs.resolve("folder"))), loc(other), move = true))
      env.run(OperationRequest.Remove(Vector(loc(docs.resolve("renamed.txt"))), trash = true))
      assert(env.history.last.get.exists {
        case UndoStep.Trashed(entries) => entries.map(_._1) == Vector(loc(docs.resolve("renamed.txt")))
        case _                         => false
      })

      // Back out of the trash
      assert(env.undo().isInstanceOf[UndoResult.Started])
      assert(Files.readString(docs.resolve("renamed.txt")) == "a")
      // The move goes back, folder and all
      env.undo()
      assert(Files.readString(docs.resolve("b.txt")) == "b")
      assert(Files.isDirectory(docs.resolve("folder").resolve("deep")))
      assert(!Files.exists(other.resolve("b.txt")) && !Files.exists(other.resolve("folder")))
      // The rename goes back
      env.undo()
      assert(Files.readString(docs.resolve("a.txt")) == "a")
      assert(!Files.exists(docs.resolve("renamed.txt")))
      // Taking back was not recorded again
      assert(env.history.last.get.isEmpty)
      assert(env.undo() == UndoResult.NothingToUndo)
    }

  test("only what was really done is recorded: skipped entries and merged folders stay out"):
    withFiles() { (base, env) =>
      val from = Files.createDirectory(base.resolve("from"))
      val to   = Files.createDirectory(base.resolve("to"))
      Files.writeString(from.resolve("clash.txt"), "new")
      Files.writeString(to.resolve("clash.txt"), "old")
      Files.writeString(from.resolve("free.txt"), "free")
      Files.createDirectories(from.resolve("shared"))
      Files.writeString(from.resolve("shared").resolve("in.txt"), "in")
      Files.createDirectories(to.resolve("shared"))
      env.interaction.operationAnswers.enqueue(OperationDecision(OperationAction.Skip))
      env.interaction.operationAnswers.enqueue(OperationDecision(OperationAction.Merge))

      env.run(OperationRequest.Transfer(
        Vector(loc(from.resolve("clash.txt")), loc(from.resolve("free.txt")), loc(from.resolve("shared"))), loc(to), move = true))
      assert(env.history.last.get.contains(UndoStep.Moved("file.move", Vector(loc(from.resolve("free.txt")) -> loc(to.resolve("free.txt"))))))

      env.undo()
      assert(Files.readString(from.resolve("free.txt")) == "free")
      assert(Files.readString(to.resolve("clash.txt")) == "old")
      assert(Files.readString(to.resolve("shared").resolve("in.txt")) == "in")
    }

  test("a name changed on a conflict changes back; a swap of names swaps back"):
    withFiles() { (base, env) =>
      val from = Files.createDirectory(base.resolve("from"))
      val to   = Files.createDirectory(base.resolve("to"))
      Files.writeString(from.resolve("x.txt"), "moved")
      Files.writeString(to.resolve("x.txt"), "there")
      env.interaction.operationAnswers.enqueue(OperationDecision(OperationAction.Rename, name = Some("x (2).txt")))
      env.run(OperationRequest.Transfer(Vector(loc(from.resolve("x.txt"))), loc(to), move = true))
      assert(Files.readString(to.resolve("x (2).txt")) == "moved")
      env.undo()
      assert(Files.readString(from.resolve("x.txt")) == "moved")
      assert(!Files.exists(to.resolve("x (2).txt")))

      Files.writeString(from.resolve("1.txt"), "one")
      Files.writeString(from.resolve("2.txt"), "two")
      env.run(OperationRequest.Relocate(Vector(
        loc(from.resolve("1.txt")) -> loc(from.resolve("2.txt")),
        loc(from.resolve("2.txt")) -> loc(from.resolve("1.txt"))
      )))
      assert(Files.readString(from.resolve("1.txt")) == "two")
      env.undo()
      assert(Files.readString(from.resolve("1.txt")) == "one")
      assert(Files.readString(from.resolve("2.txt")) == "two")
    }

  test("a trash that cannot give entries back says so, and the step is gone"):
    withFiles(restorable = false) { (base, env) =>
      val file = Files.writeString(base.resolve("gone.txt"), "x")
      env.run(OperationRequest.Remove(Vector(loc(file)), trash = true))
      assert(env.history.last.get.isDefined)
      assert(env.undo() == UndoResult.TrashNotRestorable)
      assert(env.history.last.get.isEmpty)
      assert(!Files.exists(file))
    }

  test("copies, deletions and new folders are not undone"):
    withFiles() { (base, env) =>
      val file = Files.writeString(base.resolve("f.txt"), "x")
      val copies = Files.createDirectory(base.resolve("copies"))
      env.run(OperationRequest.Transfer(Vector(loc(file)), loc(copies), move = false))
      env.run(OperationRequest.Create(loc(base), "new", folder = true))
      env.run(OperationRequest.Remove(Vector(loc(copies.resolve("f.txt"))), trash = false))
      assert(env.history.last.get.isEmpty)
    }
