package com.anjunar.jcommander.presentation

import java.time.{Instant, ZoneOffset}

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.core.*
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.testkit.ManualAppThread

final class MultiRenameModelSpec extends AnyFunSuite:
  private val folder = Location(RootRef.Local, VfsPath.of("C:/Pics"))
  private val at     = Instant.parse("2026-05-01T12:00:00Z")

  private def item(name: String) = Item(folder / name, Entry(name, EntryKind.File, Some(1L), Some(at)))

  private final class FolderVfs(names: Seq[String]) extends Vfs:
    override def listBatches(location: Location)(onBatch: Seq[Entry] => Unit)(using Cancel): Unit =
      onBatch(names.map(name => Entry(name, EntryKind.File, Some(1L), Some(at))))
    override def listAll(location: Location)(using Cancel): Vector[Entry] =
      val all = Vector.newBuilder[Entry]
      listBatches(location)(all ++= _)
      all.result()
    override def stat(location: Location)(using Cancel): Entry = throw VfsException(VfsError.NotFound(location.toString))
    override def localPath(location: Location): Option[java.nio.file.Path] = None

  private final class RecordingOperations extends OperationService:
    val requests = Vector.newBuilder[OperationRequest]
    override def submit(request: OperationRequest): Unit = requests += request
    override def submitThen(request: OperationRequest)(succeeded: () => Unit): Unit =
      submit(request)
      succeeded()

  private def withModel(existing: Seq[String], items: Vector[Item])(test: (MultiRenameModel, RecordingOperations, ManualAppThread) => Unit): Unit =
    val appThread  = new ManualAppThread()
    val tasks      = new VirtualThreadTasks(appThread)
    val operations = new RecordingOperations
    MultiRenameModel.lastRule = RenameRule()
    val model = new MultiRenameModel(folder, items, new FolderVfs(existing), operations, tasks, windows = true, ignoreCase = true, ZoneOffset.UTC)
    try test(model, operations, appThread)
    finally
      model.close()
      tasks.close()
      MultiRenameModel.lastRule = RenameRule()

  private def await(appThread: ManualAppThread, condition: => Boolean): Unit =
    val deadline = System.nanoTime() + 5_000_000_000L
    appThread.runAll()
    while !condition && System.nanoTime() < deadline do
      Thread.sleep(5)
      appThread.runAll()
    assert(condition, "timed out waiting for the folder listing")

  test("previews the new names live, reports problems and renames as one job"):
    val items = Vector(item("b.jpg"), item("a.jpg"))
    withModel(Seq("a.jpg", "b.jpg", "Holiday_002.JPG"), items) { (model, operations, appThread) =>
      assert(model.status.get == Message.of("rename.loading"))
      assert(!model.canRename.get)
      await(appThread, model.status.get.key != "rename.loading")
      // The plain pattern changes nothing.
      assert(model.status.get == Message.of("rename.summary", "count" -> 0, "total" -> 2))
      assert(!model.canRename.get)

      model.namePattern.set("Holiday_[C]")
      model.counterDigits.set("3")
      assert(model.lines.asSeq.map(_.newName) == Seq("Holiday_001.jpg", "Holiday_002.jpg"))
      // "Holiday_002.JPG" stays in the folder and takes that name regardless of case.
      assert(model.lines.asSeq.map(_.problem) == Seq(None, Some(RenameProblem.Exists)))
      assert(model.status.get == Message.of("rename.problems", "count" -> 1))
      assert(!model.canRename.get)

      model.counterStart.set("x")
      assert(model.status.get == Message.of("rename.invalidCounter"))
      assert(model.lines.asSeq.isEmpty)
      model.counterStart.set("5")
      assert(model.lines.asSeq.map(_.newName) == Seq("Holiday_005.jpg", "Holiday_006.jpg"))
      assert(model.canRename.get)

      assert(model.insert("[N]-", 0) == 4)
      assert(model.namePattern.get == "[N]-Holiday_[C]")
      assert(model.insert("!", 99) == model.namePattern.get.length)

      var renamed = Option.empty[String]
      assert(model.rename(name => renamed = Some(name)))
      assert(operations.requests.result() == Vector(
        OperationRequest.Relocate(Vector(
          (folder / "b.jpg") -> (folder / "b-Holiday_005!.jpg"),
          (folder / "a.jpg") -> (folder / "a-Holiday_006!.jpg")
        ))
      ))
      assert(renamed.contains("b-Holiday_005!.jpg"))
      // Once submitted, the dialog cannot run it twice; the next dialog offers the same rule.
      assert(!model.canRename.get)
      assert(!model.rename(_ => ()))
      assert(MultiRenameModel.lastRule.name == "[N]-Holiday_[C]!")
      assert(MultiRenameModel.lastRule.counterStart == 5L)
    }

  test("reset brings back the plain pattern; regex errors block the rename"):
    withModel(Seq("a.txt"), Vector(item("a.txt"))) { (model, _, appThread) =>
      await(appThread, model.status.get.key != "rename.loading")
      model.search.set("(")
      model.regex.set(true)
      assert(model.status.get.key == "rename.invalidRegex")
      assert(!model.canRename.get)
      model.caseChange.set(CaseChange.Upper)
      model.reset()
      assert(model.search.get == "" && !model.regex.get && model.caseChange.get == CaseChange.Keep)
      assert(model.lines.asSeq.map(_.newName) == Seq("a.txt"))
    }
