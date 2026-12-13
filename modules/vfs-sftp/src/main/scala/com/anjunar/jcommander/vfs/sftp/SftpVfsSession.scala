package com.anjunar.jcommander.vfs.sftp

import java.io.{InputStream, OutputStream}
import java.nio.ByteBuffer
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.mutable
import scala.util.control.NonFatal

import com.jcraft.jsch.{ChannelSftp, SftpATTRS, SftpException}

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*

import SftpSupport.*

/** A mounted SFTP server (§4.2): blocking, thread-safe through the channel pool of its
  * [[SftpConnection]]. Paths are absolute on the server; `home` gives the start folder.
  */
private[sftp] final class SftpVfsSession(connection: SftpConnection, settings: SftpSettings) extends VfsSession:

  override val capabilities: Set[VfsCapability] =
    Set(VfsCapability.Write, VfsCapability.Rename, VfsCapability.RandomAccess)

  // --- channel helpers ---

  /** Runs `body` on a leased channel and keeps the lease on success (streams). A dropped connection
    * is reconnected and `body` retried once while `retryable` allows it; otherwise the failure
    * becomes `ConnectionLost`.
    */
  private def acquire[A](target: String, retryable: () => Boolean = () => true)(body: ChannelSftp => A)(using
      Cancel
  ): (connection.Lease, A) =
    var attempt = 0
    var out: Option[(connection.Lease, A)] = None
    while out.isEmpty do
      summon[Cancel].check()
      val lease = connection.lease()
      val hook  = onCancel(() => lease.channel.disconnect())
      try
        val value = body(lease.channel)
        out = Some(lease -> value)
      catch
        case NonFatal(e) =>
          val alive = lease.alive
          // A status reply leaves the channel usable; anything else leaves it in doubt.
          val clean = alive && (e.isInstanceOf[VfsException] || e.isInstanceOf[SftpException])
          connection.release(lease, broken = !clean)
          if summon[Cancel].isCancelled then throw VfsException(VfsError.Cancelled, e)
          else if !alive then
            connection.invalidate(lease.generation)
            if attempt == 0 && retryable() then attempt += 1
            else throw VfsException(VfsError.ConnectionLost(message(e)), e)
          else throw mapError(target, e)
      finally hook.close()
    out.get

  private def withChannel[A](target: String)(body: ChannelSftp => A)(using Cancel): A =
    val (lease, value) = acquire(target)(body)
    connection.release(lease, broken = false)
    value

  private def exists(ch: ChannelSftp, path: VfsPath): Boolean =
    try
      ch.lstat(quoted(path))
      true
    catch case _: SftpException => false

  private def lstatOrNotFound(ch: ChannelSftp, path: VfsPath): SftpATTRS =
    try ch.lstat(quoted(path))
    catch
      case e: SftpException if e.id == FxNoSuchFile || e.id == FxNoSuchPath =>
        throw VfsException(VfsError.NotFound(remote(path)), e)

  // --- SPI ---

  override def home(using Cancel): Option[VfsPath] =
    withChannel(".") { ch =>
      val defaultHome = ch.getHome
      val start = connection.endpoint.directory.map(_.trim).filter(_.nonEmpty) match
        case Some(dir) =>
          try
            val resolved = ch.realpath(dir)
            if ch.stat(quoted(VfsPath.of(resolved))).isDir then resolved else defaultHome
          catch case _: SftpException => defaultHome
        case None => defaultHome
      Some(VfsPath.of(start))
    }

  override def list(dir: VfsPath)(using Cancel): Iterator[Seq[Entry]] =
    summon[Cancel].check()
    val attrs = withChannel(remote(dir)) { ch =>
      try ch.stat(quoted(dir))
      catch
        case e: SftpException if e.id == FxNoSuchFile || e.id == FxNoSuchPath =>
          throw VfsException(VfsError.NotFound(remote(dir)), e)
    }
    if !attrs.isDir then throw VfsException(VfsError.NotDirectory(remote(dir)))
    new BatchIterator(dir)

  private enum Chunk:
    case Batch(entries: Vector[ChannelSftp.LsEntry])
    case Done
    case Failed(error: VfsException)

  /** Streams a directory: a virtual thread runs `ls` and hands over raw batches; the consumer turns
    * them into entries (resolving symlinks on another channel) so the first batch shows quickly.
    */
  private final class BatchIterator(dir: VfsPath)(using cancel: Cancel) extends Iterator[Seq[Entry]]:
    private val queue    = new LinkedBlockingQueue[Chunk]()
    private val abandon  = new AtomicBoolean(false)
    private var pending  = Option.empty[Seq[Entry]]
    private var finished = false

    Thread.ofVirtual().name("sftp-list").start { () =>
      var emitted = false
      try
        withChannelRetry(remote(dir), () => !emitted) { ch =>
          var buffer = Vector.newBuilder[ChannelSftp.LsEntry]
          var count  = 0
          val selector: ChannelSftp.LsEntrySelector = entry =>
            if abandon.get() || cancel.isCancelled then ChannelSftp.LsEntrySelector.BREAK
            else
              if !isSelfOrParent(entry.getFilename) then
                buffer += entry
                count += 1
                if count >= settings.listBatchSize then
                  queue.put(Chunk.Batch(buffer.result()))
                  emitted = true
                  buffer = Vector.newBuilder
                  count = 0
              ChannelSftp.LsEntrySelector.CONTINUE
          ch.ls(quoted(dir), selector)
          if count > 0 then queue.put(Chunk.Batch(buffer.result()))
        }
        queue.put(if cancel.isCancelled then Chunk.Failed(VfsException(VfsError.Cancelled)) else Chunk.Done)
      catch
        case v: VfsException => queue.put(Chunk.Failed(v))
        case NonFatal(e)     => queue.put(Chunk.Failed(mapError(remote(dir), e)))
    }

    private def withChannelRetry(target: String, retryable: () => Boolean)(body: ChannelSftp => Unit): Unit =
      val (lease, _) = acquire(target, retryable)(body)
      connection.release(lease, broken = false)

    private def fetch(): Unit =
      while pending.isEmpty && !finished do
        if cancel.isCancelled then
          abandon.set(true)
          finished = true
          throw VfsException(VfsError.Cancelled)
        queue.poll(100, TimeUnit.MILLISECONDS) match
          case null => ()
          case Chunk.Batch(raw) =>
            val entries = convert(raw)
            if entries.nonEmpty then pending = Some(entries)
          case Chunk.Done =>
            finished = true
          case Chunk.Failed(error) =>
            finished = true
            abandon.set(true)
            throw error

    private def convert(raw: Vector[ChannelSftp.LsEntry]): Seq[Entry] =
      val links = raw.filter(_.getAttrs.isLink)
      val resolved: Map[String, Entry] =
        if links.isEmpty then Map.empty
        else
          withChannel(remote(dir)) { ch =>
            links.map(e => e.getFilename -> describe(ch, dir / e.getFilename, e.getFilename, e.getAttrs)).toMap
          }
      raw.map(e => resolved.getOrElse(e.getFilename, toEntry(e.getFilename, e.getAttrs, None, None)))

    override def hasNext: Boolean =
      fetch()
      pending.isDefined

    override def next(): Seq[Entry] =
      if !hasNext then throw new NoSuchElementException("End of directory listing")
      val out = pending.get
      pending = None
      out

  override def stat(path: VfsPath)(using Cancel): Entry =
    summon[Cancel].check()
    withChannel(remote(path)) { ch =>
      describe(ch, path, nameOf(path), lstatOrNotFound(ch, path))
    }

  override def read(path: VfsPath)(using Cancel): ReadChannel =
    summon[Cancel].check()
    val size = regularFileSize(path)
    new SftpReadChannel(path, size)

  /** Size of a readable file (links followed); directories are "not found" like the local provider. */
  private def regularFileSize(path: VfsPath)(using Cancel): Long =
    val attrs = withChannel(remote(path)) { ch =>
      try ch.stat(quoted(path))
      catch
        case e: SftpException if e.id == FxNoSuchFile || e.id == FxNoSuchPath =>
          throw VfsException(VfsError.NotFound(remote(path)), e)
    }
    if attrs.isDir then throw VfsException(VfsError.NotFound(remote(path)))
    attrs.getSize

  /** Sequential read stream; after a dropped connection it reopens once at the current offset. */
  private final class SftpReadChannel(path: VfsPath, size: Long) extends ReadChannel:
    private var lease: connection.Lease | Null = null
    private var in: InputStream | Null         = null
    private var position                       = 0L
    private var reopened                       = false
    private var closed                         = false
    private val buffer                         = new Array[Byte](32 * 1024)

    private def open()(using Cancel): Unit =
      val at       = position
      val (l, stream) = acquire(remote(path))(ch => ch.get(quoted(path), null, at))
      lease = l
      in = stream

    private def drop(broken: Boolean): Unit =
      val s = in
      val l = lease
      in = null
      lease = null
      if s != null then
        try s.close()
        catch case NonFatal(_) => ()
      if l != null then connection.release(l, broken)

    override def read(dst: ByteBuffer)(using Cancel): Int = synchronized {
      summon[Cancel].check()
      if closed then throw VfsException(VfsError.IoFailure("channel closed"))
      if dst.remaining() == 0 then 0
      else
        if in == null then open()
        val wanted = math.min(dst.remaining(), buffer.length)
        val l      = lease.nn
        val hook   = onCancel(() => l.channel.disconnect())
        val n =
          try in.nn.read(buffer, 0, wanted)
          catch
            case NonFatal(e) =>
              drop(broken = true)
              if summon[Cancel].isCancelled then throw VfsException(VfsError.Cancelled, e)
              else if !l.alive && !reopened then
                reopened = true
                connection.invalidate(l.generation)
                open()
                try in.nn.read(buffer, 0, wanted)
                catch
                  case NonFatal(again) =>
                    drop(broken = true)
                    throw VfsException(VfsError.ConnectionLost(message(again)), again)
              else if !l.alive then throw VfsException(VfsError.ConnectionLost(message(e)), e)
              else throw mapError(remote(path), e)
          finally hook.close()
        if n > 0 then
          dst.put(buffer, 0, n)
          position += n
        n
    }

    override def close(): Unit = synchronized {
      if !closed then
        closed = true
        drop(broken = false)
    }

  override def openRandom(path: VfsPath)(using Cancel): Option[RandomReadChannel] =
    summon[Cancel].check()
    Some(new SftpRandomChannel(path, regularFileSize(path)))

  /** Positioned reads over `get(path, offset)` streams; the last stream is kept while reads continue
    * where the previous one ended (typical for viewers paging forward).
    */
  private final class SftpRandomChannel(path: VfsPath, override val size: Long) extends RandomReadChannel:
    private var lease: connection.Lease | Null = null
    private var in: InputStream | Null         = null
    private var streamPosition                 = -1L
    private var closed                         = false
    private val buffer                         = new Array[Byte](64 * 1024)

    private def dropStream(broken: Boolean): Unit =
      val s = in
      val l = lease
      in = null
      lease = null
      streamPosition = -1L
      if s != null then
        try s.close()
        catch case NonFatal(_) => ()
      if l != null then connection.release(l, broken)

    private def readOnce(position: Long, wanted: Int)(using Cancel): Int =
      if in == null || streamPosition != position then
        dropStream(broken = false)
        val (l, stream) = acquire(remote(path))(ch => ch.get(quoted(path), null, position))
        lease = l
        in = stream
        streamPosition = position
      val l    = lease.nn
      val hook = onCancel(() => l.channel.disconnect())
      try
        val n = in.nn.read(buffer, 0, wanted)
        if n < 0 then dropStream(broken = false) else streamPosition += n
        n
      catch
        case NonFatal(e) =>
          val alive = l.alive
          dropStream(broken = true)
          if summon[Cancel].isCancelled then throw VfsException(VfsError.Cancelled, e)
          else if !alive then
            connection.invalidate(l.generation)
            throw VfsException(VfsError.ConnectionLost(message(e)), e)
          else throw mapError(remote(path), e)
      finally hook.close()

    override def read(position: Long, dst: ByteBuffer)(using Cancel): Int = synchronized {
      summon[Cancel].check()
      if closed then throw VfsException(VfsError.IoFailure("channel closed"))
      if position < 0 then throw VfsException(VfsError.IoFailure(s"negative position $position"))
      if position >= size then -1
      else if dst.remaining() == 0 then 0
      else
        val wanted = math.min(dst.remaining().toLong, math.min(buffer.length.toLong, size - position)).toInt
        val n =
          try readOnce(position, wanted)
          catch
            case v: VfsException if v.error.isInstanceOf[VfsError.ConnectionLost] =>
              readOnce(position, wanted) // one transparent reconnect
        if n > 0 then dst.put(buffer, 0, n)
        n
    }

    override def close(): Unit = synchronized {
      if !closed then
        closed = true
        dropStream(broken = false)
    }

  override def write(path: VfsPath, mode: WriteMode)(using Cancel): WriteChannel =
    summon[Cancel].check()
    if path.isEmpty then throw VfsException(VfsError.InvalidName("/"))
    val target = remote(path)
    val jschMode = mode match
      case WriteMode.CreateNew => ChannelSftp.OVERWRITE
      case WriteMode.Overwrite => ChannelSftp.OVERWRITE
      case WriteMode.Append    => ChannelSftp.APPEND
    val (lease, out) = acquire(target) { ch =>
      val existing =
        try Some(ch.lstat(quoted(path)))
        catch case e: SftpException if e.id == FxNoSuchFile || e.id == FxNoSuchPath => None
      existing.foreach { attrs =>
        if attrs.isDir || mode == WriteMode.CreateNew then throw VfsException(VfsError.AlreadyExists(target))
      }
      ch.put(quoted(path), null, jschMode, 0L)
    }
    new SftpWriteChannel(target, lease, out)

  /** Upload stream; errors reported by the server at close are thrown from `close()`. */
  private final class SftpWriteChannel(target: String, lease: connection.Lease, out: OutputStream) extends WriteChannel:
    private var closed   = false
    private var failed   = false
    private var released = false
    private val buffer   = new Array[Byte](32 * 1024)

    private def releaseOnce(broken: Boolean): Unit =
      if !released then
        released = true
        connection.release(lease, broken)

    private def fail(e: Throwable)(using Cancel): Nothing =
      failed = true
      if summon[Cancel].isCancelled then throw VfsException(VfsError.Cancelled, e)
      else if !lease.alive then
        connection.invalidate(lease.generation)
        throw VfsException(VfsError.ConnectionLost(message(e)), e)
      else throw mapError(target, e)

    override def write(src: ByteBuffer)(using Cancel): Int = synchronized {
      summon[Cancel].check()
      if closed then throw VfsException(VfsError.IoFailure("channel closed"))
      val n    = math.min(src.remaining(), buffer.length)
      src.get(buffer, 0, n)
      val hook = onCancel(() => lease.channel.disconnect())
      try out.write(buffer, 0, n)
      catch case NonFatal(e) => fail(e)
      finally hook.close()
      n
    }

    override def close(): Unit = synchronized {
      if !closed then
        closed = true
        try out.close()
        catch
          case NonFatal(e) =>
            val alive = lease.alive
            releaseOnce(broken = true)
            if !failed then
              if alive then throw mapError(target, e)
              else throw VfsException(VfsError.ConnectionLost(message(e)), e)
        releaseOnce(broken = failed)
    }

  override def createDirectory(path: VfsPath)(using Cancel): Unit =
    summon[Cancel].check()
    if path.isEmpty then throw VfsException(VfsError.AlreadyExists("/"))
    val target = remote(path)
    withChannel(target) { ch =>
      try ch.mkdir(target)
      catch
        case e: SftpException if e.id != FxNoSuchFile && e.id != FxNoSuchPath && exists(ch, path) =>
          throw VfsException(VfsError.AlreadyExists(target), e)
    }

  /** A copy keeps the modification time of its source, as on a local disk (to the second). A server
    * that refuses to set it still gets the file: the copy does not fail over its date.
    */
  override def preserveCopyMetadata(path: VfsPath, source: Entry)(using Cancel): Unit =
    source.modified.foreach { time =>
      summon[Cancel].check()
      withChannel(remote(path)) { ch =>
        try ch.setMtime(quoted(path), time.getEpochSecond.toInt)
        catch case _: SftpException => ()
      }
    }

  override def rename(from: VfsPath, to: VfsPath)(using Cancel): Unit =
    summon[Cancel].check()
    if from.isEmpty || to.isEmpty then throw VfsException(VfsError.InvalidName("/"))
    if from != to then
      withChannel(remote(to)) { ch =>
        lstatOrNotFound(ch, from)
        val caseOnly = remote(from).toLowerCase(Locale.ROOT) == remote(to).toLowerCase(Locale.ROOT)
        // posix-rename@openssh.com would replace silently; keep the "existing target" contract.
        if !caseOnly && exists(ch, to) then throw VfsException(VfsError.AlreadyExists(remote(to)))
        ch.rename(quoted(from), quoted(to))
      }

  override def delete(path: VfsPath)(using Cancel): Unit =
    summon[Cancel].check()
    if path.isEmpty then throw VfsException(VfsError.AccessDenied("/"))
    val target = remote(path)
    withChannel(target) { ch =>
      val attrs = lstatOrNotFound(ch, path)
      if attrs.isDir then
        try ch.rmdir(quoted(path))
        catch
          case e: SftpException if e.id == FxDirNotEmpty || (e.id == FxFailure && hasChildren(ch, path)) =>
            throw VfsException(VfsError.DirectoryNotEmpty(target), e)
      else ch.rm(quoted(path))
    }

  private def hasChildren(ch: ChannelSftp, dir: VfsPath): Boolean =
    var found = false
    try
      ch.ls(
        quoted(dir),
        entry =>
          if isSelfOrParent(entry.getFilename) then ChannelSftp.LsEntrySelector.CONTINUE
          else
            found = true
            ChannelSftp.LsEntrySelector.BREAK
      )
    catch case _: SftpException => ()
    found

  override def localPath(path: VfsPath): Option[Path] = None

  override def close(): Unit = connection.close()
