package com.anjunar.jcommander.platform.windows

import java.lang.ProcessBuilder.Redirect
import java.nio.file.{AccessDeniedException, Files, LinkOption, Path, Paths}
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.{Cancel, TrashProgress, VfsError, VfsException}
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** Recycle bin through IFileOperation: Explorer keeps an undo entry, no UI is shown (§5.2). */
@Candidate
@Backend(id = "shell", os = Os.Windows, priority = 200, native = true)
@ApplicationScoped
class ShellTrashService(library: WindowsLibrary) extends TrashService:
  override def probe(): Availability = library.probe()
  override def supported: Boolean = true

  override def moveToTrash(path: Path): Unit =
    library.shellOperation(ShellKind.Trash, Vector(path), None)

  override def moveToTrash(path: Path, progress: TrashProgress => Unit)(using Cancel): Unit =
    library.shellOperation(ShellKind.Trash, Vector(path), None, progress)

  override def restorable: Boolean = true

  override def restore(original: Path, since: Instant): Boolean =
    try RecycleBin.restore(original, since, RecycleBin.binsFor(original))
    catch
      case e: VfsException            => throw e
      case e: AccessDeniedException   => throw VfsException(VfsError.AccessDenied(e.getFile))
      case NonFatal(e)                => throw VfsException(VfsError.IoFailure(String.valueOf(e.getMessage)))

/** Repeats a local operation through IFileOperation, which shows the UAC prompt (§6.4). Existing
  * targets are overwritten: the conflict rules of the core ran before the operation failed.
  */
@Candidate
@Backend(id = "shell", os = Os.Windows, priority = 200, native = true)
@ApplicationScoped
class ShellElevationService(library: WindowsLibrary) extends ElevationService:
  override def probe(): Availability = library.probe()
  override def supported: Boolean = true

  override def run(operation: ElevatedOperation): Unit = operation match
    case ElevatedOperation.Copy(sources, directory) =>
      library.shellOperation(ShellKind.Copy, sources, Some(directory.toAbsolutePath.normalize().toString))
    case ElevatedOperation.Move(sources, directory) =>
      library.shellOperation(ShellKind.Move, sources, Some(directory.toAbsolutePath.normalize().toString))
    case ElevatedOperation.Delete(sources) =>
      library.shellOperation(ShellKind.Delete, sources, None)
    case ElevatedOperation.CreateDirectory(path) =>
      library.shellOperation(ShellKind.CreateDirectory, Vector(path), None)
    case ElevatedOperation.Rename(source, name) =>
      if name.isEmpty || name.exists(c => c == '\\' || c == '/') then throw VfsException(VfsError.InvalidName(name))
      library.shellOperation(ShellKind.Rename, Vector(source), Some(name))

@Candidate
@Backend(id = "win32", os = Os.Windows, priority = 200, native = true)
@ApplicationScoped
class Win32ShellService(library: WindowsLibrary) extends ShellService:
  override def probe(): Availability = library.probe()
  override def supported: Boolean = true

  override def openDefault(path: Path): Unit = library.openDefault(path)

  override def showProperties(path: Path): Boolean = quietly(library.showProperties(path))

  override def openWith(path: Path): Boolean = quietly(library.openWith(path))

  override def hasContextMenu: Boolean = true

  override def showContextMenu(paths: Seq[Path], screenX: Double, screenY: Double): Boolean =
    paths.nonEmpty && quietly(library.showContextMenu(paths, math.round(screenX).toInt, math.round(screenY).toInt))

  override def resolveLink(path: Path): Option[Path] =
    if !path.getFileName.toString.toLowerCase(Locale.ROOT).endsWith(".lnk") then None
    else library.resolveLink(path)

  private def quietly(call: => Boolean): Boolean =
    try call
    catch case _: VfsException => false

/** Shell icons, cached per extension; files whose icon is their own (programs, icons, links) are
  * asked per file. Folders use the generic folder icon.
  */
@Candidate
@Backend(id = "win32", os = Os.Windows, priority = 200, native = true)
@ApplicationScoped
class Win32IconService(library: WindowsLibrary) extends IconService:
  private val perFile = Set("exe", "ico", "lnk", "url", "cur", "ani", "scr", "cpl", "msc", "appref-ms")
  private val cache = new ConcurrentHashMap[(String, Boolean, Int), Option[IconImage]]()

  override def probe(): Availability = library.probe()
  override def supported: Boolean = true

  override def iconFor(path: Option[Path], name: String, directory: Boolean, size: Int): Option[IconImage] =
    val side = size.max(1).min(256)
    if directory then cached("", directory = true, side)(library.icon("folder", false, true, side))
    else
      val dot = name.lastIndexOf('.')
      val extension = if dot > 0 && dot < name.length - 1 then name.substring(dot + 1).toLowerCase(Locale.ROOT) else ""
      path.filter(file => perFile(extension) && Files.isRegularFile(file)) match
        case Some(file) => attempt(library.icon(file.toAbsolutePath.normalize().toString, true, false, side))
        case None =>
          val sample = if extension.isEmpty then "file" else s"file.$extension"
          cached(extension, directory = false, side)(library.icon(sample, false, false, side))

  private def cached(extension: String, directory: Boolean, size: Int)(load: => Option[IconImage]): Option[IconImage] =
    val key = (extension, directory, size)
    Option(cache.get(key)).getOrElse {
      val icon = attempt(load)
      cache.putIfAbsent(key, icon)
      icon
    }

  private def attempt(load: => Option[IconImage]): Option[IconImage] =
    try load
    catch case NonFatal(_) => None

