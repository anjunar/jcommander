package com.anjunar.jcommander.platform.windows

import java.lang.foreign.{Arena, Linker, MemoryLayout, MemorySegment, SymbolLookup}
import java.lang.foreign.ValueLayout.{ADDRESS, JAVA_CHAR, JAVA_INT, JAVA_LONG}
import java.lang.invoke.MethodHandle
import java.nio.file.{Files, Path, Paths}
import java.util.Locale
import java.util.concurrent.{Callable, CompletableFuture, ExecutionException, Executors, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.jdk.OptionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.{Cancel, Location, TrashProgress, VfsError, VfsException, VolumeKind}
import com.anjunar.jcommander.spi.{Availability, IconImage, OperationControl, Os, Pty, VolumeInfo}
import com.anjunar.scalaee.annotation.PreDestroy
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.reflection.annotation.reflect

/** IFileOperation kinds of `jcn_shell_op_open` (jcommander_native.h). */
private[windows] object ShellKind:
  val Trash = 0
  val Delete = 1
  val Copy = 2
  val Move = 3
  val CreateDirectory = 4
  val Rename = 5

@reflect
trait WindowsLibrary:
  def probe(): Availability
  def volumes(): Vector[VolumeInfo]
  def watch(path: Path)(onChange: () => Unit)(using Cancel): Unit
  def copyToNew(source: Path, staged: Path, reportBytes: Long => Unit, control: OperationControl): Long
  def moveOnDevice(source: Path, target: Path): Boolean
  def discardCopy(staged: Path): Unit

  /** IFileOperation of [[ShellKind]] on a library-owned STA thread; blocks until it ends, an
    * interrupt or `cancel` stops it at the next item. `progress` tells how far a [[ShellKind.Trash]] is.
    */
  def shellOperation(kind: Int, items: Seq[Path], target: Option[String], progress: TrashProgress => Unit = _ => ())(
      using cancel: Cancel = Cancel.Uncancelled
  ): Unit
  def openDefault(path: Path): Unit
  def showProperties(path: Path): Boolean
  def openWith(path: Path): Boolean
  def showContextMenu(paths: Seq[Path], screenX: Int, screenY: Int): Boolean
  def resolveLink(path: Path): Option[Path]

  /** Shell icon; `name` is the real path when `realFile`, otherwise a name whose extension counts. */
  def icon(name: String, realFile: Boolean, directory: Boolean, size: Int): Option[IconImage]
  def clipboardRead(): Option[(Vector[Path], Boolean)]
  def clipboardWrite(paths: Vector[Path], move: Boolean): Unit

  /** Asynchronous and coalesced: only the latest request per burst reaches the taskbar. */
  def taskbarProgress(windowTitle: String, state: Int, completed: Int, total: Int): Unit
  def secretLoad(target: String): Option[Array[Char]]
  def secretStore(target: String, secret: Array[Char]): Unit
  def secretRemove(target: String): Unit
  def openPty(commandLine: String, directory: Path, columns: Int, rows: Int): Pty

@ApplicationScoped
class DefaultWindowsLibrary extends WindowsLibrary:
  private val executor = Executors.newCachedThreadPool(
    Thread.ofPlatform().daemon().name("jcommander-win32-", 0L).factory()
  )
  @volatile private var opened: Option[WindowsBindings] = None
  private val taskbar = new AtomicReference[Option[(String, Int, Int, Int)]](None)

  private lazy val loaded: Either[String, WindowsBindings] =
    try
      val x64 = Set("amd64", "x86_64", "x64").contains(System.getProperty("os.arch", "").toLowerCase(Locale.ROOT))
      if Os.current != Os.Windows || !x64 then Left("The DLL requires Windows x64")
      else
        WindowsBindings.libraryPath() match
          case Some(path) if path.isAbsolute && Files.isRegularFile(path) =>
            val bindings = WindowsBindings.open(path)
            opened = Some(bindings)
            Right(bindings)
          case Some(path) => Left(s"Native library is unavailable at $path")
          case None => Left("No Windows native library path")
    catch
      case error: LinkageError => Left(error.toString)
      case NonFatal(error)    => Left(error.toString)

  override def probe(): Availability = loaded match
    case Right(_)     => Availability.Available
    case Left(reason) => Availability.Unavailable(reason)

  override def volumes(): Vector[VolumeInfo] =
    onPlatform(_.volumes())

  override def watch(path: Path)(onChange: () => Unit)(using cancel: Cancel): Unit =
    cancel.check()
    onPlatform(_.watch(path, onChange, cancel))

  override def copyToNew(source: Path, staged: Path, reportBytes: Long => Unit, control: OperationControl): Long =
    control.checkpoint()
    val native = bindings
    untilDone(stop => native.copyToNew(source, staged, reportBytes, control, stop))

  override def moveOnDevice(source: Path, target: Path): Boolean =
    onPlatform(_.moveOnDevice(source, target))

  override def discardCopy(staged: Path): Unit =
    onPlatform(_.discardCopy(staged))

  override def shellOperation(kind: Int, items: Seq[Path], target: Option[String], progress: TrashProgress => Unit)(
      using cancel: Cancel
  ): Unit =
    if items.nonEmpty then
      val native = bindings
      untilDone(stop => native.shellOperation(kind, items, target, progress, cancel, stop))

  override def openDefault(path: Path): Unit = onPlatform(_.openDefault(path))
  override def showProperties(path: Path): Boolean = onPlatform(_.showProperties(path))
  override def openWith(path: Path): Boolean = onPlatform(_.openWith(path))

  override def showContextMenu(paths: Seq[Path], screenX: Int, screenY: Int): Boolean =
    paths.nonEmpty && onPlatform(_.showContextMenu(paths, screenX, screenY))

  override def resolveLink(path: Path): Option[Path] = onPlatform(_.resolveLink(path))

  override def icon(name: String, realFile: Boolean, directory: Boolean, size: Int): Option[IconImage] =
    onPlatform(_.icon(name, realFile, directory, size))

  override def clipboardRead(): Option[(Vector[Path], Boolean)] = onPlatform(_.clipboardRead())

  override def clipboardWrite(paths: Vector[Path], move: Boolean): Unit =
    onPlatform(_.clipboardWrite(paths, move))

  override def taskbarProgress(windowTitle: String, state: Int, completed: Int, total: Int): Unit =
    loaded.foreach { native =>
      if taskbar.getAndSet(Some((windowTitle, state, completed, total))).isEmpty then
        try
          executor.execute(() =>
            taskbar.getAndSet(None).foreach { (title, latest, done, all) =>
              try native.taskbarProgress(title, latest, done, all)
              catch case NonFatal(_) => () // the button may not exist yet
            }
          )
        catch case NonFatal(_) => taskbar.set(None)
    }

  override def secretLoad(target: String): Option[Array[Char]] = onPlatform(_.secretLoad(target))
  override def secretStore(target: String, secret: Array[Char]): Unit = onPlatform(_.secretStore(target, secret))
  override def secretRemove(target: String): Unit = onPlatform(_.secretRemove(target))

  override def openPty(commandLine: String, directory: Path, columns: Int, rows: Int): Pty =
    onPlatform(native => native.openPty(commandLine, directory, columns, rows, executor))

  private def bindings: WindowsBindings =
    loaded.fold(reason => throw VfsException(VfsError.IoFailure(reason)), identity)

  // A polled native handle on a platform thread; an interrupt asks the worker to stop and waits
  // until the native side has released the handle.
  private def untilDone[A](work: AtomicBoolean => A): A =
    val stop = new AtomicBoolean(false)
    val pending = CompletableFuture.supplyAsync(() => work(stop), executor)
    try pending.get()
    catch
      case interrupted: InterruptedException =>
        stop.set(true)
        pending.handle[Unit]((_, _) => ()).join()
        throw interrupted
      case failed: ExecutionException => throw failed.getCause

  private def onPlatform[A](use: WindowsBindings => A): A =
    val native = bindings
    val pending = executor.submit(new Callable[A]:
      override def call(): A = use(native)
    )
    try pending.get()
    catch
      case interrupted: InterruptedException =>
        pending.cancel(true)
        throw interrupted
      case failed: ExecutionException => throw failed.getCause

  @PreDestroy
  def shutdown(): Unit =
    executor.shutdownNow()
    // Keep the DLL loaded if an OS call is still using its code.
    if executor.awaitTermination(3, TimeUnit.SECONDS) then opened.foreach(_.close())

private[windows] final class WindowsBindings(arena: Arena, handles: Map[WindowsFunction, MethodHandle])
    extends AutoCloseable:
  import WindowsFunction.*

  private val driveCount = 26
  private val volumeLayout = MemoryLayout.structLayout(
    JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_INT,
    MemoryLayout.sequenceLayout(4, JAVA_CHAR),
    MemoryLayout.sequenceLayout(264, JAVA_CHAR)
  )
  private val copyProgressLayout = MemoryLayout.structLayout(JAVA_LONG, JAVA_INT, JAVA_INT)

  def volumes(): Vector[VolumeInfo] = Using.resource(Arena.ofConfined()) { local =>
    val rows = local.allocate(volumeLayout, driveCount)
    val written = local.allocate(JAVA_INT)
    check(invoke(ListVolumes, rows, Int.box(driveCount), written), "GetLogicalDrives")
    val count = written.get(JAVA_INT, 0)
    if count < 0 || count > driveCount then
      throw VfsException(VfsError.IoFailure(s"Invalid native volume count: $count"))

    Vector.tabulate(count) { index =>
      val row = rows.asSlice(index * volumeLayout.byteSize(), volumeLayout)
      val root = utf16(row, 24, 4)
      val label = utf16(row, 32, 264)
      val location = Location.fromLocalPath(Paths.get(root))
      val kind = row.get(JAVA_INT, 16) match
        case 2 => VolumeKind.Removable
        case 3 => VolumeKind.Fixed
        case 4 => VolumeKind.Network
        case 5 => VolumeKind.Optical
        case _ => VolumeKind.Other
      val hasSpace = row.get(JAVA_INT, 20) != 0
      def sizeAt(offset: Long): Option[Long] =
        Option.when(hasSpace)(row.get(JAVA_LONG, offset)).filter(_ >= 0L)

      VolumeInfo(location, label, kind, sizeAt(0), sizeAt(8))
    }
  }

  def watch(path: Path, onChange: () => Unit, cancel: Cancel): Unit = Using.resource(Arena.ofConfined()) { local =>
    val result = local.allocate(ADDRESS)
    check(invoke(WatchOpen, utf16Path(local, path), result), "watch", path.toString)
    val handle = result.get(ADDRESS, 0)
    val changed = local.allocate(JAVA_INT)
    try
      var firstChange = 0L
      while !cancel.isCancelled && !Thread.currentThread().isInterrupted do
        val timeout = if firstChange == 0L then 250 else 80
        check(invoke(WatchPoll, handle, Int.box(timeout), changed), "watch", path.toString)
        val now = System.nanoTime()
        val dirty = changed.get(JAVA_INT, 0) != 0
        if dirty && firstChange == 0L then firstChange = now
        if firstChange != 0L && (!dirty || now - firstChange >= 300_000_000L) then
          if !cancel.isCancelled && !Thread.currentThread().isInterrupted then onChange()
          firstChange = 0L
    finally handles(WatchClose).invokeWithArguments(handle)
  }

  def copyToNew(
      source: Path,
      staged: Path,
      reportBytes: Long => Unit,
      control: OperationControl,
      stop: AtomicBoolean
  ): Long = Using.resource(Arena.ofConfined()) { local =>
    val result = local.allocate(ADDRESS)
    val reading = local.allocate(copyProgressLayout)
    control.check()
    check(invoke(CopyOpen, utf16Path(local, source), utf16Path(local, staged), result), "CopyFile2", source.toString)
    val handle = result.get(ADDRESS, 0)
    var bytes = 0L
    try
      while reading.get(JAVA_INT, 8) == 0 do
        val action =
          if stop.get() || control.isCancelled || Thread.currentThread().isInterrupted then 2
          else if control.isPaused then 1
          else 0
        check(invoke(CopyPoll, handle, Int.box(75), Int.box(action), reading), "CopyFile2", source.toString)
        val current = reading.get(JAVA_LONG, 0)
        if current > bytes then
          bytes = current
          reportBytes(bytes)
      check(reading.get(JAVA_INT, 12), "CopyFile2", source.toString)
      bytes
    finally handles(CopyClose).invokeWithArguments(handle)
  }

  def moveOnDevice(source: Path, target: Path): Boolean = Using.resource(Arena.ofConfined()) { local =>
    val status = invoke(MoveNew, utf16Path(local, source), utf16Path(local, target))
    if status == 17 then false // ERROR_NOT_SAME_DEVICE
    else
      check(status, "MoveFileWithProgressW", target.toString)
      true
  }

  def discardCopy(staged: Path): Unit = Using.resource(Arena.ofConfined()) { local =>
    check(invoke(DiscardCopy, utf16Path(local, staged)), "discard copy", staged.toString)
  }

  // --- Shell and COM (ABI 3) ---

  def shellOperation(
      kind: Int,
      items: Seq[Path],
      target: Option[String],
      progress: TrashProgress => Unit,
      cancel: Cancel,
      stop: AtomicBoolean
  ): Unit =
    Using.resource(Arena.ofConfined()) { local =>
      val operation = if kind == ShellKind.Trash then "trash" else "IFileOperation"
      val subject = items.head.toString
      val result = local.allocate(ADDRESS)
      val destination = target.fold(MemorySegment.NULL)(text => utf16String(local, text))
      check(invoke(ShellOpOpen, Int.box(kind), pathList(local, items), destination, result), operation, subject)
      val handle = result.get(ADDRESS, 0)
      val done = local.allocate(JAVA_INT)
      val status = local.allocate(JAVA_INT)
      val entries = local.allocate(JAVA_INT)
      val moving = local.allocate(JAVA_INT)
      done.set(JAVA_INT, 0, 0)
      var last = Option.empty[TrashProgress]
      try
        while done.get(JAVA_INT, 0) == 0 do
          val halt = if stop.get() || cancel.isCancelled || Thread.currentThread().isInterrupted then 1 else 0
          check(invoke(ShellOpPoll, handle, Int.box(100), Int.box(halt), done, status), operation, subject)
          if kind == ShellKind.Trash && done.get(JAVA_INT, 0) == 0 then
            check(invoke(ShellOpProgress, handle, entries, moving), operation, subject)
            val now =
              if moving.get(JAVA_INT, 0) != 0 then TrashProgress.Moving
              else TrashProgress.Checking(Integer.toUnsignedLong(entries.get(JAVA_INT, 0)))
            if !last.contains(now) then
              last = Some(now)
              progress(now)
        check(status.get(JAVA_INT, 0), operation, subject)
      finally handles(ShellOpClose).invokeWithArguments(handle)
    }

  def openDefault(path: Path): Unit = Using.resource(Arena.ofConfined()) { local =>
    val status = invoke(ShellOpen, shellPath(local, path))
    if status != 1223 then check(status, "ShellExecuteExW", path.toString) // 1223: the user closed the chooser
  }

  def showProperties(path: Path): Boolean = Using.resource(Arena.ofConfined()) { local =>
    invoke(ShellProperties, shellPath(local, path)) == 0
  }

  def openWith(path: Path): Boolean = Using.resource(Arena.ofConfined()) { local =>
    invoke(ShellOpenWith, shellPath(local, path)) == 0
  }

  def showContextMenu(paths: Seq[Path], screenX: Int, screenY: Int): Boolean = Using.resource(Arena.ofConfined()) {
    local =>
      val invoked = local.allocate(JAVA_INT)
      invoke(ShellContextMenu, pathList(local, paths), Int.box(screenX), Int.box(screenY), invoked) == 0
  }

  def resolveLink(path: Path): Option[Path] = Using.resource(Arena.ofConfined()) { local =>
    val length = local.allocate(JAVA_INT)
    def attempt(capacity: Int): Option[Path] =
      val buffer = local.allocate(JAVA_CHAR, capacity.toLong)
      invoke(ShellResolveLink, shellPath(local, path), buffer, Int.box(capacity), length) match
        case 0   => Some(Paths.get(utf16(buffer, 0, length.get(JAVA_INT, 0))))
        case 234 if length.get(JAVA_INT, 0) >= capacity => attempt(length.get(JAVA_INT, 0) + 1)
        case 2 | 3 => throw VfsException(VfsError.NotFound(path.toString))
        case _   => None // no link, or a link to something that is not a file
    attempt(1024)
  }

  def icon(name: String, realFile: Boolean, directory: Boolean, size: Int): Option[IconImage] =
    Using.resource(Arena.ofConfined()) { local =>
      val side = size.max(1).min(256)
      val pixels = local.allocate(JAVA_INT, side.toLong * side)
      val flags = (if realFile then 1 else 0) | (if directory then 2 else 0)
      val status = invoke(Icon, utf16String(local, name), Int.box(flags), Int.box(side), pixels, Int.box(side * side))
      Option.when(status == 0)(IconImage(side, side, pixels.toArray(JAVA_INT)))
    }

  def clipboardRead(): Option[(Vector[Path], Boolean)] = Using.resource(Arena.ofConfined()) { local =>
    val length = local.allocate(JAVA_INT)
    val move = local.allocate(JAVA_INT)
    def attempt(capacity: Int): Option[(Vector[Path], Boolean)] =
      val buffer = local.allocate(JAVA_CHAR, capacity.toLong)
      val status = invoke(ClipboardRead, buffer, Int.box(capacity), length, move)
      val needed = length.get(JAVA_INT, 0)
      if status == 234 && needed > capacity then attempt(needed)
      else
        check(status, "clipboard")
        val text = utf16(buffer, 0, needed.min(capacity), stopAtNul = false)
        val paths = text.split('\u0000').iterator.filter(_.nonEmpty).map(Paths.get(_)).toVector
        Option.when(paths.nonEmpty)(paths -> (move.get(JAVA_INT, 0) != 0))
    attempt(4096)
  }

  def clipboardWrite(paths: Vector[Path], move: Boolean): Unit = Using.resource(Arena.ofConfined()) { local =>
    check(invoke(ClipboardWrite, pathList(local, paths), Int.box(if move then 1 else 0)), "clipboard")
  }

  def taskbarProgress(windowTitle: String, state: Int, completed: Int, total: Int): Unit =
    Using.resource(Arena.ofConfined()) { local =>
      check(invoke(TaskbarProgress, utf16String(local, windowTitle), Int.box(state), Int.box(completed),
        Int.box(total)), "ITaskbarList3")
    }

  def secretLoad(target: String): Option[Array[Char]] = Using.resource(Arena.ofConfined()) { local =>
    val length = local.allocate(JAVA_INT)
    def attempt(capacity: Int): Option[Array[Char]] =
      val buffer = local.allocate(JAVA_CHAR, capacity.toLong)
      try
        invoke(SecretLoad, utf16String(local, target), buffer, Int.box(capacity), length) match
          case 0 =>
            val count = length.get(JAVA_INT, 0)
            Some(Array.tabulate(count)(index => buffer.getAtIndex(JAVA_CHAR, index.toLong)))
          case 1168 => None // ERROR_NOT_FOUND
          case 234 if length.get(JAVA_INT, 0) > capacity => attempt(length.get(JAVA_INT, 0))
          case status =>
            check(status, "CredReadW", target)
            None
      finally buffer.fill(0)
    attempt(256)
  }

  def secretStore(target: String, secret: Array[Char]): Unit = Using.resource(Arena.ofConfined()) { local =>
    val buffer = local.allocate(JAVA_CHAR, secret.length.max(1).toLong)
    try
      secret.indices.foreach(index => buffer.setAtIndex(JAVA_CHAR, index.toLong, secret(index)))
      check(invoke(SecretStore, utf16String(local, target), buffer, Int.box(secret.length)), "CredWriteW", target)
    finally buffer.fill(0)
  }

  def secretRemove(target: String): Unit = Using.resource(Arena.ofConfined()) { local =>
    val status = invoke(SecretRemove, utf16String(local, target))
    if status != 1168 then check(status, "CredDeleteW", target)
  }

  def openPty(commandLine: String, directory: Path, columns: Int, rows: Int, offload: java.util.concurrent.Executor): Pty =
    Using.resource(Arena.ofConfined()) { local =>
      val result = local.allocate(ADDRESS)
      check(invoke(PtyOpen, utf16String(local, commandLine), shellPath(local, directory), Int.box(columns.max(1)),
        Int.box(rows.max(1)), result), "ConPTY", directory.toString)
      new WindowsPty(this, result.get(ADDRESS, 0), offload)
    }

  // --- Helpers shared with WindowsPty ---

  private[windows] def invoke(function: WindowsFunction, args: AnyRef*): Int =
    handles(function).invokeWithArguments(args*).asInstanceOf[Int]

  private[windows] def invokeVoid(function: WindowsFunction, args: AnyRef*): Unit =
    handles(function).invokeWithArguments(args*)

  private def utf16Path(local: Arena, path: Path): MemorySegment =
    utf16String(local, WindowsBindings.extendedPath(path))

  /** Shell APIs parse plain absolute paths; the `\\?\` prefix is for the Win32 file functions. */
  private def shellPath(local: Arena, path: Path): MemorySegment =
    utf16String(local, path.toAbsolutePath.normalize().toString)

  private def utf16String(local: Arena, text: String): MemorySegment =
    val segment = local.allocate(JAVA_CHAR, text.length.toLong + 1)
    text.indices.foreach(index => segment.setAtIndex(JAVA_CHAR, index.toLong, text.charAt(index)))
    segment.setAtIndex(JAVA_CHAR, text.length.toLong, '\u0000')
    segment

  /** NUL-separated paths closed by an empty string. */
  private def pathList(local: Arena, paths: Seq[Path]): MemorySegment =
    val text = paths.map(_.toAbsolutePath.normalize().toString).mkString("", "\u0000", "\u0000")
    utf16String(local, text)

  private def utf16(segment: MemorySegment, offset: Long, length: Int, stopAtNul: Boolean = true): String =
    val result = new java.lang.StringBuilder(length)
    var index = 0
    while index < length do
      val value = segment.get(JAVA_CHAR, offset + 2L * index)
      if stopAtNul && value == '\u0000' then return result.toString
      result.append(value)
      index += 1
    result.toString

  private[windows] def check(status: Int, operation: String, path: String = ""): Unit =
    if status != 0 then throw VfsException(WindowsBindings.error(status, operation, path))

  override def close(): Unit =
    try invokeVoid(Shutdown)
    finally arena.close()

private[windows] object WindowsBindings:
  private val expectedAbi = 4
  private val libraryName = "jcommander_native.dll"

  def libraryPath(): Option[Path] =
    Option(System.getProperty("jcommander.native.library")) match
      case Some(value) => Some(Paths.get(value).toAbsolutePath.normalize())
      case None =>
        ProcessHandle.current().info().command().toScala.map(Paths.get(_)).filterNot { executable =>
          Set("java.exe", "javaw.exe").contains(executable.getFileName.toString.toLowerCase(Locale.ROOT))
        }.flatMap(executable => Option(executable.getParent)).map(_.resolve(libraryName))

  def open(path: Path): WindowsBindings =
    val arena = Arena.ofShared()
    try
      val lookup = SymbolLookup.libraryLookup(path, arena)
      val linker = Linker.nativeLinker()
      def bind(function: WindowsFunction): MethodHandle =
        linker.downcallHandle(lookup.find(function.exportName).orElseThrow(), function.descriptor)

      val versionHandle = bind(WindowsFunction.AbiVersion)
      val actual = versionHandle.invokeWithArguments().asInstanceOf[Int]
      if actual != expectedAbi then throw new IllegalArgumentException(s"Windows DLL ABI $actual, expected $expectedAbi")
      new WindowsBindings(arena, WindowsFunction.values.iterator.map(fn => fn -> bind(fn)).toMap)
    catch
      case error: Throwable =>
        arena.close()
        throw error

  def extendedPath(path: Path): String =
    val absolute = path.toAbsolutePath.normalize().toString
    if absolute.startsWith("\\\\?\\") then absolute
    else if absolute.startsWith("\\\\") then "\\\\?\\UNC\\" + absolute.drop(2)
    else "\\\\?\\" + absolute

  /** Win32 status (or an HRESULT without Win32 equivalent) to the domain error. */
  def error(status: Int, operation: String, path: String): VfsError = status match
    case 2 | 3 if path.nonEmpty         => VfsError.NotFound(path)
    case 5 | 740 if path.nonEmpty       => VfsError.AccessDenied(path) // 740: elevation required
    case 32 | 33 if path.nonEmpty       => VfsError.InUse(path)
    case 39 | 112 if path.nonEmpty      => VfsError.NoSpace(path)
    case 50                             => VfsError.Unsupported(operation)
    case 80 | 183 if path.nonEmpty      => VfsError.AlreadyExists(path)
    case 123                            => VfsError.InvalidName(path)
    case 145 if path.nonEmpty           => VfsError.DirectoryNotEmpty(path)
    case 267 if path.nonEmpty           => VfsError.NotDirectory(path)
    case 995 | 1223 | 1235              => VfsError.Cancelled
    case hresult if hresult < 0         => VfsError.IoFailure(f"$operation (HRESULT 0x$hresult%08X) $path".trim)
    case _                              => VfsError.IoFailure(s"$operation (Win32 $status) $path".trim)
