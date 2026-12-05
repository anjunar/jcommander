package com.anjunar.jcommander.platform.windows

import java.lang.foreign.{Arena, Linker, MemoryLayout, MemorySegment, SymbolLookup}
import java.lang.foreign.ValueLayout.{ADDRESS, JAVA_CHAR, JAVA_INT, JAVA_LONG}
import java.lang.invoke.MethodHandle
import java.nio.file.{Files, Path, Paths}
import java.util.Locale
import java.util.concurrent.{Callable, CompletableFuture, ExecutionException, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.OptionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.{Cancel, Location, VfsError, VfsException, VolumeKind}
import com.anjunar.jcommander.spi.{Availability, OperationControl, Os, VolumeInfo}
import com.anjunar.scalaee.annotation.PreDestroy
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.reflection.annotation.reflect

@reflect
trait WindowsLibrary:
  def probe(): Availability
  def volumes(): Vector[VolumeInfo]
  def watch(path: Path)(onChange: () => Unit)(using Cancel): Unit
  def copyToNew(source: Path, staged: Path, reportBytes: Long => Unit, control: OperationControl): Long
  def moveOnDevice(source: Path, target: Path): Boolean
  def discardCopy(staged: Path): Unit

@ApplicationScoped
class DefaultWindowsLibrary extends WindowsLibrary:
  private val executor = Executors.newCachedThreadPool(
    Thread.ofPlatform().daemon().name("jcommander-win32-", 0L).factory()
  )
  @volatile private var opened: Option[WindowsBindings] = None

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
    val stop = new AtomicBoolean(false)
    val native = bindings
    val pending = CompletableFuture.supplyAsync(
      () => native.copyToNew(source, staged, reportBytes, control, stop),
      executor
    )
    try pending.get()
    catch
      case interrupted: InterruptedException =>
        stop.set(true)
        // The operation plan can remove the staging directory once the worker has closed the handle.
        pending.handle[Unit]((_, _) => ()).join()
        throw interrupted
      case failed: ExecutionException => throw failed.getCause

  override def moveOnDevice(source: Path, target: Path): Boolean =
    onPlatform(_.moveOnDevice(source, target))

  override def discardCopy(staged: Path): Unit =
    onPlatform(_.discardCopy(staged))

  private def bindings: WindowsBindings =
    loaded.fold(reason => throw VfsException(VfsError.IoFailure(reason)), identity)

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

private final class WindowsBindings(arena: Arena, handles: Map[WindowsFunction, MethodHandle]) extends AutoCloseable:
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

  private def invoke(function: WindowsFunction, args: AnyRef*): Int =
    handles(function).invokeWithArguments(args*).asInstanceOf[Int]

  private def utf16Path(local: Arena, path: Path): MemorySegment =
    val text = WindowsBindings.extendedPath(path)
    val nativePath = local.allocate(JAVA_CHAR, text.length.toLong + 1)
    text.indices.foreach(index => nativePath.setAtIndex(JAVA_CHAR, index, text.charAt(index)))
    nativePath.setAtIndex(JAVA_CHAR, text.length, '\u0000')
    nativePath

  private def utf16(segment: MemorySegment, offset: Long, length: Int): String =
    val result = new java.lang.StringBuilder(length)
    var index = 0
    while index < length do
      val value = segment.get(JAVA_CHAR, offset + 2L * index)
      if value == '\u0000' then return result.toString
      result.append(value)
      index += 1
    result.toString

  private def check(status: Int, operation: String, path: String = ""): Unit =
    if status != 0 then
      val error = status match
        case 2 | 3 if path.nonEmpty => VfsError.NotFound(path)
        case 5 if path.nonEmpty     => VfsError.AccessDenied(path)
        case 32 | 33 if path.nonEmpty => VfsError.InUse(path)
        case 39 | 112 if path.nonEmpty => VfsError.NoSpace(path)
        case 50                    => VfsError.Unsupported(operation)
        case 80 | 183 if path.nonEmpty => VfsError.AlreadyExists(path)
        case 267 if path.nonEmpty   => VfsError.NotDirectory(path)
        case 995 | 1223 | 1235     => VfsError.Cancelled
        case _                      => VfsError.IoFailure(s"$operation (Win32 $status) $path".trim)
      throw VfsException(error)

  override def close(): Unit = arena.close()

private object WindowsBindings:
  private val expectedAbi = 2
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
