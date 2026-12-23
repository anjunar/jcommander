package com.anjunar.jcommander.app

import java.nio.file.{Files, Path}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.jdk.CollectionConverters.*
import scala.util.{Try, Using}

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.core.{DefaultJobManager, DefaultVfsChangeBus, JobState, MountManager, OperationJob, StreamOperationEngine}
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.platform.portable.PortableTrashService
import com.anjunar.jcommander.spi.{OperationControl, OperationEngine, OperationEvent, TrashService, VfsSession}
import com.anjunar.jcommander.spi.testkit.{ManualAppThread, ScriptedInteraction}
import com.anjunar.jcommander.vfs.local.LocalVfsProvider

final class FileOperationsSpec extends AnyFunSuite:
  private def withFiles(test: (Path, StreamOperationEngine) => Unit): Unit =
    val directory = Files.createTempDirectory("jcommander-operations")
    val local = new LocalVfsProvider
    val mounts = new MountManager:
      override def withSession[A](root: RootRef)(use: VfsSession => A)(using Cancel): A =
        Using.resource(local.open(root))(use)
      override def close(): Unit = ()
    try test(directory, new StreamOperationEngine(mounts, new PortableTrashService))
    finally
      Using.resource(Files.walk(directory)) { files =>
        files.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists)
      }

  private def loc(path: Path): Location = Location.fromLocalPath(path)

  private final class Control(answer: OperationQuestion => OperationDecision) extends OperationControl:
    var stopped = false
    override def isCancelled: Boolean = stopped
    override def checkpoint(): Unit = check()
    override def decide(question: OperationQuestion): OperationDecision = answer(question)

  test("merge retains existing children, replaces approved files and supports a same-volume move"):
    withFiles { (base, engine) =>
      val source = Files.createDirectories(base.resolve("source").resolve("folder"))
      val destination = Files.createDirectory(base.resolve("destination"))
      val target = Files.createDirectory(destination.resolve("folder"))
      Files.writeString(source.resolve("both.txt"), "new")
      Files.writeString(source.resolve("source.txt"), "source")
      Files.writeString(target.resolve("both.txt"), "old")
      Files.writeString(target.resolve("keep.txt"), "keep")
      val control = new Control({
        case OperationQuestion.Conflict(_, _, incoming, _, _) =>
          OperationDecision(if incoming.kind == EntryKind.Directory then OperationAction.Merge else OperationAction.Replace)
        case other => fail(s"Unexpected operation question: $other")
      })

      engine.run(OperationRequest.Transfer(Vector(loc(source)), loc(destination), move = false), _ => (), control)
      assert(Files.readString(target.resolve("both.txt")) == "new")
      assert(Files.readString(target.resolve("source.txt")) == "source")
      assert(Files.readString(target.resolve("keep.txt")) == "keep")

      val moved = Files.createDirectory(base.resolve("moved"))
      engine.run(OperationRequest.Transfer(Vector(loc(source)), loc(moved), move = true), _ => (), control)
      assert(!Files.exists(source))
      assert(Files.readString(moved.resolve("folder").resolve("both.txt")) == "new")
    }

  test("synchronizing replaces files, merges folders and deletes without asking"):
    withFiles { (base, engine) =>
      val left  = Files.createDirectory(base.resolve("left"))
      val right = Files.createDirectory(base.resolve("right"))
      Files.writeString(left.resolve("Readme.md"), "new readme")
      Files.writeString(right.resolve("README.md"), "old")
      Files.createDirectories(left.resolve("docs").resolve("deep"))
      Files.writeString(left.resolve("docs").resolve("deep").resolve("a.txt"), "a")
      Files.createDirectories(right.resolve("docs"))
      Files.writeString(right.resolve("docs").resolve("keep.txt"), "keep")
      Files.writeString(right.resolve("extra.txt"), "extra")
      Files.writeString(right.resolve("back.txt"), "back")
      val control = new Control(question => fail(s"Unexpected operation question: $question"))
      val events  = Vector.newBuilder[OperationEvent]

      engine.run(
        OperationRequest.Sync(
          copies = Vector(
            loc(left.resolve("Readme.md")) -> loc(right.resolve("README.md")),
            loc(left.resolve("docs")) -> loc(right.resolve("docs")),
            loc(right.resolve("back.txt")) -> loc(left.resolve("back.txt"))
          ),
          removals = Vector(loc(right.resolve("extra.txt"))),
          trash = false
        ),
        events += _,
        control
      )
      // The exact target keeps the case of its side; the folder is merged, not replaced.
      assert(Files.readString(right.resolve("README.md")) == "new readme")
      Using.resource(Files.list(right)) { names =>
        assert(names.iterator().asScala.map(_.getFileName.toString).toSet == Set("README.md", "docs", "back.txt"))
      }
      assert(Files.readString(right.resolve("docs").resolve("deep").resolve("a.txt")) == "a")
      assert(Files.readString(right.resolve("docs").resolve("keep.txt")) == "keep")
      assert(Files.readString(left.resolve("back.txt")) == "back")
      assert(!Files.exists(right.resolve("extra.txt")))
      assert(events.result().exists {
        case OperationEvent.Scanned(items, _) => items == 6L
        case _                                => false
      })
    }

  test("relocating swaps names, changes only the case, follows chains and asks for foreign targets"):
    withFiles { (base, engine) =>
      def write(name: String) = Files.writeString(base.resolve(name), name)
      Seq("a.txt", "b.txt", "lower.txt", "one.txt", "two.txt", "blocked.txt", "taken.txt").foreach(write)
      Files.createDirectory(base.resolve("folder"))
      val questions = Vector.newBuilder[OperationQuestion]
      val control = new Control({ question =>
        questions += question
        OperationDecision(OperationAction.Skip)
      })
      def at(name: String) = loc(base.resolve(name))

      engine.run(
        OperationRequest.Relocate(
          Vector(
            at("a.txt")       -> at("b.txt"),
            at("b.txt")       -> at("a.txt"),
            at("lower.txt")   -> at("LOWER.txt"),
            at("one.txt")     -> at("two.txt"),
            at("two.txt")     -> at("three.txt"),
            at("blocked.txt") -> at("taken.txt"),
            at("folder")      -> at("Folder2")
          )
        ),
        _ => (),
        control
      )
      assert(Files.readString(base.resolve("b.txt")) == "a.txt")
      assert(Files.readString(base.resolve("a.txt")) == "b.txt")
      Using.resource(Files.list(base)) { listed =>
        val names = listed.iterator().asScala.map(_.getFileName.toString).toSet
        assert(names == Set("a.txt", "b.txt", "LOWER.txt", "two.txt", "three.txt", "blocked.txt", "taken.txt", "Folder2"))
      }
      assert(Files.readString(base.resolve("two.txt")) == "one.txt")
      assert(Files.readString(base.resolve("three.txt")) == "two.txt")
      // Only the target that is not part of the batch asks; skipping leaves both files alone.
      assert(questions.result().size == 1)
      assert(Files.readString(base.resolve("taken.txt")) == "taken.txt")
      assert(Files.readString(base.resolve("blocked.txt")) == "blocked.txt")
    }

  test("cancelling while writing a replacement leaves the old target and source intact"):
    withFiles { (base, engine) =>
      val source = Files.write(base.resolve("data.bin"), Array.fill[Byte](320000)(42))
      val destination = Files.createDirectory(base.resolve("destination"))
      val target = Files.writeString(destination.resolve(source.getFileName), "keep")
      val control = new Control(_ => OperationDecision(OperationAction.Replace))

      val stopped = intercept[VfsException] {
        engine.run(OperationRequest.Transfer(Vector(loc(source)), loc(destination), move = false), {
          case OperationEvent.Progress(progress) if progress.bytesDone > 0L => control.stopped = true
          case _ => ()
        }, control)
      }
      assert(stopped.error == VfsError.Cancelled)
      assert(Files.size(source) == 320000)
      assert(Files.readString(target) == "keep")
      Using.resource(Files.list(destination)) { contents => assert(contents.count() == 1) }
    }

  test("a conflict decision applies to all similar entries in its job"):
    withFiles { (base, engine) =>
      val destination = Files.createDirectory(base.resolve("destination"))
      val sources = Vector("a.txt", "b.txt").map { name =>
        Files.writeString(destination.resolve(name), "old")
        loc(Files.writeString(base.resolve(name), "new"))
      }
      val appThread = new ManualAppThread
      val interaction = new ScriptedInteraction
      val manager = new DefaultJobManager(appThread, interaction, new DefaultVfsChangeBus(appThread))
      interaction.operationAnswers.enqueue(OperationDecision(OperationAction.Replace, DecisionScope.Similar))

      try
        manager.enqueue(OperationRequest.Transfer(sources, loc(destination), move = false), engine)
        val job = manager.jobs(0)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while job.state.get.active && System.nanoTime() < deadline do
          appThread.runAll()
          if job.state.get.active then Thread.sleep(10)
        assert(job.state.get == JobState.Finished)
        assert(interaction.operationQuestions.size == 1)
        assert(sources.forall(source => Files.readString(destination.resolve(source.name)) == "new"))
      finally manager.close()
    }

  test("the scan counts files and folders while it runs, and the job keeps the count"):
    withFiles { (base, engine) =>
      val source = Files.createDirectories(base.resolve("source").resolve("deep")).getParent
      Files.writeString(source.resolve("a.txt"), "a")
      Files.writeString(source.resolve("deep").resolve("b.txt"), "bb")
      val destination = Files.createDirectory(base.resolve("destination"))
      val control = new Control(question => fail(s"Unexpected operation question: $question"))
      Seq(
        OperationRequest.Transfer(Vector(loc(source)), loc(destination), move = false),
        OperationRequest.Transfer(Vector(loc(source)), loc(destination), move = true, Some("moved")),
        OperationRequest.Remove(Vector(loc(destination.resolve("moved"))), trash = false)
      ).foreach { request =>
        val events = Vector.newBuilder[OperationEvent]
        engine.run(request, events += _, control)
        val (scan, rest) = events.result().span {
          case OperationEvent.Scanning(_) => true
          case _                          => false
        }
        val counts = scan.collect { case OperationEvent.Scanning(count) => count }
        assert(counts.map(count => count.files + count.folders) == Vector(1L, 2L, 3L, 4L))
        assert(counts.last == OperationCount(files = 2L, folders = 2L, bytes = 3L))
        assert(rest.head == OperationEvent.Scanned(4L, 3L))
      }

      val appThread = new ManualAppThread
      val manager = new DefaultJobManager(appThread, new ScriptedInteraction, new DefaultVfsChangeBus(appThread))
      try
        manager.enqueue(OperationRequest.Remove(Vector(loc(destination)), trash = false), engine)
        val job = manager.jobs(0).asInstanceOf[OperationJob]
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while job.state.get.active && System.nanoTime() < deadline do
          appThread.runAll()
          if job.state.get.active then Thread.sleep(10)
        assert(job.state.get == JobState.Finished)
        assert(job.counted.get == OperationCount(files = 2L, folders = 3L, bytes = 3L))
      finally manager.close()
    }

  test("cancelling a deletion stops it at once, during the scan and while it deletes"):
    withFiles { (base, engine) =>
      def cancelAt(name: String)(reached: OperationEvent => Boolean): (Path, OperationJob) =
        val folder = Files.createDirectory(base.resolve(name))
        (1 to 20).foreach(i => Files.writeString(folder.resolve(s"$i.txt"), "x"))
        val atEvent = new CountDownLatch(1)
        val goOn = new CountDownLatch(1)
        // Holds the deletion at the event until the job is cancelled.
        val held = new OperationEngine:
          override def supports(request: OperationRequest): Option[Int] = Some(0)
          override def run(request: OperationRequest, emit: OperationEvent => Unit, control: OperationControl): Unit =
            engine.run(request, { event =>
              emit(event)
              if atEvent.getCount > 0 && reached(event) then
                atEvent.countDown()
                goOn.await(5, TimeUnit.SECONDS)
            }, control)
        val appThread = new ManualAppThread
        val manager = new DefaultJobManager(appThread, new ScriptedInteraction, new DefaultVfsChangeBus(appThread))
        try
          manager.enqueue(OperationRequest.Remove(Vector(loc(folder)), trash = false), held)
          val job = manager.jobs(0).asInstanceOf[OperationJob]
          assert(atEvent.await(5, TimeUnit.SECONDS))
          appThread.runAll()
          manager.cancel(job)
          goOn.countDown()
          val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
          while job.state.get.active && System.nanoTime() < deadline do
            appThread.runAll()
            if job.state.get.active then Thread.sleep(10)
          assert(job.state.get == JobState.Cancelled)
          folder -> job
        finally manager.close()

      def left(folder: Path): Long = Using.resource(Files.list(folder))(_.count())

      val (scanned, scanJob) = cancelAt("scan") {
        case OperationEvent.Scanning(count) => count.files == 3L
        case _                              => false
      }
      assert(left(scanned) == 20L)
      assert(scanJob.counted.get.files == 3L)

      var deleted = 0
      val (half, deleteJob) = cancelAt("delete") {
        case OperationEvent.Changed(_) =>
          deleted += 1
          deleted == 5
        case _ => false
      }
      assert(left(half) == 15L)
      assert(deleteJob.progress.get.itemsDone <= 5L)
    }

  test("a trash that tells how far it is moves the progress of a folder, and a cancellation reaches it"):
    withFiles { (base, _) =>
      val folder = Files.createDirectory(base.resolve("folder"))
      (1 to 9).foreach(i => Files.writeString(folder.resolve(s"$i.txt"), "1234567890"))
      val control = new Control(question => fail(s"Unexpected operation question: $question"))
      val local = new LocalVfsProvider
      val mounts = new MountManager:
        override def withSession[A](root: RootRef)(use: VfsSession => A)(using Cancel): A =
          Using.resource(local.open(root))(use)
        override def close(): Unit = ()
      val trash = new TrashService:
        override def supported: Boolean = true
        override def moveToTrash(path: Path): Unit = fail("The trash was not asked for its progress")
        override def moveToTrash(path: Path, progress: TrashProgress => Unit)(using cancel: Cancel): Unit =
          progress(TrashProgress.Checking(5L))
          progress(TrashProgress.Moving)
          cancel.check()
      val engine = new StreamOperationEngine(mounts, trash)
      val request = OperationRequest.Remove(Vector(loc(folder)), trash = true)

      val seen = Vector.newBuilder[(Long, Option[TrashProgress])]
      engine.run(request, {
        case OperationEvent.Progress(value) => seen += value.itemsDone -> value.trash
        case _                              => ()
      }, control)
      assert(seen.result() == Vector(5L -> Some(TrashProgress.Checking(5L)), 10L -> Some(TrashProgress.Moving), 10L -> None))

      val stopped = intercept[VfsException] {
        engine.run(request, {
          case OperationEvent.Progress(_) => control.stopped = true
          case OperationEvent.Trashed(_, _) => fail("A cancelled entry is not in the trash")
          case _ => ()
        }, control)
      }
      assert(stopped.error == VfsError.Cancelled)
    }

  test("a transfer cannot copy a directory into its own subtree"):
    withFiles { (base, engine) =>
      val source = Files.createDirectory(base.resolve("source"))
      val destination = Files.createDirectory(source.resolve("inside"))
      val control = new Control({
        case OperationQuestion.Failure(_, VfsError.WithinSource(_)) => OperationDecision(OperationAction.Skip)
        case other => fail(s"Unexpected operation question: $other")
      })
      engine.run(OperationRequest.Transfer(Vector(loc(source)), loc(destination), move = false), _ => (), control)
      Using.resource(Files.list(destination)) { contents => assert(contents.count() == 0) }
    }

  test("recursive deletion removes directory links as leaves"):
    withFiles { (base, engine) =>
      val outside = Files.createDirectory(base.resolve("outside"))
      val original = Files.writeString(outside.resolve("keep.txt"), "keep")
      val folder = Files.createDirectory(base.resolve("folder"))
      val link = folder.resolve("link")
      val symbolic = Try(Files.createSymbolicLink(link, outside)).isSuccess
      assume(symbolic || createWindowsJunction(link, outside), "Directory links are unavailable")
      val control = new Control(question => fail(s"Unexpected operation question: $question"))

      try
        engine.run(OperationRequest.Remove(Vector(loc(folder)), trash = false), _ => (), control)
        assert(Files.readString(original) == "keep")
        assert(!Files.exists(folder))
      finally Files.deleteIfExists(link)
    }

  private def createWindowsJunction(link: Path, target: Path): Boolean =
    if !System.getProperty("os.name").startsWith("Windows") then false
    else
      val process = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
        "New-Item -ItemType Junction -Path $env:JCOMMANDER_TEST_LINK -Target $env:JCOMMANDER_TEST_TARGET -ErrorAction Stop | Out-Null")
      process.environment().put("JCOMMANDER_TEST_LINK", link.toString)
      process.environment().put("JCOMMANDER_TEST_TARGET", target.toString)
      val child = process.start()
      if child.waitFor(5, TimeUnit.SECONDS) then child.exitValue() == 0
      else
        child.destroyForcibly()
        false
