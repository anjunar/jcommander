package com.anjunar.jcommander.platform.linux

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{FileAlreadyExistsException, Files, LinkOption, Path, Paths, StandardOpenOption}
import java.time.{Instant, LocalDateTime, ZoneId}
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.{VfsError, VfsException}
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** The trash of the freedesktop.org specification (version 1.0), as GNOME, KDE and Xfce use it.
  *
  * A file on the home volume goes to `$XDG_DATA_HOME/Trash`. A file on another volume goes to the
  * trash at the top of that volume: `$topdir/.Trash/$uid` when the administrator prepared a shared,
  * sticky `.Trash`, else `$topdir/.Trash-$uid`. Moving never crosses a volume.
  *
  * @param homeTrash the home trash (`…/Trash`)
  * @param uid       the user id, needed only for trashes at the top of other volumes
  */
final class FreedesktopTrash(homeTrash: Path, uid: () => Option[Int], now: () => LocalDateTime = () => LocalDateTime.now()):

  /** Moves `path` into the trash and returns where it went. */
  def trash(path: Path): Path =
    val source = path.toAbsolutePath.normalize()
    if !Files.exists(source, LinkOption.NOFOLLOW_LINKS) then throw VfsException(VfsError.NotFound(source.toString))
    val parent = Option(source.getParent).getOrElse(throw VfsException(VfsError.Unsupported("trash a root")))
    val (trashDir, topDir) =
      if FreedesktopTrash.sameVolume(parent, homeTrashVolume) then (homeTrash, None)
      else
        val top = FreedesktopTrash.topOf(parent)
        (volumeTrash(top), Some(top))
    val files = trashDir.resolve("files")
    val info  = trashDir.resolve("info")
    Files.createDirectories(files)
    Files.createDirectories(info)
    // The info file is the reservation of the name (created exclusively), then the entry moves.
    val recorded = topDir.fold(source.toString)(top => top.relativize(source).toString)
    val (name, infoFile) = reserve(info, source.getFileName.toString, recorded)
    try Files.move(source, files.resolve(name))
    catch
      case NonFatal(error) =>
        Files.deleteIfExists(infoFile)
        throw error
    files.resolve(name)

  /** Puts the newest entry of `original` the trash holds back in its place, when it went there at `since`
    * or later (the trash records whole seconds); `false` without one. Something standing at `original` stays.
    */
  def restore(original: Path, since: LocalDateTime): Boolean =
    val target = original.toAbsolutePath.normalize()
    val earliest = since.truncatedTo(ChronoUnit.SECONDS).minusSeconds(1)
    val found = trashesFor(target).flatMap { (trashDir, top) =>
      val info = trashDir.resolve("info")
      val listed =
        try Using.resource(Files.list(info))(_.iterator.asScala.toVector)
        catch case NonFatal(_) => Vector.empty
      listed.filter(_.getFileName.toString.endsWith(".trashinfo")).flatMap { file =>
        FreedesktopTrash.readInfo(file).collect {
          case (recorded, date) if !date.isBefore(earliest) && top.fold(Paths.get(recorded))(_.resolve(recorded)).normalize() == target =>
            (date, file, trashDir.resolve("files").resolve(file.getFileName.toString.stripSuffix(".trashinfo")))
        }
      }
    }
    found.filter((_, _, entry) => Files.exists(entry, LinkOption.NOFOLLOW_LINKS)).maxByOption(_._1) match
      case None => false
      case Some((_, infoFile, entry)) =>
        if Files.exists(target, LinkOption.NOFOLLOW_LINKS) then throw VfsException(VfsError.AlreadyExists(target.toString))
        Option(target.getParent).foreach(Files.createDirectories(_))
        Files.move(entry, target)
        Files.deleteIfExists(infoFile)
        true

  /** The trashes an entry of `target` may have gone to, with the top of their volume when they record relative paths. */
  private def trashesFor(target: Path): Vector[(Path, Option[Path])] =
    val existing = Iterator.iterate(target.getParent)(_.getParent).takeWhile(_ != null).find(Files.exists(_))
    existing match
      case Some(folder) if !FreedesktopTrash.sameVolume(folder, homeTrashVolume) =>
        val top = FreedesktopTrash.topOf(folder)
        val volume = uid().toVector.flatMap(id => Vector(top.resolve(".Trash").resolve(id.toString), top.resolve(s".Trash-$id")))
        volume.map(_ -> Some(top)) :+ (homeTrash -> None)
      case _ => Vector(homeTrash -> None)

  private def homeTrashVolume: Path =
    // The home trash may not exist yet: its nearest existing ancestor decides the volume.
    Iterator.iterate(homeTrash)(_.getParent).takeWhile(_ != null).find(Files.exists(_)).getOrElse(homeTrash)

  private def volumeTrash(top: Path): Path =
    val id = uid().getOrElse(throw VfsException(VfsError.Unsupported("trash on this volume")))
    val shared = top.resolve(".Trash")
    if FreedesktopTrash.isSharedTrash(shared) then shared.resolve(id.toString)
    else top.resolve(s".Trash-$id")

  private def reserve(info: Path, original: String, recorded: String): (String, Path) =
    val date = now().truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
    val content = s"[Trash Info]\nPath=${FreedesktopTrash.encodePath(recorded)}\nDeletionDate=$date\n"
    Iterator.from(1).map(n => FreedesktopTrash.candidate(original, n)).map { name =>
      val file = info.resolve(s"$name.trashinfo")
      try
        Files.write(file, content.getBytes(UTF_8), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        Some(name -> file)
      catch case _: FileAlreadyExistsException => None
    }.collectFirst { case Some(reserved) => reserved }.get

object FreedesktopTrash:
  /** `name`, then `name.2`, `name.3` … before the extension: `report.2.pdf`. */
  def candidate(name: String, n: Int): String =
    if n == 1 then name
    else
      val dot = name.lastIndexOf('.')
      if dot > 0 then s"${name.substring(0, dot)}.$n${name.substring(dot)}" else s"$name.$n"

  /** Percent-encoding of the `Path=` key: everything but unreserved characters and `/`. */
  def encodePath(path: String): String =
    val unreserved = (('A' to 'Z') ++ ('a' to 'z') ++ ('0' to '9') ++ "-_.~/").toSet
    path.getBytes(UTF_8).iterator.map { byte =>
      val c = (byte & 0xff).toChar
      if byte >= 0 && unreserved.contains(c) then c.toString else f"%%${byte & 0xff}%02X"
    }.mkString

  /** The other way of [[encodePath]]. */
  def decodePath(encoded: String): String =
    val bytes = new java.io.ByteArrayOutputStream
    var i = 0
    while i < encoded.length do
      val escaped = encoded.charAt(i) == '%' &&
        i + 3 <= encoded.length && encoded.substring(i + 1, i + 3).forall(Character.digit(_, 16) >= 0)
      if escaped then
        bytes.write(Integer.parseInt(encoded.substring(i + 1, i + 3), 16))
        i += 3
      else
        val code = encoded.codePointAt(i)
        bytes.writeBytes(new String(Character.toChars(code)).getBytes(UTF_8))
        i += Character.charCount(code)
    new String(bytes.toByteArray, UTF_8)

  /** `Path=` (decoded) and `DeletionDate=` of a `.trashinfo` file; `None` when it lacks either. */
  def readInfo(file: Path): Option[(String, LocalDateTime)] =
    try
      val lines = Files.readAllLines(file, UTF_8).asScala.map(_.trim)
      def key(name: String) = lines.collectFirst { case line if line.startsWith(name + "=") => line.substring(name.length + 1) }
      for
        path <- key("Path")
        date <- key("DeletionDate").flatMap(value => scala.util.Try(LocalDateTime.parse(value)).toOption)
      yield decodePath(path) -> date
    catch case NonFatal(_) => None

  def sameVolume(a: Path, b: Path): Boolean =
    try Files.getFileStore(a) == Files.getFileStore(b)
    catch case NonFatal(_) => false

  /** The mount point of `path`: the last ancestor on the same volume. */
  def topOf(path: Path): Path =
    val store = Files.getFileStore(path)
    var top = path
    while top.getParent != null && (try Files.getFileStore(top.getParent) == store catch case NonFatal(_) => false) do
      top = top.getParent
    top

  /** `$topdir/.Trash` counts only as a real, sticky directory and never as a link. */
  def isSharedTrash(dir: Path): Boolean =
    Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) && {
      try (Files.getAttribute(dir, "unix:mode", LinkOption.NOFOLLOW_LINKS).asInstanceOf[Int] & 0x200) != 0
      catch case NonFatal(_) => false
    }

  /** The home trash of the current user. */
  def defaultHome: Path =
    val dataHome = Option(System.getenv("XDG_DATA_HOME")).filter(_.startsWith("/"))
      .map(Paths.get(_))
      .getOrElse(Paths.get(System.getProperty("user.home"), ".local", "share"))
    dataHome.resolve("Trash")

  def currentUid: Option[Int] =
    try Some(Files.getAttribute(Paths.get(System.getProperty("user.home")), "unix:uid").asInstanceOf[Int])
    catch case NonFatal(_) => None

