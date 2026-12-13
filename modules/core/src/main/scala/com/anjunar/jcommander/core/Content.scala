package com.anjunar.jcommander.core

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.state.StateStore
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.ReadOnlyProperty
import com.anjunar.scalaee.reflection.annotation.reflect

/** What viewers, the editor and the quick view read (§4.5): a name, a size and positioned reads.
  * Thread-safe; `close()` releases the session or removes the temporary copy (§12.6).
  */
trait ContentSource extends AutoCloseable:
  def location: Location
  def name: String = location.name
  def size: Long
  def read(position: Long, dst: ByteBuffer)(using Cancel): Int

  /** The real file when there is one (images, native viewers). */
  def localPath: Option[Path]

  def readBytes(position: Long, length: Int)(using Cancel): Array[Byte] =
    val buffer = ByteBuffer.allocate(math.max(0, length))
    var pos    = position
    var eof    = false
    while buffer.hasRemaining && !eof do
      summon[Cancel].check()
      val n = read(pos, buffer)
      if n < 0 then eof = true else pos += n
    java.util.Arrays.copyOf(buffer.array(), buffer.position())

  def head(length: Int = 4096)(using Cancel): Array[Byte] = readBytes(0, length)

  def readAll(maxBytes: Long)(using Cancel): Array[Byte] =
    if size > maxBytes then throw VfsException(VfsError.Unsupported(s"files above $maxBytes bytes"))
    readBytes(0, size.toInt)

  def readText(maxBytes: Long)(using Cancel): String =
    ContentText.decode(readAll(maxBytes))

object ContentText:
  /** UTF-8 (BOM stripped), UTF-16 with BOM; malformed bytes are replaced. */
  def decode(bytes: Array[Byte]): String =
    if bytes.length >= 3 && bytes(0) == 0xEF.toByte && bytes(1) == 0xBB.toByte && bytes(2) == 0xBF.toByte then
      new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8)
    else if bytes.length >= 2 && bytes(0) == 0xFF.toByte && bytes(1) == 0xFE.toByte then
      new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE)
    else if bytes.length >= 2 && bytes(0) == 0xFE.toByte && bytes(1) == 0xFF.toByte then
      new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE)
    else new String(bytes, StandardCharsets.UTF_8)

  /** Heuristic: NUL bytes or many control characters in the first block mean binary. */
  def looksBinary(head: Array[Byte]): Boolean =
    if head.isEmpty then false
    else
      val sample  = head.take(4096)
      val control = sample.count(b => (b >= 0 && b < 9) || (b > 13 && b < 32))
      sample.contains(0.toByte) || control * 10 > sample.length

/** Opens content sources and writes content back through the VFS (§4.5). */
@reflect
trait ContentService:
  def open(location: Location, onCopied: Long => Unit = _ => ())(using Cancel): ContentSource
  def save(location: Location, bytes: Array[Byte])(using Cancel): Unit

@ApplicationScoped
class DefaultContentService(mounts: MountManager, directories: AppDirectories, changes: VfsChangeBus) extends ContentService:

  override def open(location: Location, onCopied: Long => Unit)(using Cancel): ContentSource =
    val lease = mounts.lease(location.root)
    try
      val session = lease.session
      val entry   = session.stat(location.path)
      if entry.kind == EntryKind.Directory then throw VfsException(VfsError.NotDirectory(location.displayString))
      session.localPath(location.path).filter(Files.isRegularFile(_)) match
        case Some(local) =>
          lease.close()
          ContentSources.ofFile(location, local, None)
        case None =>
          session.openRandom(location.path) match
            case Some(channel) => ContentSources.ofChannel(location, channel, lease)
            case None =>
              try
                val copy = LocalCopies.copy(session, location, directories.cacheDirectory, onCopied)
                ContentSources.ofFile(location, copy.path, Some(copy))
              finally lease.close()
    catch
      case NonFatal(error) =>
        lease.close()
        throw error

  override def save(location: Location, bytes: Array[Byte])(using Cancel): Unit =
    mounts.withSession(location.root) { session =>
      val out = session.write(location.path, WriteMode.Overwrite)
      try out.writeAll(bytes)
      finally out.close()
      session.sync()
    }
    location.parent.foreach(parent => changes.publish(VfsChanged(parent, ChangeKind.Modified)))

private object ContentSources:
  def ofFile(at: Location, path: Path, temporary: Option[LocalFile]): ContentSource =
    val channel = FileChannel.open(path, StandardOpenOption.READ)
    new ContentSource:
      override val location: Location = at
      override def size: Long = channel.size()
      override def localPath: Option[Path] = Some(path)
      override def read(position: Long, dst: ByteBuffer)(using Cancel): Int =
        summon[Cancel].check()
        channel.read(dst, position)
      override def close(): Unit =
        try channel.close()
        finally temporary.foreach(_.close())

  def ofChannel(at: Location, channel: RandomReadChannel, lease: SessionLease): ContentSource =
    new ContentSource:
      override val location: Location = at
      override def size: Long = channel.size
      override def localPath: Option[Path] = None
      override def read(position: Long, dst: ByteBuffer)(using Cancel): Int = channel.read(position, dst)
      override def close(): Unit =
        try channel.close()
        finally lease.close()

/** Opens viewer and editor windows (§10); implemented by `jcommander-viewer`. */
@reflect
trait ViewerLauncher:
  /** `siblings` are the files of the origin panel in display order, for paging through images. */
  def view(location: Location, siblings: Seq[Location]): Unit
  def edit(location: Location): Unit

/** Views that list items in display order (for paging in the viewer). */
@reflect
trait ListsItems:
  def items: Seq[Item]

@Singleton
class ViewerCommands(launcher: ViewerLauncher) extends CommandSet:
  override def applicable(id: String, workspace: Workspace): Option[ReadOnlyProperty[Boolean]] =
    Option.when(id == "file.view" || id == "file.edit")(Applicable.fileAtCursor(workspace))

  @Command("file.view")
  def view(selection: HasSelection, workspace: Workspace): Unit =
    selection.cursor.get.filter(item => !item.isParentLink && !item.isDirectory).foreach { item =>
      val siblings = workspace.activeView.get
        .flatMap(_.capability[ListsItems])
        .map(_.items.filter(i => !i.isParentLink && !i.isDirectory).map(_.location))
        .getOrElse(Seq(item.location))
      launcher.view(item.location, siblings)
    }

  @Command("file.edit")
  def edit(selection: HasSelection): Unit =
    selection.cursor.get.filter(item => !item.isParentLink && !item.isDirectory).foreach(item => launcher.edit(item.location))
