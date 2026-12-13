package com.anjunar.jcommander.platform.portable

import java.awt.Desktop
import java.nio.file.{FileSystems, Files, Path, Paths}
import java.util.Locale
import scala.jdk.CollectionConverters.*

import com.anjunar.jcommander.domain.{Location, VfsError, VfsException, VolumeKind}
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** Portable JVM implementation of [[VolumeService]] (`File.listRoots` & `FileStore`, §5.2). */
@Candidate
@Backend(id = "portable", os = Os.Any, priority = 100, native = false)
@ApplicationScoped
class PortableVolumeService extends VolumeService:

  override def roots(): Seq[VolumeInfo] =
    val homePath = Paths.get(System.getProperty("user.home", ".")).toAbsolutePath.normalize()
    val homeVol  = VolumeInfo(Location.fromLocalPath(homePath), "", VolumeKind.Home)

    val fsRoots = FileSystems.getDefault.getRootDirectories.asScala.toVector.flatMap { rootPath =>
      val loc = Location.fromLocalPath(rootPath)
      val (totalOpt, freeOpt, labelStr) =
        try
          val store = Files.getFileStore(rootPath)
          (Some(store.getTotalSpace), Some(store.getUsableSpace), Option(store.name()).getOrElse(""))
        catch
          case _: Throwable => (None, None, "")
      Some(VolumeInfo(loc, labelStr, VolumeKind.Fixed, totalOpt, freeOpt))
    }
    (homeVol +: fsRoots).distinctBy(_.location)

/** Portable JVM implementation of [[ShellService]] (§5.2). */
@Candidate
@Backend(id = "portable", os = Os.Any, priority = 100, native = false)
@ApplicationScoped
class PortableShellService extends ShellService:

  override def supported: Boolean = true

  override def openDefault(path: Path): Unit =
    if NativeImage.awtAvailable && Desktop.isDesktopSupported && Desktop.getDesktop.isSupported(Desktop.Action.OPEN) then
      Desktop.getDesktop.open(path.toFile)
    else
      val os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
      val cmd =
        if os.startsWith("windows") then Seq("cmd.exe", "/c", "start", "", path.toString)
        else if os.startsWith("mac") then Seq("open", path.toString)
        else Seq("xdg-open", path.toString)
      new ProcessBuilder(cmd*).start()

  override def showProperties(path: Path): Boolean = false

/** Portable JVM implementation of [[TerminalService]] launching an external OS terminal (§5.2, §11). */
@Candidate
@Backend(id = "portable", os = Os.Any, priority = 100, native = false)
@ApplicationScoped
class PortableTerminalService extends TerminalService:

  override def supported: Boolean = true

  override def openExternal(directory: Path): Unit =
    val os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
    if os.startsWith("windows") then
      new ProcessBuilder("conhost.exe", "cmd.exe").directory(directory.toFile).start()
    else if os.startsWith("mac") then
      new ProcessBuilder("open", "-a", "Terminal", directory.toString).start()
    else
      new ProcessBuilder("x-terminal-emulator").directory(directory.toFile).start()

  override def openPty(directory: Path, columns: Int, rows: Int): Option[Pty] =
    Some(PipePty.start(directory))

/** Portable JVM implementation of [[TrashService]] (`Desktop.moveToTrash`, §5.2). */
@Candidate
@Backend(id = "portable", os = Os.Any, priority = 100, native = false)
@ApplicationScoped
class PortableTrashService extends TrashService:

  override def supported: Boolean =
    NativeImage.awtAvailable && Desktop.isDesktopSupported && Desktop.getDesktop.isSupported(Desktop.Action.MOVE_TO_TRASH)

  override def moveToTrash(path: Path): Unit =
    if !supported || !Desktop.getDesktop.moveToTrash(path.toFile) then
      throw VfsException(VfsError.Unsupported("trash"))

@Candidate
@Backend(id = "nio", os = Os.Any, priority = 100, native = false)
@ApplicationScoped
class PortableLocalTransfer extends LocalFileTransfer:
  override def accelerated: Boolean = false