@Candidate
@Backend(id = "freedesktop", os = Os.Linux, priority = 150, native = true)
@ApplicationScoped
class FreedesktopTrashService extends TrashService:
  private lazy val trash = new FreedesktopTrash(FreedesktopTrash.defaultHome, () => FreedesktopTrash.currentUid)

  override def probe(): Availability =
    if System.getProperty("user.home") == null then Availability.Unavailable("no home folder")
    else Availability.Available

  override def supported: Boolean = true

  override def moveToTrash(path: Path): Unit =
    try trash.trash(path)
    catch
      case e: VfsException             => throw e
      case e: java.nio.file.AccessDeniedException => throw VfsException(VfsError.AccessDenied(e.getFile))
      case NonFatal(e)                 => throw VfsException(VfsError.IoFailure(String.valueOf(e.getMessage)))

  override def restorable: Boolean = true

  override def restore(original: Path, since: Instant): Boolean =
    try trash.restore(original, LocalDateTime.ofInstant(since, ZoneId.systemDefault()))
    catch
      case e: VfsException             => throw e
      case e: java.nio.file.AccessDeniedException => throw VfsException(VfsError.AccessDenied(e.getFile))
      case NonFatal(e)                 => throw VfsException(VfsError.IoFailure(String.valueOf(e.getMessage)))