@Candidate
@Backend(id = "win32", os = Os.Windows, priority = 200, native = true)
@ApplicationScoped
class Win32NativeFileClipboard(library: WindowsLibrary) extends NativeFileClipboard:
  override def probe(): Availability = library.probe()
  override def supported: Boolean = true

  override def read(): Option[(Vector[Path], Boolean)] =
    try library.clipboardRead()
    catch case _: VfsException => None

  override def write(paths: Vector[Path], move: Boolean): Boolean =
    paths.nonEmpty && (try
      library.clipboardWrite(paths, move)
      true
    catch case _: VfsException => false)

/** Taskbar progress through ITaskbarList3. JavaFX has no public API for the native window handle
  * (§17 Nr. 10), so the window is found by its exact title among this process's top-level windows.
  */
@Candidate
@Backend(id = "win32", os = Os.Windows, priority = 200, native = true)
@ApplicationScoped
class Win32WindowIntegration(library: WindowsLibrary) extends WindowIntegration:
  private val scale = 1_000_000

  override def probe(): Availability = library.probe()
  override def supported: Boolean = true

  override def setProgress(windowTitle: String, state: TaskbarState, done: Long, total: Long): Unit =
    val code = state match
      case TaskbarState.None          => 0
      case TaskbarState.Indeterminate => 1
      case TaskbarState.Normal        => 2
      case TaskbarState.Paused        => 3
      case TaskbarState.Error         => 4
    val (completed, all) =
      if total <= 0L then (0, 0)
      else ((done.max(0L).min(total).toDouble / total * scale).toInt, scale)
    if windowTitle.nonEmpty then library.taskbarProgress(windowTitle, code, completed, all)

/** Generic credentials of the Windows Credential Manager under "JCommander:<key>". */
@Candidate
@Backend(id = "win32", os = Os.Windows, priority = 200, native = true)
@ApplicationScoped
class Win32SecretStore(library: WindowsLibrary) extends SecretStore:
  override def probe(): Availability = library.probe()
  override def supported: Boolean = true

  override def load(key: String): Option[Array[Char]] = library.secretLoad(target(key))
  override def store(key: String, secret: Array[Char]): Unit = library.secretStore(target(key), secret)
  override def remove(key: String): Unit = library.secretRemove(target(key))

  private def target(key: String): String = s"JCommander:$key"

/** ConPTY for the embedded terminal; Windows Terminal (or a console window) outside (§11). */
@Candidate
@Backend(id = "win32", os = Os.Windows, priority = 200, native = true)
@ApplicationScoped
class Win32TerminalService(library: WindowsLibrary) extends TerminalService:
  override def probe(): Availability = library.probe()
  override def supported: Boolean = true

  override def openExternal(directory: Path): Unit =
    val folder = directory.toAbsolutePath.normalize()
    val started = windowsTerminal().exists { terminal =>
      try
        quiet(new ProcessBuilder(terminal.toString, "-d", folder.toString)).start()
        true
      catch case NonFatal(_) => false
    }
    if !started then quiet(new ProcessBuilder("conhost.exe", shell.toString).directory(folder.toFile)).start()

  override def openPty(directory: Path, columns: Int, rows: Int): Option[Pty] =
    try Some(library.openPty(s"\"$shell\"", directory, columns, rows))
    catch
      case unsupported: VfsException if unsupported.error.isInstanceOf[VfsError.Unsupported] =>
        None // Windows before 10 1809 has no ConPTY

  /** %COMSPEC%, else cmd.exe of the system directory. */
  private def shell: Path =
    Option(System.getenv("COMSPEC")).map(_.trim).filter(_.nonEmpty).map(Paths.get(_)).filter(Files.isRegularFile(_))
      .getOrElse {
        val root = Option(System.getenv("SystemRoot")).filter(_.nonEmpty).getOrElse("C:\\Windows")
        Paths.get(root, "System32", "cmd.exe")
      }

  /** wt.exe is an app execution alias (a reparse point), so it is looked up without following links. */
  private def windowsTerminal(): Option[Path] =
    val aliases = Option(System.getenv("LOCALAPPDATA")).map(Paths.get(_, "Microsoft", "WindowsApps"))
    val onPath = Option(System.getenv("PATH")).toSeq.flatMap(_.split(java.io.File.pathSeparatorChar))
      .map(_.trim).filter(_.nonEmpty).flatMap(entry => try Some(Paths.get(entry)) catch case NonFatal(_) => None)
    (aliases.toSeq ++ onPath).map(_.resolve("wt.exe")).find(Files.exists(_, LinkOption.NOFOLLOW_LINKS))

  private def quiet(builder: ProcessBuilder): ProcessBuilder =
    builder.redirectOutput(Redirect.DISCARD).redirectError(Redirect.DISCARD)
