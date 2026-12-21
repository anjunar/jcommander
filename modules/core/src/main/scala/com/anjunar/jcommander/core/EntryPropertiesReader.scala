package com.anjunar.jcommander.core

import java.nio.file.{Files, LinkOption, Path}
import java.nio.file.attribute.{BasicFileAttributes, PosixFileAttributes, PosixFilePermissions}
import java.text.NumberFormat
import java.time.{Instant, ZoneId}
import java.time.format.{DateTimeFormatter, FormatStyle}
import java.util.Locale
import scala.util.Using
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.EntryProperties

/** Reads what JCommander's own properties dialog shows (§5.2): the entry as listed, and for a local
  * file what the file system knows beyond that: creation and access time, owner, group, POSIX
  * permissions, the content type and how much a folder holds.
  */
object EntryPropertiesReader:
  private val Permissions = "^[r-][w-][x-][r-][w-][x-][r-][w-][x-]$".r

  def read(item: Item, local: Option[Path], locale: Locale): EntryProperties =
    val entry = item.entry
    def literal(text: String): Message = Message.of("text.literal", "text" -> text)
    def date(at: Instant): Message = literal(formatDate(at, locale))
    val attributes = local.flatMap(path => attempt(Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)))
    val posix = local.flatMap(path => attempt(Files.readAttributes(path, classOf[PosixFileAttributes], LinkOption.NOFOLLOW_LINKS)))
    val kind =
      if entry.kind == EntryKind.Symlink then Message.of("info.type.link")
      else if entry.isDirectory then Message.of("info.type.folder")
      else if entry.extension.isEmpty then Message.of("info.type.file")
      else Message.of("info.type.fileOf", "extension" -> entry.extension.toUpperCase(Locale.ROOT))
    val contents =
      if !entry.isDirectory then None
      else local.flatMap(path => attempt(Using.resource(Files.list(path)) { children =>
        var files = 0L
        var folders = 0L
        children.forEach(child => if Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) then folders += 1 else files += 1)
        Message.of("info.contents", "files" -> files, "folders" -> folders)
      }))
    val contentType =
      if entry.isDirectory then None
      else local.flatMap(path => attempt(Option(Files.probeContentType(path))).flatten)
    val permissions = posix.map(p => PosixFilePermissions.toString(p.permissions()))
      .orElse(entry.attributes.posixPermissions)
    val modified = attributes.map(_.lastModifiedTime.toInstant).orElse(entry.modified)
    val created = attributes.map(_.creationTime.toInstant).filterNot(at => modified.contains(at) || at.toEpochMilli == 0L)
    val accessed = attributes.map(_.lastAccessTime.toInstant).filterNot(at => modified.contains(at))
    val facts = Vector.newBuilder[(String, Message)]
    facts += "name" -> literal(entry.name)
    facts += "folder" -> literal(item.location.parent.fold("–")(_.displayString))
    facts += "type" -> kind
    contentType.foreach(value => facts += "contentType" -> literal(value))
    entry.linkTarget.foreach(target => facts += "link" -> literal(target))
    if !entry.isDirectory then entry.size.foreach(bytes => facts += "size" -> literal(bytesText(bytes, locale)))
    contents.foreach(value => facts += "contents" -> value)
    modified.foreach(at => facts += "modified" -> date(at))
    created.foreach(at => facts += "created" -> date(at))
    accessed.foreach(at => facts += "accessed" -> date(at))
    posix.foreach { p =>
      attempt(p.owner().getName).foreach(owner => facts += "owner" -> literal(owner))
      attempt(p.group().getName).foreach(group => facts += "group" -> literal(group))
    }
    val flags = entry.attributes.flagsString(entry.kind)
    if flags.nonEmpty && posix.isEmpty then facts += "attributes" -> literal(flags)
    permissions.foreach(value => facts += "permissions" -> literal(s"$value (${octal(value)})"))
    // Permissions are changed only where they are real: on a local POSIX file, not through a link.
    val editable = permissions.filter(_ => posix.isDefined && entry.kind != EntryKind.Symlink)
    EntryProperties(entry.name, facts.result(), editable)

  /** `rwxr-x---` as `750`. */
  def octal(permissions: String): String =
    permissions.grouped(3).map { triple =>
      (if triple(0) == 'r' then 4 else 0) + (if triple(1) == 'w' then 2 else 0) + (if triple(2) == 'x' then 1 else 0)
    }.mkString

  def setPermissions(path: Path, permissions: String): Unit =
    if !Permissions.matches(permissions) then throw VfsException(VfsError.InvalidName(permissions))
    try Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions))
    catch
      case _: java.nio.file.AccessDeniedException => throw VfsException(VfsError.AccessDenied(path.toString))
      case _: java.nio.file.NoSuchFileException   => throw VfsException(VfsError.NotFound(path.toString))
      case _: UnsupportedOperationException       => throw VfsException(VfsError.Unsupported("permissions"))
      case error: java.io.IOException             => throw VfsException(VfsError.IoFailure(String.valueOf(error.getMessage)))

  private def formatDate(at: Instant, locale: Locale): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(locale).withZone(ZoneId.systemDefault()).format(at)

  private val units = Vector("B", "KB", "MB", "GB", "TB", "PB")

  /** `1.5 MB (1,572,864 B)`; small sizes only in bytes. */
  def bytesText(bytes: Long, locale: Locale): String =
    val exact = NumberFormat.getIntegerInstance(locale).format(bytes)
    if bytes < 1024 then s"$exact B"
    else
      var unit = units.length - 1
      while unit > 0 && bytes < math.pow(1024.0, unit) do unit -= 1
      val format = NumberFormat.getNumberInstance(locale)
      format.setMaximumFractionDigits(1)
      s"${format.format(bytes / math.pow(1024.0, unit))} ${units(unit)} ($exact B)"

  private def attempt[A](body: => A): Option[A] =
    try Option(body)
    catch case NonFatal(_) => None
