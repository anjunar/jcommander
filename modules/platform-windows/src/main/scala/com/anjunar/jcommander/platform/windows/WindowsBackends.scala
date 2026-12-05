package com.anjunar.jcommander.platform.windows

import java.nio.file.{Path, Paths}

import com.anjunar.jcommander.domain.{Cancel, Location, VolumeKind}
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

@Candidate
@Backend(id = "win32", os = Os.Windows, priority = 200, native = true)
@ApplicationScoped
class Win32VolumeService(library: WindowsLibrary) extends VolumeService:
  override def probe(): Availability = library.probe()

  override def roots(): Seq[VolumeInfo] =
    val path = Paths.get(System.getProperty("user.home", ".")).toAbsolutePath.normalize()
    val home = VolumeInfo(Location.fromLocalPath(path), "", VolumeKind.Home)
    (home +: library.volumes()).distinctBy(_.location)

@Candidate
@Backend(id = "win32", os = Os.Windows, priority = 200, native = true)
@ApplicationScoped
class Win32DirectoryWatcher(library: WindowsLibrary) extends DirectoryWatcher:
  override def probe(): Availability = library.probe()

  override def watch(directory: Location)(onChange: () => Unit)(using Cancel): Unit =
    Location.toLocalPath(directory).foreach(path => library.watch(path)(onChange))

@Candidate
@Backend(id = "win32", os = Os.Windows, priority = 200, native = true)
@ApplicationScoped
class Win32LocalTransfer(library: WindowsLibrary) extends LocalFileTransfer:
  override def probe(): Availability = library.probe()
  override def accelerated: Boolean = true

  override def copyToNew(source: Path, staged: Path, reportBytes: Long => Unit, control: OperationControl): Long =
    library.copyToNew(source, staged, reportBytes, control)

  override def moveOnDevice(source: Path, target: Path): Boolean = library.moveOnDevice(source, target)

  override def discardCopy(staged: Path): Unit = library.discardCopy(staged)
