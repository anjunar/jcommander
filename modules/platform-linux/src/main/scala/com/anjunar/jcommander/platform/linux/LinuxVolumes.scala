package com.anjunar.jcommander.platform.linux

import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.{Location, VolumeKind}
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** One line of the mount table (`/proc/self/mounts`). */
final case class Mount(device: String, mountPoint: String, fsType: String)

object MountTable:
  private val network = Set("nfs", "nfs4", "cifs", "smb3", "smbfs", "9p", "afs", "ceph", "glusterfs", "davfs", "fuse.sshfs", "fuse.rclone", "fuse.s3fs")
  private val optical = Set("iso9660", "udf")
  private val hiddenPrefixes = Seq("/proc", "/sys", "/dev", "/run", "/snap", "/boot", "/var/lib/docker", "/var/snap", "/tmp")
  private val removablePrefixes = Seq("/media/", "/run/media/", "/mnt/")

  /** Parses the table; the kernel writes space, tab, newline and backslash as octal escapes. */
  def parse(text: String): Vector[Mount] =
    text.linesIterator.map(_.trim).filter(_.nonEmpty).flatMap { line =>
      line.split(' ') match
        case Array(device, mountPoint, fsType, _*) => Some(Mount(unescape(device), unescape(mountPoint), fsType))
        case _                                       => None
    }.toVector

  def unescape(field: String): String =
    val out = new StringBuilder
    var i = 0
    while i < field.length do
      val octal = field(i) == '\\' && i + 4 <= field.length &&
        field.substring(i + 1, i + 4).forall(c => c >= '0' && c <= '7')
      if octal then
        out += Integer.parseInt(field.substring(i + 1, i + 4), 8).toChar
        i += 4
      else
        out += field(i)
        i += 1
    out.toString

  /** The mounts a user browses: block devices and network shares, without system areas. */
  def userVisible(mounts: Seq[Mount]): Vector[Mount] =
    mounts.iterator.filter { mount =>
      val point = mount.mountPoint
      val real = mount.device.startsWith("/dev/") || network.contains(mount.fsType)
      val visible = point == "/" || removablePrefixes.exists(point.startsWith) ||
        !hiddenPrefixes.exists(prefix => point == prefix || point.startsWith(prefix + "/"))
      real && visible && !mount.fsType.startsWith("fuse.portal") && mount.fsType != "squashfs"
    }.toVector.distinctBy(_.mountPoint)

  def kindOf(mount: Mount): VolumeKind =
    if network.contains(mount.fsType) then VolumeKind.Network
    else if optical.contains(mount.fsType) then VolumeKind.Optical
    else if removablePrefixes.exists(mount.mountPoint.startsWith) then VolumeKind.Removable
    else VolumeKind.Fixed

  def labelOf(mount: Mount): String =
    if mount.mountPoint == "/" then "" else mount.mountPoint.substring(mount.mountPoint.lastIndexOf('/') + 1)

/** Roots from the mount table: system disk, further disks, USB sticks under `/media` and
  * `/run/media`, optical discs and network shares (§5.2 "Mount-Tabelle").
  */
@Candidate
@Backend(id = "mounts", os = Os.Linux, priority = 150, native = true)
@ApplicationScoped
class LinuxVolumeService extends VolumeService:
  private val table = Paths.get("/proc/self/mounts")

  override def probe(): Availability =
    if Files.isReadable(table) then Availability.Available else Availability.Unavailable("no /proc/self/mounts")

  override def roots(): Seq[VolumeInfo] =
    val home = VolumeInfo(Location.fromLocalPath(Paths.get(System.getProperty("user.home", "/")).toAbsolutePath.normalize()), "", VolumeKind.Home)
    val mounts = MountTable.userVisible(MountTable.parse(Files.readString(table)))
      .sortBy(mount => (mount.mountPoint != "/", mount.mountPoint))
    val volumes = mounts.map { mount =>
      val path = Paths.get(mount.mountPoint)
      val (total, free) =
        try
          val store = Files.getFileStore(path)
          (Some(store.getTotalSpace), Some(store.getUsableSpace))
        catch case NonFatal(_) => (None, None)
      VolumeInfo(Location.fromLocalPath(path), MountTable.labelOf(mount), MountTable.kindOf(mount), total, free)
    }
    (home +: volumes).distinctBy(_.location)
