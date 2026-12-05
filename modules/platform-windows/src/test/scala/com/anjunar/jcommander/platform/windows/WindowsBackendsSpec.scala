package com.anjunar.jcommander.platform.windows

import java.nio.ByteBuffer
import java.nio.file.{Files, Paths}
import java.nio.file.attribute.{FileTime, UserDefinedFileAttributeView}
import java.util.concurrent.{CountDownLatch, ExecutionException, FutureTask, TimeUnit}
import scala.jdk.CollectionConverters.*
import scala.util.Using

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.{CancelToken, Location, OperationDecision, OperationQuestion, VfsError, VfsException, VolumeKind}
import com.anjunar.jcommander.spi.{Availability, OperationControl}

final class WindowsBackendsSpec extends AnyFunSuite:
  private val libraryProperty = "jcommander.native.library"

  test("a missing native DLL makes the backend unavailable"):
    val original = Option(System.getProperty(libraryProperty))
    val directory = Files.createTempDirectory("jcommander-no-dll")
    val library = new DefaultWindowsLibrary
    try
      System.setProperty(libraryProperty, directory.resolve("missing.dll").toString)
      library.probe() match
        case Availability.Unavailable(reason) => assert(reason.contains("missing.dll"))
        case Availability.Available => fail("A missing DLL was accepted")
    finally
      original match
        case Some(value) => System.setProperty(libraryProperty, value)
        case None        => System.clearProperty(libraryProperty)
      library.shutdown()
      Files.delete(directory)

  test("the versioned DLL reports the Windows system drive and its free space"):
    withNative { library =>
      val backend = new Win32VolumeService(library)
      val system = Location.fromLocalPath(Paths.get(System.getenv("SystemRoot")).getRoot)
      val roots = backend.roots()
      assert(roots.head.kind == VolumeKind.Home)
      val drive = roots.find(_.location == system).getOrElse(fail(s"System drive $system is missing"))
      assert(drive.kind == VolumeKind.Fixed)
      assert(drive.totalBytes.exists(_ > 0L))
      assert(drive.freeBytes.exists(bytes => bytes >= 0L && bytes <= drive.totalBytes.get))
    }

  test("the Windows watcher follows UTF-16 paths, filters staging files and releases the handle after cancellation"):
    withNative { library =>
      val directory = Files.createTempDirectory("jcommander-ÄΩ-")
      val staging = directory.resolve(".jcommander-test.part")
      val visible = directory.resolve("sichtbar-ü.txt")
      val updated = new CountDownLatch(1)
      val cancel = new CancelToken
      val watcher = new Win32DirectoryWatcher(library)
      val task = new FutureTask[Unit](() =>
        watcher.watch(Location.fromLocalPath(directory))(() => updated.countDown())(using cancel)
      )
      Thread.startVirtualThread(task)
      try
        for sample <- 1 to 5 do
          Files.writeString(staging, sample.toString)
          Thread.sleep(90)
        assert(updated.getCount == 1, "An internal staging file caused a notification")
        Files.move(staging, visible)
        assert(updated.await(5, TimeUnit.SECONDS), "No notification from ReadDirectoryChangesW")
      finally
        cancel.cancel()
        try task.get(2, TimeUnit.SECONDS)
        finally
          Using.resource(Files.list(directory))(_.iterator().asScala.foreach(Files.delete))
          Files.delete(directory)
    }

  test("native copies preserve Windows metadata and native moves never replace an existing target"):
    withNative { library =>
      val backend = new Win32LocalTransfer(library)
      val directory = Files.createTempDirectory("jcommander-copy-")
      val source = directory.resolve("Quelle-ä.txt")
      val staged = directory.resolve("Zwischenstand-Ω.txt")
      val existing = directory.resolve("Belegt-ß.txt")
      val moved = directory.resolve("Verschoben-ü.txt")
      val payload = Array.tabulate[Byte](256 * 1024)(_.toByte)
      val modified = FileTime.fromMillis(1690000000000L)
      try
        Files.write(source, payload)
        Files.setLastModifiedTime(source, modified)
        val hasStreams = Files.getFileStore(source).supportsFileAttributeView(classOf[UserDefinedFileAttributeView])
        val stream = Array[Byte](11, 22, 33)
        if hasStreams then
          Files.getFileAttributeView(source, classOf[UserDefinedFileAttributeView])
            .write("jcommander-test", ByteBuffer.wrap(stream))
        Files.setAttribute(source, "dos:readonly", Boolean.box(true))

        val reports = Vector.newBuilder[Long]
        val bytes = backend.copyToNew(source, staged, value =>
          reports += value
          ()
        , control(new CancelToken))
        assert(bytes >= payload.length)
        assert(reports.result().last == bytes)
        assert(Files.readAllBytes(staged).sameElements(payload))
        assert(Files.getLastModifiedTime(staged) == Files.getLastModifiedTime(source))
        assert(Files.getAttribute(staged, "dos:readonly") == Boolean.box(true))
        if hasStreams then
          val result = ByteBuffer.allocate(stream.length)
          val attributes = Files.getFileAttributeView(staged, classOf[UserDefinedFileAttributeView])
          assert(attributes.read("jcommander-test", result) == stream.length)
          assert(result.array().sameElements(stream))

        Files.writeString(existing, "keep me")
        val copyConflict = intercept[VfsException](backend.copyToNew(source, existing, _ => (), control(new CancelToken)))
        assert(copyConflict.error.isInstanceOf[VfsError.AlreadyExists])
        val moveConflict = intercept[VfsException](backend.moveOnDevice(source, existing))
        assert(moveConflict.error.isInstanceOf[VfsError.AlreadyExists])
        assert(Files.readString(existing) == "keep me")
        assert(Files.isRegularFile(source))
        assert(backend.moveOnDevice(staged, moved))
        assert(!Files.exists(staged))
        assert(Files.readAllBytes(moved).sameElements(payload))
        backend.discardCopy(moved)
        assert(!Files.exists(moved))
      finally
        backend.discardCopy(staged)
        backend.discardCopy(moved)
        Files.deleteIfExists(existing)
        if Files.exists(source) then
          Files.setAttribute(source, "dos:readonly", Boolean.box(false))
          Files.delete(source)
        Files.delete(directory)
    }

  test("an initially paused native copy can be cancelled before it creates a staged file"):
    withNative { library =>
      val backend = new Win32LocalTransfer(library)
      val directory = Files.createTempDirectory("jcommander-paused-")
      val source = directory.resolve("source.txt")
      val staged = directory.resolve("staged.txt")
      val polled = new CountDownLatch(1)
      val cancel = new CancelToken
      val paused = control(cancel, () =>
        polled.countDown()
        true
      )
      val task = new FutureTask[Long](() => backend.copyToNew(source, staged, _ => (), paused))
      try
        Files.writeString(source, "pause me")
        Thread.startVirtualThread(task)
        assert(polled.await(5, TimeUnit.SECONDS))
        assert(!task.isDone)
        cancel.cancel()
        val failed = intercept[ExecutionException](task.get(5, TimeUnit.SECONDS))
        assert(failed.getCause.asInstanceOf[VfsException].error == VfsError.Cancelled)
        assert(!Files.exists(staged))
        assert(Files.readString(source) == "pause me")
      finally
        cancel.cancel()
        task.cancel(true)
        backend.discardCopy(staged)
        Files.deleteIfExists(source)
        Files.delete(directory)
    }

  private def control(cancel: CancelToken, paused: () => Boolean = () => false): OperationControl = new OperationControl:
    override def isCancelled: Boolean = cancel.isCancelled
    override def isPaused: Boolean = paused()
    override def checkpoint(): Unit = check()
    override def decide(question: OperationQuestion): OperationDecision = fail(s"Unexpected question $question")

  private def withNative(test: DefaultWindowsLibrary => Unit): Unit =
    val configured = WindowsBindings.libraryPath()
    assume(configured.exists(path => Files.isRegularFile(path)), "Build the DLL with buildWindowsNative first")
    val library = new DefaultWindowsLibrary
    try
      assert(library.probe() == Availability.Available)
      test(library)
    finally library.shutdown()
