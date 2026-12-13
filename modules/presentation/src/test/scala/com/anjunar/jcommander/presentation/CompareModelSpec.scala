package com.anjunar.jcommander.presentation

import java.nio.file.{Files, Path}
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.core.*
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.{ManualAppThread, MemoryVfsProvider, ScriptedInteraction}
import com.anjunar.jcommander.state.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.reflection.Reflection

object CompareModelFixture:
  @volatile var files: MemoryVfsProvider = new MemoryVfsProvider(scheme = "file")

@ApplicationScoped
class CompareModelFiles extends VfsProvider:
  override val scheme: String = "file"
  override def open(root: RootRef)(using Cancel): VfsSession = CompareModelFixture.files.open(root)

final class CompareModelSpec extends AnyFunSuite:
  private val t0    = Instant.parse("2026-02-01T09:00:00Z")
  private val left  = Location(RootRef.Local, VfsPath.of("C:/Left"))
  private val right = Location(RootRef.Local, VfsPath.of("C:/Right"))

  private final class Env(
      val appThread: ManualAppThread,
      val store: StateStore,
      val files: MemoryVfsProvider,
      val interaction: ScriptedInteraction,
      val model: CompareModel
  ):
    def await(condition: => Boolean): Unit =
      val deadline = System.nanoTime() + 5_000_000_000L
      appThread.runAll()
      while !condition && System.nanoTime() < deadline do
        Thread.sleep(5)
        appThread.runAll()
      assert(condition, "timed out waiting for the comparison or the job")

    def text(location: Location): Option[String] =
      given Cancel = Cancel.Uncancelled
      val session = files.open(location.root)
      try Some(new String(session.read(location.path).readAllBytes(1 << 20), UTF_8))
      catch case _: VfsException => None

  private def withModel(test: Env => Unit): Unit =
    val tempCfg     = Files.createTempFile("jc-compare-model", ".json")
    val appThread   = new ManualAppThread()
    val interaction = new ScriptedInteraction()
    val files       = new MemoryVfsProvider(scheme = "file", batchSize = 2)
    CompareModelFixture.files = files
    files.putText(left.path / "same.txt", "same", modified = t0)
    files.putText(right.path / "same.txt", "same", modified = t0)
    files.putText(left.path / "new.txt", "new", modified = t0)
    files.putText(right.path / "old.txt", "old", modified = t0)
    files.putText(left.path / "docs" / "a.md", "v2", modified = t0.plusSeconds(60))
    files.putText(right.path / "docs" / "a.md", "v1", modified = t0)
    files.putText(left.path / "docs" / "b.md", "b", modified = t0)
    files.putText(right.path / "docs" / "b.md", "bb", modified = t0.plusSeconds(60))
    try
      StartupConfig.install(StartupConfig(configFileOverride = Some(tempCfg)))
      CdiTestKit
        .of(
          Reflection.of[JsonStateCodec],
          Reflection.of[DefaultStateStore],
          Reflection.of[VirtualThreadTasks],
          Reflection.of[DefaultVfsChangeBus],
          Reflection.of[DefaultMountManager],
          Reflection.of[DefaultVfs],
          Reflection.of[DefaultJobManager],
          Reflection.of[DefaultOperationService],
          Reflection.of[StreamOperationEngine],
          Reflection.of[DefaultDirectoryComparer],
          Reflection.of[CompareModelFiles]
        )
        .mock[AppThread](appThread)
        .mock[Interaction](interaction)
        .mock[TrashService](new TrashService:
          override def supported: Boolean = false
          override def moveToTrash(path: Path): Unit = ()
        )
        .run { container =>
          val store = container.select[StateStore].get
          store.initializeOnAppThread()
          store.state.settings.get.operations.get.useTrash.set(false)
          val model = new CompareModel(
            left,
            right,
            container.select[DirectoryComparer].get,
            container.select[OperationService].get,
            container.select[JobManager].get,
            interaction,
            container.select[Tasks].get,
            store
          )
          try test(new Env(appThread, store, files, interaction, model))
          finally
            model.close()
            container.select[JobManager].get.close()
            container.select[Tasks].get.close()
            store.close()
        }
    finally
      StartupConfig.install(StartupConfig())
      Files.deleteIfExists(tempCfg)

  private def lineNamed(model: CompareModel, name: String): CompareLine =
    model.lines.asSeq.find(_.name == name).getOrElse(fail(s"no line $name in ${model.lines.asSeq.map(_.name)}"))

  test("compares in the background, filters the rows and proposes the default actions"):
    withModel { env =>
      val model = env.model
      assert(model.status.get == Message.of("compare.hint"))
      assert(!model.canSynchronize.get)
      assert(model.compare())
      env.await(!model.running.get && model.compared.get.isDefined)
      assert(model.compared.get.contains(left -> right))
      assert(model.status.get == Message.of("compare.done", "count" -> 5, "differences" -> 4))
      assert(model.counts.get == CompareCounts(equal = 1, different = 2, leftOnly = 1, rightOnly = 1))

      // Equal rows are hidden until asked for.
      assert(model.lines.asSeq.map(_.name) == Seq("new.txt", "old.txt", "a.md", "b.md"))
      assert(lineNamed(model, "a.md").folderText == "docs")
      assert(lineNamed(model, "new.txt").rightSize == "")
      model.showEqual.set(true)
      assert(model.lines.asSeq.map(_.name) == Seq("new.txt", "old.txt", "same.txt", "a.md", "b.md"))
      model.showLeftOnly.set(false)
      assert(!model.lines.asSeq.exists(_.name == "new.txt"))
      model.showLeftOnly.set(true)

      // Both ways the newer and the lonely side win.
      assert(model.lines.asSeq.map(line => line.name -> line.action) == Seq(
        "new.txt"  -> SyncAction.CopyRight,
        "old.txt"  -> SyncAction.CopyLeft,
        "same.txt" -> SyncAction.Skip,
        "a.md"     -> SyncAction.CopyRight,
        "b.md"     -> SyncAction.CopyLeft
      ))
      assert(model.plan.get.copies.size == 4)
      assert(model.plan.get.removals.isEmpty)
      assert(model.canSynchronize.get)

      // One way with mirror: the target becomes a copy of the source.
      model.direction.set(SyncDirection.LeftToRight)
      model.mirror.set(true)
      assert(lineNamed(model, "old.txt").action == SyncAction.DeleteRight)
      assert(lineNamed(model, "b.md").action == SyncAction.CopyRight)
      assert(model.plan.get.removals == Vector(right / "old.txt"))

      // Choices of the user override the defaults; disallowed ones are ignored.
      model.setAction(Seq(lineNamed(model, "a.md")), SyncAction.Skip)
      assert(lineNamed(model, "a.md").action == SyncAction.Skip)
      model.setAction(Seq(lineNamed(model, "same.txt")), SyncAction.DeleteLeft)
      assert(lineNamed(model, "same.txt").action == SyncAction.Skip)
      model.cycle(lineNamed(model, "new.txt"))
      assert(lineNamed(model, "new.txt").action == SyncAction.DeleteLeft)
      model.cycle(lineNamed(model, "new.txt"))
      model.cycle(lineNamed(model, "new.txt"))
      assert(lineNamed(model, "new.txt").action == SyncAction.CopyRight)
      model.delete(Seq(lineNamed(model, "b.md"), lineNamed(model, "new.txt")))
      assert(lineNamed(model, "b.md").action == SyncAction.CopyRight)
      assert(lineNamed(model, "new.txt").action == SyncAction.DeleteLeft)
      model.setAction(Seq(lineNamed(model, "new.txt")), SyncAction.CopyRight)
      assert(model.summary.get.key == "compare.summary")
      assert(model.summary.get.args.toMap.get("right").contains(2))
      assert(model.summary.get.args.toMap.get("delete").contains(1))

      // Changing the direction starts over with the defaults.
      model.direction.set(SyncDirection.Both)
      assert(lineNamed(model, "a.md").action == SyncAction.CopyRight)
    }

  test("synchronizing runs one job, asks before deleting and compares again"):
    withModel { env =>
      val model = env.model
      model.direction.set(SyncDirection.LeftToRight)
      model.mirror.set(true)
      model.compare()
      env.await(!model.running.get && model.compared.get.isDefined)
      model.setAction(Seq(lineNamed(model, "a.md")), SyncAction.Skip)

      // Declining the question leaves everything as it is.
      env.interaction.nextConfirm = false
      assert(!model.synchronize())
      assert(!model.syncing.get)
      assert(env.text(right / "old.txt").contains("old"))

      env.interaction.nextConfirm = true
      model.byContent.set(true)
      model.ignoreDate.set(true)
      assert(model.synchronize())
      assert(model.syncing.get)
      assert(!model.canSynchronize.get)
      assert(model.status.get == Message.of("compare.syncing"))
      env.await(!model.syncing.get && !model.running.get && model.status.get.key == "compare.done")

      assert(env.text(right / "new.txt").contains("new"))
      assert(env.text(right / "old.txt").isEmpty)
      assert(env.text(right / "docs" / "b.md").contains("b"))
      assert(env.text(right / "docs" / "a.md").contains("v1"))
      // Compared again by content: only the skipped file still differs.
      assert(model.status.get == Message.of("compare.done", "count" -> 4, "differences" -> 1))
      assert(model.lines.asSeq.map(_.name) == Seq("a.md"))
    }

  test("invalid or identical folders are refused with a message"):
    withModel { env =>
      val model = env.model
      model.rightFolder.set("")
      assert(!model.compare())
      assert(model.status.get == Message.of("compare.invalidFolder"))
      model.rightFolder.set(left.displayString)
      assert(!model.compare())
      assert(model.status.get == Message.of("compare.sameFolder"))
      model.swap()
      assert(model.leftFolder.get == left.displayString)
    }
