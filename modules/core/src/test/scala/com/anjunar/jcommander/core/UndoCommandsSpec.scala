package com.anjunar.jcommander.core

import java.nio.file.{Files, Path}
import java.time.Instant

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.{ManualAppThread, ScriptedInteraction}
import com.anjunar.jcommander.state.*
import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty}
import com.anjunar.scalaee.reflection.Reflection

final class UndoCommandsSpec extends AnyFunSuite:
  private def at(path: String): Location = Location(RootRef.Local, VfsPath.of(path))
  private val now = Instant.parse("2026-12-08T10:00:00Z")

  test("only renames, moves, multi-renames and trashings that did something become steps"):
    val moved = OperationOutcome(relocated = Vector(at("C:/a/x") -> at("C:/b/x")))
    val trashed = OperationOutcome(trashed = Vector(at("C:/a/y") -> now))
    val move = OperationRequest.Transfer(Vector(at("C:/a/x")), at("C:/b"), move = true)
    assert(UndoHistory.stepOf(move, moved).contains(UndoStep.Moved("file.move", moved.relocated)))
    assert(UndoHistory.stepOf(move, OperationOutcome()).isEmpty)
    assert(UndoHistory.stepOf(OperationRequest.Rename(at("C:/a/x"), "z"), moved).exists(_.isInstanceOf[UndoStep.Moved]))
    assert(UndoHistory.stepOf(OperationRequest.Relocate(moved.relocated), moved).exists(_.isInstanceOf[UndoStep.Moved]))
    assert(UndoHistory.stepOf(OperationRequest.Relocate(moved.relocated, "edit.undo"), moved).isEmpty)
    assert(UndoHistory.stepOf(OperationRequest.Remove(Vector(at("C:/a/y")), trash = true), trashed).contains(UndoStep.Trashed(trashed.trashed)))
    assert(UndoHistory.stepOf(OperationRequest.Remove(Vector(at("C:/a/y")), trash = false), trashed).isEmpty)
    assert(UndoHistory.stepOf(OperationRequest.Transfer(Vector(at("C:/a/x")), at("C:/b"), move = false), moved).isEmpty)

  test("renames go back in one batch, moves by the folder they came from, a changed name changes back"):
    val step = UndoStep.Moved(
      "file.move",
      Vector(
        at("C:/a/one") -> at("C:/a/two"),
        at("C:/a/two") -> at("C:/a/one"),
        at("C:/a/x") -> at("D:/b/x"),
        at("C:/c/y") -> at("D:/b/y"),
        at("C:/a/z") -> at("D:/b/z"),
        at("C:/a/n") -> at("D:/b/n (2)")
      )
    )
    assert(
      UndoHistory.reverse(step) == Vector(
        OperationRequest.Relocate(Vector(at("C:/a/two") -> at("C:/a/one"), at("C:/a/one") -> at("C:/a/two")), "edit.undo"),
        OperationRequest.Transfer(Vector(at("D:/b/x"), at("D:/b/z")), at("C:/a"), move = true),
        OperationRequest.Transfer(Vector(at("D:/b/y")), at("C:/c"), move = true),
        OperationRequest.Transfer(Vector(at("D:/b/n (2)")), at("C:/a"), move = true, Some("n"))
      )
    )
    val entries = Vector(at("C:/a/y") -> now)
    assert(UndoHistory.reverse(UndoStep.Trashed(entries)) == Vector(OperationRequest.Restore(entries)))
    assert(OperationRequest.Restore(entries).commandId == "edit.undo")

  test("edit.undo is enabled only with something to undo and says what happened"):
    val tempCfg   = Files.createTempFile("jc-undo-cfg", ".json")
    val appThread = new ManualAppThread()
    val steps     = Property(Option.empty[UndoStep])
    var answer    = UndoResult.NothingToUndo
    try
      StartupConfig.install(StartupConfig(configFileOverride = Some(tempCfg)))
      CdiTestKit
        .of(
          Reflection.of[JsonStateCodec],
          Reflection.of[DefaultStateStore],
          Reflection.of[DefaultBackendSelector],
          Reflection.of[PlatformProducers],
          Reflection.of[TestPortableVolumes],
          Reflection.of[DummyViewKind],
          Reflection.of[DefaultWorkspace],
          Reflection.of[ReflectiveCommandRegistry],
          Reflection.of[DefaultKeymap],
          Reflection.of[VirtualThreadTasks],
          Reflection.of[UndoCommands]
        )
        .mock[AppThread](appThread)
        .mock[Interaction](new ScriptedInteraction())
        .mock[UndoHistory](new UndoHistory:
          override def last: ReadOnlyProperty[Option[UndoStep]] = steps
          override def undo(): UndoResult = answer
        )
        .run { container =>
          val store    = container.select[StateStore].get
          val ws       = container.select[Workspace].get
          val registry = container.select[CommandRegistry].get
          val keymap   = container.select[Keymap].get
          store.initializeOnAppThread()
          ws.ensureInitialized(Seq(at("C:/a"), at("C:/b")))

          assert(keymap.resolve("Ctrl+Z", Seq("view:list", "panel", "global")).contains("edit.undo"))
          assert(!registry.enabled("edit.undo").get)
          assert(!registry.canExecuteNow("edit.undo"))
          assert(!registry.execute("edit.undo"))

          val step = UndoStep.Moved("file.rename", Vector(at("C:/a/x") -> at("C:/a/y")))
          steps.set(Some(step))
          assert(registry.enabled("edit.undo").get)
          answer = UndoResult.Started(step)
          assert(registry.execute("edit.undo"))
          assert(ws.notice.get.contains(Message.of("undo.started", "count" -> 1)))
          answer = UndoResult.TrashNotRestorable
          assert(registry.execute("edit.undo"))
          assert(ws.notice.get.map(_.key).contains("undo.trashUnsupported"))

          ws.close()
          container.select[Tasks].get.close()
          store.close()
        }
    finally
      StartupConfig.install(StartupConfig())
      Files.deleteIfExists(tempCfg)
