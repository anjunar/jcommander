package com.anjunar.jcommander.core

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import scala.util.Using

import com.anjunar.jcommander.domain.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.ReadOnlyProperty
import com.anjunar.scalaee.reflection.annotation.reflect

/** A file whose hash is computed, with its name relative to the folder the results are named from. */
final case class HashTarget(location: Location, name: String, size: Long)

/** Computes the hashes of "Prüfsummen" over the virtual file system: local files, archive entries
  * and files on servers alike.
  */
@reflect
trait ChecksumService:
  /** The files of `items` in their order, a folder with every file below it (files first, then the
    * subfolders, each by name). Names are relative to `folder`, with `/` between folders.
    */
  def collect(folder: Location, items: Seq[Item])(using Cancel): Vector[HashTarget]

  /** The size of the file at `location`; `None` when there is no file. */
  def find(location: Location)(using Cancel): Option[Long]

  /** The hash of a file in lower-case hex; `read` hears how many bytes were read so far. */
  def hash(location: Location, algorithm: HashAlgorithm)(read: Long => Unit)(using Cancel): String

@ApplicationScoped
class DefaultChecksumService(vfs: Vfs, mounts: MountManager) extends ChecksumService:

  override def collect(folder: Location, items: Seq[Item])(using cancel: Cancel): Vector[HashTarget] =
    val out = Vector.newBuilder[HashTarget]
    // Linked folders inside a folder are left out: they may lead back up and never end.
    def walk(directory: Location, prefix: String): Unit =
      cancel.check()
      val entries = vfs.listAll(directory).sortBy(entry => (entry.name.toLowerCase(Locale.ROOT), entry.name))
      val (folders, files) = entries.partition(_.isDirectory)
      files.foreach(entry => out += HashTarget(directory / entry.name, prefix + entry.name, entry.size.getOrElse(0L)))
      folders.filterNot(_.kind == EntryKind.Symlink).foreach(entry => walk(directory / entry.name, s"$prefix${entry.name}/"))
    items.filterNot(_.isParentLink).foreach { item =>
      val name = ChecksumService.relative(folder, item.location)
      if item.isDirectory then walk(item.location, s"$name/")
      else out += HashTarget(item.location, name, item.entry.size.getOrElse(0L))
    }
    out.result()

  override def find(location: Location)(using Cancel): Option[Long] =
    try
      val entry = vfs.stat(location)
      Option.when(!entry.isDirectory)(entry.size.getOrElse(0L))
    catch case e: VfsException if e.error.isInstanceOf[VfsError.NotFound] => None

  override def hash(location: Location, algorithm: HashAlgorithm)(read: Long => Unit)(using cancel: Cancel): String =
    val digest = MessageDigest.getInstance(algorithm.javaName)
    mounts.withSession(location.root) { session =>
      Using.resource(session.read(location.path)) { channel =>
        val buffer = ByteBuffer.allocate(ChecksumService.BlockSize)
        var total  = 0L
        var eof    = false
        while !eof do
          cancel.check()
          buffer.clear()
          val n = channel.read(buffer)
          if n < 0 then eof = true
          else if n > 0 then
            digest.update(buffer.array(), 0, buffer.position())
            total += buffer.position()
            read(total)
      }
    }
    Checksums.hex(digest.digest())

object ChecksumService:
  final val BlockSize = 1 << 20

  /** The name of `location` relative to `folder`; its own name when it lies elsewhere (search results). */
  def relative(folder: Location, location: Location): String =
    Option
      .when(folder.root == location.root)(folder.path.relativize(location.path))
      .flatten
      .filter(_.nonEmpty)
      .map(_.segments.mkString("/"))
      .getOrElse(location.name)

/** UI port of the checksum dialog. */
@reflect
trait ChecksumDialog:
  /** Hashes the files and folders `items` of the panel showing `folder`. */
  def calculate(folder: Location, items: Seq[Item]): Unit

  /** Checks the files a checksum file lists. */
  def verify(file: Location): Unit

@Singleton
class ChecksumCommands(dialog: ChecksumDialog) extends CommandSet:
  override def applicable(id: String, workspace: Workspace): Option[ReadOnlyProperty[Boolean]] = id match
    case "file.checksum"        => Some(Applicable.entries(workspace))
    case "file.verifyChecksums" => Some(Applicable.fileAtCursor(workspace))
    case _                      => None

  /** Hashes the marked entries, or the one under the cursor; folders with everything in them. */
  @Command("file.checksum")
  def calculate(selection: HasSelection, here: HasLocation, workspace: Workspace): Unit =
    selection.effective.filterNot(_.isParentLink) match
      case Seq()  => workspace.postNotice(Message.of("checksum.nothing"))
      case items  => dialog.calculate(here.location.get, items)

  /** Checks the files the checksum file under the cursor lists (`.sha256`, `.md5`, `SHA256SUMS`, …). */
  @Command("file.verifyChecksums")
  def verify(selection: HasSelection, workspace: Workspace): Unit =
    selection.cursor.get.filter(item => !item.isParentLink && !item.isDirectory) match
      case Some(item) => dialog.verify(item.location)
      case None       => workspace.postNotice(Message.of("checksum.chooseList"))
