package com.anjunar.jcommander.vfs.archive

import java.nio.file.Path
import java.time.Instant
import scala.collection.mutable

import com.anjunar.jcommander.domain.{Cancel, EntryAttributes, EntryKind}

/** Central name validation of the archive provider (Zip-Slip protection, §12.6). Every stored name
  * passes through here before it reaches the index; backends never decide what is safe.
  */
object ArchivePaths:

  /** Splits a stored entry name into safe segments, or `None` when the entry must be skipped:
    * absolute paths, UNC paths, drive letters, `..` (also with Windows' trailing dots/spaces), NUL
    * and other control characters. Backslashes count as separators. `.` and empty segments are
    * dropped. A name that is only the root (`./`) yields `None` as well.
    */
  def safeSegments(raw: String): Option[Vector[String]] =
    if raw == null || raw.isEmpty then None
    else
      val unified = raw.replace('\\', '/')
      if unified.startsWith("/") then None
      else if unified.exists(c => c < 0x20 || c == 0x7f) then None
      else
        val parts = unified.split('/').iterator.filter(s => s.nonEmpty && s != ".").toVector
        if parts.isEmpty then None
        else if hasDrive(parts.head) then None
        else if parts.exists(isTraversal) then None
        else Some(parts)

  /** Whether a single name (from `createDirectory`, `write`, `rename`) is acceptable. */
  def validName(name: String): Boolean =
    name != null && name.nonEmpty && name != "." && !name.contains('/') && !name.contains('\\') &&
      !name.exists(c => c < 0x20 || c == 0x7f) && !isTraversal(name) && !hasDrive(name)

  /** `..`, and on Windows anything that collapses to it or to nothing (`...`, `.. `, `  `). */
  private def isTraversal(segment: String): Boolean =
    segment == ".." || (segment.forall(c => c == '.' || c == ' ') && segment != ".")

  /** `C:`, `C:foo` – drive-absolute or drive-relative on Windows. */
  private def hasDrive(segment: String): Boolean =
    segment.length >= 2 && segment.charAt(1) == ':' && segment.charAt(0).isLetter

/** Content of a file node: an entry of the opened archive or a buffered (spooled) new file. */
private[archive] enum NodeContent:
  case Original(item: ArchiveItem)
  case Spooled(file: Path)

private[archive] sealed trait Node:
  var modified: Option[Instant]

private[archive] final class DirNode(var modified: Option[Instant], var hidden: Boolean = false) extends Node:
  val children: mutable.LinkedHashMap[String, Node] = mutable.LinkedHashMap.empty

private[archive] final class FileNode(
    var modified: Option[Instant],
    var size: Long,
    var content: NodeContent,
    val kind: EntryKind,
    val linkTarget: Option[String],
    val attributes: EntryAttributes
) extends Node

/** Builds the in-memory tree of an archive once per session. */
private[archive] object ArchiveIndex:

  final case class Result(root: DirNode, skipped: Int)

  def build(items: Iterator[ArchiveItem])(using Cancel): Result =
    val root      = new DirNode(None)
    var skipped   = 0
    val hardLinks = mutable.ArrayBuffer.empty[(Vector[String], ArchiveItem)]

    while items.hasNext do
      summon[Cancel].check()
      val item = items.next()
      ArchivePaths.safeSegments(item.name) match
        case None =>
          // `./` or `/` alone is just the root directory record, not an attack
          if !isRootOnly(item.name) then skipped += 1
        case Some(segments) =>
          val directory = item.kind == EntryKind.Directory || item.name.endsWith("/") || item.name.endsWith("\\")
          if directory then
            if !putDirectory(root, segments, item.modified, item.hidden) then skipped += 1
          else if item.hardLink then hardLinks += (segments -> item)
          else if !putFile(root, segments, fileNode(item, NodeContent.Original(item), item.size.getOrElse(0L), item.kind)) then
            skipped += 1

    // Hard links share the data of the entry they name; resolve after all entries are known.
    hardLinks.foreach { (segments, link) =>
      val resolved = link.linkTarget.flatMap(ArchivePaths.safeSegments).flatMap(t => lookup(root, t)) match
        case Some(target: FileNode) if target.kind == EntryKind.File =>
          putFile(root, segments, fileNode(link, target.content, target.size, EntryKind.File, keepLink = false))
        case _ => false
      if !resolved then skipped += 1
    }
    Result(root, skipped)

  private def isRootOnly(name: String): Boolean =
    name != null && name.nonEmpty && name.replace('\\', '/').forall(c => c == '/' || c == '.') &&
      !name.contains("..")

  private def fileNode(item: ArchiveItem, content: NodeContent, size: Long, kind: EntryKind, keepLink: Boolean = true): FileNode =
    new FileNode(
      item.modified,
      size,
      content,
      if kind == EntryKind.Symlink then EntryKind.Symlink else EntryKind.File,
      if keepLink && kind == EntryKind.Symlink then item.linkTarget else None,
      attributes(item)
    )

  def attributes(item: ArchiveItem): EntryAttributes =
    EntryAttributes(
      hidden = item.hidden,
      readOnly = item.readOnly,
      posixPermissions = item.unixMode.map(posixString)
    )

  def posixString(mode: Int): String =
    val flags = "rwxrwxrwx"
    val b     = new StringBuilder(9)
    var i     = 0
    while i < 9 do
      b.append(if (mode & (1 << (8 - i))) != 0 then flags.charAt(i) else '-')
      i += 1
    b.toString

  /** Walks `segments` creating implied directories; `false` when a file blocks the way. */
  private def ensureDirectories(root: DirNode, segments: Seq[String]): Option[DirNode] =
    var cur: DirNode = root
    val it           = segments.iterator
    var ok           = true
    while ok && it.hasNext do
      val seg = it.next()
      cur.children.get(seg) match
        case Some(d: DirNode) => cur = d
        case Some(_)          => ok = false
        case None =>
          val created = new DirNode(None)
          cur.children.put(seg, created)
          cur = created
    if ok then Some(cur) else None

  private def putDirectory(root: DirNode, segments: Vector[String], modified: Option[Instant], hidden: Boolean): Boolean =
    ensureDirectories(root, segments) match
      case Some(dir) =>
        if modified.isDefined then dir.modified = modified
        if hidden then dir.hidden = true
        true
      case None => false

  private def putFile(root: DirNode, segments: Vector[String], node: FileNode): Boolean =
    ensureDirectories(root, segments.dropRight(1)) match
      case Some(parent) =>
        parent.children.get(segments.last) match
          case Some(_: DirNode) => false
          case _ =>
            // Duplicate names: the later entry wins, as with most extractors.
            parent.children.put(segments.last, node)
            true
      case None => false

  def lookup(root: DirNode, segments: Seq[String]): Option[Node] =
    var cur: Option[Node] = Some(root)
    val it                = segments.iterator
    while cur.isDefined && it.hasNext do
      val seg = it.next()
      cur = cur match
        case Some(d: DirNode) => d.children.get(seg)
        case _                => None
    cur
