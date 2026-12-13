package com.anjunar.jcommander.vfs.smb

import java.nio.ByteBuffer
import java.nio.file.Path
import java.util.Locale
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*

/** A mounted SMB server (§4.2): the first segment of a path is the share, the rest the path in it. The root shows the
  * share of the profile (listing all shares would need the RPC of the server service); others open by their path
  * (`smb://profile/Other`). A broken connection is opened again once per operation.
  */
private[smb] final class SmbVfsSession(server: SmbServer, knownShares: Vector[String]) extends VfsSession:

  override val capabilities: Set[VfsCapability] =
    Set(VfsCapability.Write, VfsCapability.Rename, VfsCapability.RandomAccess)

  private def name(path: VfsPath): String = if path.isEmpty then "/" else path.toString

  private def inShare(path: VfsPath): String = path.segments.drop(1).mkString("\\")

  private def error(failure: SmbFailure, path: VfsPath): VfsException =
    val target = name(path)
    val e = failure.status match
      case SmbStatus.NotFound     => VfsError.NotFound(target)
      case SmbStatus.AccessDenied => VfsError.AccessDenied(target)
      case SmbStatus.Exists       => VfsError.AlreadyExists(target)
      case SmbStatus.NotEmpty     => VfsError.DirectoryNotEmpty(target)
      case SmbStatus.NotDirectory => VfsError.NotDirectory(target)
      case SmbStatus.InUse        => VfsError.InUse(target)
      case SmbStatus.NoSpace      => VfsError.NoSpace(target)
      case SmbStatus.InvalidName  => VfsError.InvalidName(target)
      case SmbStatus.LogonFailure => VfsError.AuthFailed("password rejected")
      case SmbStatus.Connection   => VfsError.ConnectionLost(failure.getMessage)
      case SmbStatus.Other        => VfsError.IoFailure(failure.getMessage)
    VfsException(e, failure)

  /** Runs `body` on the share of `path`; a broken connection is opened again and `body` run once more. */
  private def onShare[A](path: VfsPath)(body: SmbShare => A)(using cancel: Cancel): A =
    cancel.check()
    val shareName = path.segments.headOption.getOrElse(throw VfsException(VfsError.NotFound("/")))
    def attempt(): A = body(server.share(shareName))
    try attempt()
    catch
      case f: SmbFailure if f.status == SmbStatus.Connection =>
        cancel.check()
        server.reset()
        try attempt()
        catch case again: SmbFailure => throw error(again, path)
      case f: SmbFailure => throw error(f, path)

  private def entryOf(info: SmbInfo, entryName: String): Entry =
    Entry(
      name = entryName,
      kind = if info.directory then EntryKind.Directory else EntryKind.File,
      size = if info.directory then None else Some(info.size),
      modified = info.modified,
      attributes = EntryAttributes(hidden = info.hidden, readOnly = info.readOnly, system = info.system, archive = info.archive)
    )

  private def infoOf(path: VfsPath)(using Cancel): SmbInfo = onShare(path)(_.info(inShare(path)))

  private def existing(path: VfsPath)(using Cancel): Option[SmbInfo] =
    try Some(infoOf(path))
    catch case e: VfsException if e.error.isInstanceOf[VfsError.NotFound] => None

  // --- reading ---

  override def stat(path: VfsPath)(using Cancel): Entry =
    if path.isEmpty then Entry("/", EntryKind.Directory, None, None)
    else
      val info = infoOf(path)
      if path.segments.length == 1 then entryOf(info.copy(directory = true), path.segments.head)
      else entryOf(info, path.name.get)

  override def list(dir: VfsPath)(using Cancel): Iterator[Seq[Entry]] =
    if dir.isEmpty then Iterator.single(knownShares.map(share => Entry(share, EntryKind.Directory, None, None)))
    else
      val infos = onShare(dir) { share =>
        val inside = inShare(dir)
        if inside.nonEmpty && !share.info(inside).directory then throw new SmbFailure(SmbStatus.NotDirectory, name(dir))
        share.list(inside)
      }
      infos.map(info => entryOf(info, info.name)).grouped(256)

  override def read(path: VfsPath)(using Cancel): ReadChannel =
    if path.segments.length < 2 then throw VfsException(VfsError.NotFound(name(path)))
    val file = onShare(path)(_.open(inShare(path), SmbOpen.Read))
    new ReadChannel:
      private var position = 0L
      private val buffer   = new Array[Byte](64 * 1024)
      private var closed   = false
      override def read(dst: ByteBuffer)(using cancel: Cancel): Int = synchronized {
        cancel.check()
        if closed then throw VfsException(VfsError.IoFailure("channel closed"))
        if dst.remaining() == 0 then 0
        else
          val n =
            try file.read(position, buffer, 0, math.min(dst.remaining(), buffer.length))
            catch case f: SmbFailure => throw error(f, path)
          if n > 0 then
            dst.put(buffer, 0, n)
            position += n
          n
      }
      override def close(): Unit = synchronized {
        if !closed then
          closed = true
          try file.close()
          catch case NonFatal(_) => ()
      }

  override def openRandom(path: VfsPath)(using Cancel): Option[RandomReadChannel] =
    if path.segments.length < 2 then throw VfsException(VfsError.NotFound(name(path)))
    val file   = onShare(path)(_.open(inShare(path), SmbOpen.Read))
    val length =
      try file.size
      catch
        case f: SmbFailure =>
          file.close()
          throw error(f, path)
    Some(new RandomReadChannel:
      private var closed = false
      override def size: Long = length
      override def read(position: Long, dst: ByteBuffer)(using cancel: Cancel): Int = synchronized {
        cancel.check()
        if closed then throw VfsException(VfsError.IoFailure("channel closed"))
        if position >= length then -1
        else if dst.remaining() == 0 then 0
        else
          val wanted = math.min(dst.remaining().toLong, math.min(64L * 1024, length - position)).toInt
          val bytes  = new Array[Byte](wanted)
          val n =
            try file.read(position, bytes, 0, wanted)
            catch case f: SmbFailure => throw error(f, path)
          if n > 0 then dst.put(bytes, 0, n)
          n
      }
      override def close(): Unit = synchronized {
        if !closed then
          closed = true
          try file.close()
          catch case NonFatal(_) => ()
      })

  // --- writing ---

  override def write(path: VfsPath, mode: WriteMode)(using Cancel): WriteChannel =
    if path.segments.length < 2 then throw VfsException(VfsError.InvalidName(name(path)))
    val open = mode match
      case WriteMode.CreateNew => SmbOpen.CreateNew
      case WriteMode.Overwrite => SmbOpen.Overwrite
      case WriteMode.Append    => SmbOpen.Append
    val file  = onShare(path)(_.open(inShare(path), open))
    val start =
      if mode != WriteMode.Append then 0L
      else
        try file.size
        catch
          case f: SmbFailure =>
            file.close()
            throw error(f, path)
    new WriteChannel:
      private var position = start
      private val buffer   = new Array[Byte](64 * 1024)
      private var closed   = false
      override def write(src: ByteBuffer)(using cancel: Cancel): Int = synchronized {
        cancel.check()
        if closed then throw VfsException(VfsError.IoFailure("channel closed"))
        val n = math.min(src.remaining(), buffer.length)
        src.get(buffer, 0, n)
        try file.write(position, buffer, 0, n)
        catch case f: SmbFailure => throw error(f, path)
        position += n
        n
      }
      override def close(): Unit = synchronized {
        if !closed then
          closed = true
          try file.close()
          catch case f: SmbFailure => throw error(f, path)
      }

  override def createDirectory(path: VfsPath)(using Cancel): Unit =
    if path.segments.length < 2 then throw VfsException(VfsError.AlreadyExists(name(path)))
    onShare(path)(_.mkdir(inShare(path)))

  override def preserveCopyMetadata(path: VfsPath, source: Entry)(using Cancel): Unit =
    source.modified.foreach { time =>
      try onShare(path)(_.setModified(inShare(path), time))
      catch case NonFatal(_) => () // a server that keeps its own time still has the file
    }

  private def sameShare(from: VfsPath, to: VfsPath): Boolean =
    from.segments.length >= 2 && to.segments.length >= 2 && from.segments.head == to.segments.head

  override def rename(from: VfsPath, to: VfsPath)(using Cancel): Unit =
    if !sameShare(from, to) then throw VfsException(VfsError.Unsupported(s"rename ${name(from)} → ${name(to)}"))
    if from != to then
      infoOf(from)
      val caseOnly = from.toString.toLowerCase(Locale.ROOT) == to.toString.toLowerCase(Locale.ROOT)
      if !caseOnly && existing(to).isDefined then throw VfsException(VfsError.AlreadyExists(name(to)))
      onShare(from)(_.rename(inShare(from), inShare(to), replace = false))

  override def commitCopy(from: VfsPath, to: VfsPath, replace: Boolean)(using Cancel): Unit =
    if !sameShare(from, to) then throw VfsException(VfsError.Unsupported(s"rename ${name(from)} → ${name(to)}"))
    onShare(from)(_.rename(inShare(from), inShare(to), replace))

  /** Moves stay on the server only within one share. */
  override def tryMove(from: VfsPath, to: VfsPath)(using Cancel): Boolean =
    if !sameShare(from, to) then false
    else
      rename(from, to)
      true

  override def delete(path: VfsPath)(using Cancel): Unit =
    if path.segments.length < 2 then throw VfsException(VfsError.AccessDenied(name(path)))
    val info = infoOf(path)
    onShare(path) { share =>
      if info.directory then share.deleteDirectory(inShare(path)) else share.deleteFile(inShare(path))
    }

  override def localPath(path: VfsPath): Option[Path] = None

  override def close(): Unit =
    try server.close()
    catch case NonFatal(_) => ()
