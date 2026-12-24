package com.anjunar.jcommander.platform.windows

import java.io.ByteArrayOutputStream
import java.lang.foreign.ValueLayout
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.UUID
import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters.*
import scala.util.Using

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.{CancelToken, TrashProgress, VfsError, VfsException}
import com.anjunar.jcommander.spi.{Availability, ElevatedOperation, TaskbarState}

final class WindowsShellBackendsSpec extends AnyFunSuite:

  test("the reachability metadata lists every downcall signature of the bindings"):
    val resource = "META-INF/native-image/com.anjunar/jcommander-platform-windows/reachability-metadata.json"
    val metadata = Using.resource(getClass.getClassLoader.getResourceAsStream(resource)) { stream =>
      assert(stream != null, s"$resource is missing")
      new String(stream.readAllBytes(), StandardCharsets.UTF_8)
    }
    def name(layout: java.lang.foreign.MemoryLayout): String = layout match
      case _: ValueLayout.OfInt   => "int"
      case _: java.lang.foreign.AddressLayout => "void*"
      case other                  => fail(s"Unexpected layout $other")
    WindowsFunction.values.foreach { function =>
      val result = function.descriptor.returnLayout().map(name(_)).orElse("void")
      val parameters = function.descriptor.argumentLayouts().asScala.map(name)
      val list = if parameters.isEmpty then "[]" else parameters.mkString("[\"", "\", \"", "\"]")
      val entry = s"""{"returnType": "$result", "parameterTypes": $list}"""
      assert(metadata.contains(entry), s"${function.exportName}: $entry is not registered")
    }

  test("secrets survive a roundtrip through the Credential Manager and can be removed"):
    withNative { library =>
      val store = new Win32SecretStore(library)
      assert(store.probe() == Availability.Available && store.supported)
      val key = s"test-${UUID.randomUUID()}"
      val secret = "pässwört-Ω-𝄞".toCharArray
      try
        store.store(key, secret)
        assert(store.load(key).map(_.mkString).contains(secret.mkString))
        store.store(key, Array.empty[Char])
        assert(store.load(key).exists(_.isEmpty))
        store.remove(key)
        assert(store.load(key).isEmpty)
        store.remove(key) // removing a missing secret is fine
      finally store.remove(key)
    }

  test("shell icons for a file name and for folders are non-empty ARGB images of the requested size"):
    withNative { library =>
      val icons = new Win32IconService(library)
      assert(icons.probe() == Availability.Available && icons.supported)
      for size <- Seq(16, 32) do
        val text = icons.iconFor(None, "liesmich.txt", directory = false, size).getOrElse(fail(s"No .txt icon at $size"))
        assert(text.width == size && text.height == size && text.argb.length == size * size)
        assert(text.argb.exists(pixel => (pixel >>> 24) != 0), "The .txt icon is fully transparent")
        val folder = icons.iconFor(None, "Ordner", directory = true, size).getOrElse(fail(s"No folder icon at $size"))
        assert(folder.argb.exists(pixel => (pixel >>> 24) != 0), "The folder icon is fully transparent")
        assert(icons.iconFor(None, "zweite.txt", directory = false, size).exists(_ eq text), "Not cached per extension")
      val cmd = Paths.get(System.getenv("SystemRoot"), "System32", "cmd.exe")
      assert(icons.iconFor(Some(cmd), "cmd.exe", directory = false, 32).exists(_.argb.exists(_ != 0)))
    }

  test("the native clipboard writes and reads file lists with the cut flag"):
    withNative { library =>
      val clipboard = new Win32NativeFileClipboard(library)
      assert(clipboard.probe() == Availability.Available && clipboard.supported)
      val directory = Files.createTempDirectory("jcommander-clip-")
      val files = Vector(directory.resolve("eins-ä.txt"), directory.resolve("zwei Ω.txt"))
      try
        files.foreach(Files.writeString(_, "x"))
        assert(clipboard.write(files, move = true))
        assert(clipboard.read().contains(files -> true))
        assert(clipboard.write(files.take(1), move = false))
        assert(clipboard.read().contains(files.take(1) -> false))
      finally
        files.foreach(Files.deleteIfExists)
        Files.delete(directory)
    }

  test("ConPTY runs the shell, echoes output and reports the exit code"):
    withNative { library =>
      val terminals = new Win32TerminalService(library)
      assert(terminals.probe() == Availability.Available && terminals.supported)
      val directory = Files.createTempDirectory("jcommander-pty-")
      val pty = terminals.openPty(directory, 100, 30).getOrElse(fail("No ConPTY"))
      val collected = new ByteArrayOutputStream()
      val reader = Thread.ofPlatform().daemon().start(() =>
        val buffer = new Array[Byte](4096)
        var count = pty.output.read(buffer)
        while count >= 0 do
          collected.synchronized(collected.write(buffer, 0, count))
          count = pty.output.read(buffer)
      )
      def text: String = collected.synchronized(collected.toString(StandardCharsets.UTF_8))
      def await(condition: => Boolean, what: String): Unit =
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while !condition && System.nanoTime() < deadline do Thread.sleep(50)
        assert(condition, s"$what; output so far: $text")
      try
        assert(pty.interactive)
        pty.resize(120, 40)
        pty.input.write("echo jcommander-pty\r".getBytes(StandardCharsets.UTF_8))
        pty.input.flush()
        // the command line itself and the output of echo
        await("jcommander-pty".r.findAllMatchIn(text).size >= 2, "The echo did not appear")
        assert(pty.isAlive && pty.exitCode.isEmpty)
        pty.input.write("exit 7\r".getBytes(StandardCharsets.UTF_8))
        await(pty.exitCode.isDefined, "The shell did not exit")
        assert(pty.exitCode.contains(7))
        assert(!pty.isAlive)
        reader.join(10_000)
        assert(!reader.isAlive, "The output did not end after the shell exited")
      finally
        pty.close()
        reader.join(5_000)
        Files.delete(directory)
    }

  test("closing a running pseudo terminal ends the shell and its output"):
    withNative { library =>
      val directory = Files.createTempDirectory("jcommander-pty-close-")
      val pty = new Win32TerminalService(library).openPty(directory, 80, 25).getOrElse(fail("No ConPTY"))
      try
        val reader = Thread.ofVirtual().start(() => while pty.output.read() >= 0 do ())
        Thread.sleep(300)
        pty.close()
        reader.join(10_000)
        assert(!reader.isAlive, "A virtual reader stayed blocked after close")
        assert(!pty.isAlive)
        assert(pty.output.read() == -1)
      finally
        pty.close()
        Files.delete(directory)
    }

  test("the recycle bin takes a file and gives it back, or the drive reports that it has none"):
    withNative { library =>
      val trash = new ShellTrashService(library)
      assert(trash.probe() == Availability.Available && trash.supported && trash.restorable)
      val directory = Files.createTempDirectory("jcommander-trash-").toRealPath()
      val file = directory.resolve(s"papierkorb-${UUID.randomUUID()}.txt")
      try
        Files.writeString(file, "recycle me")
        val before = java.time.Instant.now()
        try
          trash.moveToTrash(file)
          assert(!Files.exists(file))
          // Back out of the bin; a second time finds nothing
          assert(trash.restore(file, before))
          assert(Files.readString(file) == "recycle me")
          assert(!trash.restore(file, before))
          // What stands at the place now stays, the entry stays in the bin
          trash.moveToTrash(file)
          Files.writeString(file, "new")
          assert(intercept[VfsException](trash.restore(file, before)).error.isInstanceOf[VfsError.AlreadyExists])
          Files.delete(file)
          assert(trash.restore(file, before))
          assert(Files.readString(file) == "recycle me")
        catch case error: VfsException if !error.error.isInstanceOf[VfsError.AlreadyExists] =>
          info(s"No recycle bin on the temp drive: ${error.error}")
        val missing = intercept[VfsException](trash.moveToTrash(directory.resolve("fehlt.txt")))
        assert(missing.error.isInstanceOf[VfsError.NotFound] || missing.error.isInstanceOf[VfsError.Unsupported])
      finally
        Files.deleteIfExists(file)
        Files.delete(directory)
    }

  test("the recycle bin counts the entries of a folder it checks, and a cancellation then leaves the folder whole"):
    withNative { library =>
      val trash = new ShellTrashService(library)
      val directory = Files.createTempDirectory("jcommander-trash-").toRealPath()
      val folder = Files.createDirectory(directory.resolve("folder"))
      val files = 6000
      def count(): Long = Using.resource(Files.walk(folder))(_.count())
      try
        (0 until files).foreach(i => Files.createFile(folder.resolve(s"$i.txt")))
        val token = new CancelToken
        val before = java.time.Instant.now()
        val stopped = intercept[VfsException](trash.moveToTrash(folder, _ => token.cancel())(using token))
        if stopped.error == VfsError.Cancelled then
          assert(count() == files + 1L)
          val steps = Vector.newBuilder[TrashProgress]
          trash.moveToTrash(folder, steps += _)(using new CancelToken)
          assert(!Files.exists(folder))
          val counts = steps.result().collect { case TrashProgress.Checking(entries) => entries }
          assert(counts.nonEmpty && counts == counts.sorted && counts.last <= files + 2L)
          assert(trash.restore(folder, before))
          assert(count() == files + 1L)
        else info(s"No recycle bin on the temp drive: ${stopped.error}")
      finally Using.resource(Files.walk(directory))(_.sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete(_)))
    }

  test("shell links resolve to their target and other files are no links"):
    withNative { library =>
      val shell = new Win32ShellService(library)
      assert(shell.probe() == Availability.Available && shell.supported)
      val directory = Files.createTempDirectory("jcommander-link-").toRealPath()
      val target = directory.resolve("ziel.txt")
      val link = directory.resolve("verweis.lnk")
      try
        Files.writeString(target, "target")
        def quoted(path: Path) = "'" + path.toString.replace("'", "''") + "'"
        val script = s"$$s = (New-Object -ComObject WScript.Shell).CreateShortcut(${quoted(link)}); " +
          s"$$s.TargetPath = ${quoted(target)}; $$s.Save()"
        val process = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script)
          .redirectErrorStream(true).start()
        val log = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
        assert(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0, log)
        assert(Files.isRegularFile(link), log)

        assert(shell.resolveLink(link).map(_.toRealPath()).contains(target.toRealPath()))
        assert(shell.resolveLink(target).isEmpty)
        assert(shell.showContextMenu(Seq.empty, 0, 0) == false)
      finally
        Files.deleteIfExists(link)
        Files.deleteIfExists(target)
        Files.delete(directory)
    }

  test("the elevation backend runs IFileOperation without a prompt where no rights are missing"):
    withNative { library =>
      val elevation = new ShellElevationService(library)
      assert(elevation.probe() == Availability.Available && elevation.supported)
      val directory = Files.createTempDirectory("jcommander-elevated-")
      val folder = directory.resolve("neu")
      val other = directory.resolve("ziel")
      val file = directory.resolve("datei.txt")
      try
        Files.writeString(file, "elevated")
        elevation.run(ElevatedOperation.CreateDirectory(folder))
        elevation.run(ElevatedOperation.CreateDirectory(other))
        assert(Files.isDirectory(folder) && Files.isDirectory(other))
        elevation.run(ElevatedOperation.Copy(Vector(file), folder))
        assert(Files.readString(folder.resolve("datei.txt")) == "elevated")
        elevation.run(ElevatedOperation.Move(Vector(folder.resolve("datei.txt")), other))
        assert(!Files.exists(folder.resolve("datei.txt")) && Files.isRegularFile(other.resolve("datei.txt")))
        elevation.run(ElevatedOperation.Rename(other.resolve("datei.txt"), "umbenannt.txt"))
        assert(Files.isRegularFile(other.resolve("umbenannt.txt")))
        elevation.run(ElevatedOperation.Delete(Vector(folder, other)))
        assert(!Files.exists(folder) && !Files.exists(other))
        val missing = intercept[VfsException](elevation.run(ElevatedOperation.Delete(Vector(directory.resolve("fehlt")))))
        assert(missing.error.isInstanceOf[VfsError.NotFound])
      finally
        Using.resource(Files.walk(directory)) { paths =>
          paths.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists)
        }
    }

  test("UI backends report availability without showing anything"):
    withNative { library =>
      val shell = new Win32ShellService(library)
      val window = new Win32WindowIntegration(library)
      assert(shell.probe() == Availability.Available && shell.supported)
      assert(window.probe() == Availability.Available && window.supported)
      // No window has this title: the update is dropped quietly.
      window.setProgress(s"no such window ${UUID.randomUUID()}", TaskbarState.Normal, 1, 2)
      window.setProgress("", TaskbarState.None, 0, 0)
    }

  private def withNative(test: DefaultWindowsLibrary => Unit): Unit =
    val configured = WindowsBindings.libraryPath()
    assume(configured.exists(path => Files.isRegularFile(path)), "Build the DLL with buildWindowsNative first")
    val library = new DefaultWindowsLibrary
    try
      assert(library.probe() == Availability.Available)
      test(library)
    finally library.shutdown()
