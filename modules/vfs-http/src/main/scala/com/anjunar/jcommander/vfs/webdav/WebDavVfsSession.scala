package com.anjunar.jcommander.vfs.webdav

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.{Files, Path, StandardOpenOption}
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.vfs.http.{HttpReadChannel, HttpSupport}

/** A mounted WebDAV folder (§4.2, RFC 4918). Paths are below the profile's folder on the server. Uploads are written
  * to a temporary file first and sent with their length: servers behind PHP (Nextcloud, ownCloud) lose chunked bodies.
  */
private[webdav] final class WebDavVfsSession(client: WebDavClient, spool: Path) extends VfsSession:

  override val capabilities: Set[VfsCapability] =
    Set(VfsCapability.Write, VfsCapability.Rename, VfsCapability.RandomAccess)

  private def name(path: VfsPath): String = if path.isEmpty then "/" else path.toString

  private def entryOf(path: VfsPath, resource: DavResource): Entry =
    val entryName = path.name.getOrElse("/")
    Entry(
      name = entryName,
      kind = if resource.collection then EntryKind.Directory else EntryKind.File,
      size = resource.size,
      modified = resource.modified,
      attributes = EntryAttributes(hidden = entryName.startsWith("."))
    )

  private def resource(path: VfsPath)(using Cancel): DavResource =
    client.find(path).getOrElse(throw VfsException(VfsError.NotFound(name(path))))

  // --- reading ---

  override def stat(path: VfsPath)(using Cancel): Entry = entryOf(path, resource(path))

  override def list(dir: VfsPath)(using Cancel): Iterator[Seq[Entry]] = listing(dir)

  private def listing(dir: VfsPath)(using Cancel): Listing =
    val answer = client.request("PROPFIND", client.uri(dir, collection = true), Seq("Depth" -> "1"), Multistatus.PropfindBody, name(dir))
    answer.statusCode match
      case 207 | 200 => new Listing(dir, new Multistatus(answer.body))
      case status =>
        HttpSupport.drain(answer.body)
        throw client.error(status, name(dir), "PROPFIND")

  /** The children of a PROPFIND (depth 1) in batches; the folder itself is left out, a file is "not a directory". */
  private final class Listing(dir: VfsPath, reader: Multistatus)(using cancel: Cancel) extends Iterator[Seq[Entry]]:
    private val self    = client.segmentsOf(dir)
    private var pending = Vector.empty[Entry]
    private var first   = true
    private var ended   = false

    // The first answer is read now: a file or a broken answer fails the listing, not its first batch.
    fill()

    private def isSelf(resource: DavResource, index: Boolean): Boolean =
      resource.segments == self || (index && resource.collection && resource.segments.lastOption == self.lastOption &&
        resource.segments.length <= self.length)

    private def fill(): Unit =
      val batch = Vector.newBuilder[Entry]
      var count = 0
      try
        while !ended && count < client.settings.listBatchSize do
          cancel.check()
          reader.next() match
            case None => ended = true
            case Some(resource) =>
              val wasFirst = first
              first = false
              if isSelf(resource, wasFirst) then
                if !resource.collection then throw VfsException(VfsError.NotDirectory(name(dir)))
              else
                resource.segments.lastOption.foreach { child =>
                  batch += entryOf(dir / child, resource)
                  count += 1
                }
        pending = batch.result()
        if ended then reader.close()
      catch
        case NonFatal(e) =>
          ended = true
          reader.close()
          throw e match
            case v: VfsException => v
            case other if cancel.isCancelled => VfsException(VfsError.Cancelled, other)
            case other => VfsException(VfsError.IoFailure(s"${name(dir)}: ${HttpSupport.message(other)}"), other)

    override def hasNext: Boolean =
      while pending.isEmpty && !ended do fill()
      pending.nonEmpty

    override def next(): Seq[Entry] =
      if !hasNext then throw new NoSuchElementException("End of directory listing")
      val out = pending
      pending = Vector.empty
      out

    def close(): Unit =
      ended = true
      reader.close()

  override def read(path: VfsPath)(using Cancel): ReadChannel =
    if path.isEmpty then throw VfsException(VfsError.NotFound("/"))
    val answer = client.request("GET", client.uri(path, collection = false), name = name(path), timeout = true)
    answer.statusCode match
      case 200 => new HttpReadChannel(answer.body, name(path))
      case 405 =>
        HttpSupport.drain(answer.body)
        throw VfsException(VfsError.NotFound(name(path)))
      case status =>
        HttpSupport.drain(answer.body)
        throw client.error(status, name(path), "GET")

  override def openRandom(path: VfsPath)(using Cancel): Option[RandomReadChannel] =
    val found = resource(path)
    if found.collection then throw VfsException(VfsError.NotFound(name(path)))
    Some(new RangeChannel(path, found.size.getOrElse(0L)))

  /** Positioned reads over `Range` requests; a stream is kept while the reads go on where the last one ended. A server
    * without ranges sends the whole file: it is skipped up to the position.
    */
  private final class RangeChannel(path: VfsPath, override val size: Long) extends RandomReadChannel:
    private var in: InputStream | Null = null
    private var at                     = -1L
    private var closed                 = false
    private val buffer                 = new Array[Byte](64 * 1024)

    private def drop(): Unit =
      HttpSupport.closeQuietly(in)
      in = null
      at = -1L

    private def open(position: Long)(using Cancel): Unit =
      drop()
      val answer =
        client.request("GET", client.uri(path, collection = false), Seq("Range" -> s"bytes=$position-"), name = name(path))
      answer.statusCode match
        case 206 =>
          in = answer.body
          at = position
        case 200 =>
          val stream  = answer.body
          var skipped = 0L
          while skipped < position do
            val n = stream.skip(position - skipped)
            if n <= 0 then
              if stream.read() < 0 then skipped = position else skipped += 1
            else skipped += n
          in = stream
          at = position
        case 416 =>
          HttpSupport.drain(answer.body)
          at = position
        case status =>
          HttpSupport.drain(answer.body)
          throw client.error(status, name(path), "GET")

    override def read(position: Long, dst: ByteBuffer)(using cancel: Cancel): Int = synchronized {
      cancel.check()
      if closed then throw VfsException(VfsError.IoFailure("channel closed"))
      if position >= size then -1
      else if dst.remaining() == 0 then 0
      else
        if in == null || at != position then open(position)
        val stream = in
        if stream == null then -1
        else
          val hook = HttpSupport.onCancel(() => HttpSupport.closeQuietly(stream))
          try
            val wanted = math.min(dst.remaining().toLong, math.min(buffer.length.toLong, size - position)).toInt
            val n      = stream.read(buffer, 0, wanted)
            if n > 0 then
              dst.put(buffer, 0, n)
              at += n
            else drop()
            n
          catch
            case NonFatal(e) =>
              drop()
              if cancel.isCancelled then throw VfsException(VfsError.Cancelled, e)
              else throw VfsException(VfsError.ConnectionLost(s"${name(path)}: ${HttpSupport.message(e)}"), e)
          finally hook.close()
    }

    override def close(): Unit = synchronized {
      if !closed then
        closed = true
        drop()
    }

  // --- writing ---

  override def write(path: VfsPath, mode: WriteMode)(using Cancel): WriteChannel =
    if path.isEmpty then throw VfsException(VfsError.InvalidName("/"))
    val existing = client.find(path)
    existing.foreach { found =>
      if found.collection || mode == WriteMode.CreateNew then throw VfsException(VfsError.AlreadyExists(name(path)))
    }
    Files.createDirectories(spool)
    val temporary = Files.createTempFile(spool, "webdav-", ".part")
    try
      if mode == WriteMode.Append && existing.isDefined then
        val answer = client.request("GET", client.uri(path, collection = false), name = name(path))
        if answer.statusCode != 200 then
          HttpSupport.drain(answer.body)
          throw client.error(answer.statusCode, name(path), "GET")
        val in = answer.body
        try Files.copy(in, temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        finally HttpSupport.closeQuietly(in)
      new UploadChannel(path, temporary)
    catch
      case NonFatal(e) =>
        Files.deleteIfExists(temporary)
        throw e

  /** Collects the bytes in a temporary file; `close()` sends it with one PUT (not when the copy was cancelled). */
  private final class UploadChannel(path: VfsPath, temporary: Path)(using cancel: Cancel) extends WriteChannel:
    private val channel = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.APPEND)
    private var closed  = false

    override def write(src: ByteBuffer)(using Cancel): Int = synchronized {
      summon[Cancel].check()
      if closed then throw VfsException(VfsError.IoFailure("channel closed"))
      channel.write(src)
    }

    override def close(): Unit = synchronized {
      if !closed then
        closed = true
        try
          channel.close()
          if !cancel.isCancelled then
            val answer = client.request("PUT", client.uri(path, collection = false),
              Seq("Content-Type" -> "application/octet-stream"), temporary, name(path), timeout = false)
            HttpSupport.drain(answer.body)
            answer.statusCode match
              case 200 | 201 | 204 => ()
              case 405             => throw VfsException(VfsError.AlreadyExists(name(path)))
              case status          => throw client.error(status, name(path), "PUT", path.parent.map(name))
        finally Files.deleteIfExists(temporary)
    }

  override def createDirectory(path: VfsPath)(using Cancel): Unit =
    if path.isEmpty then throw VfsException(VfsError.AlreadyExists("/"))
    val answer = client.request("MKCOL", client.uri(path, collection = true), name = name(path))
    HttpSupport.drain(answer.body)
    answer.statusCode match
      case 200 | 201 | 204 => ()
      case 301 | 302 | 405 => throw VfsException(VfsError.AlreadyExists(name(path)))
      case status          => throw client.error(status, name(path), "MKCOL", path.parent.map(name))

  override def rename(from: VfsPath, to: VfsPath)(using Cancel): Unit =
    if from.isEmpty || to.isEmpty then throw VfsException(VfsError.InvalidName("/"))
    if from != to then
      val source   = resource(from)
      val caseOnly = client.sameIgnoringCase(from, to)
      if !caseOnly && client.find(to).isDefined then throw VfsException(VfsError.AlreadyExists(name(to)))
      move(from, to, source.collection, replace = caseOnly)

  private def move(from: VfsPath, to: VfsPath, collection: Boolean, replace: Boolean)(using Cancel): Unit =
    val destination = client.uri(to, collection).toASCIIString
    val answer = client.request("MOVE", client.uri(from, collection),
      Seq("Destination" -> destination, "Overwrite" -> (if replace then "T" else "F")), name = name(from))
    HttpSupport.drain(answer.body)
    answer.statusCode match
      case 200 | 201 | 204 => ()
      case 412             => throw VfsException(VfsError.AlreadyExists(name(to)))
      case 409             => throw VfsException(VfsError.NotFound(to.parent.map(name).getOrElse("/")))
      case status          => throw client.error(status, name(from), "MOVE")

  /** The staged copy replaces the target in one MOVE (`Overwrite: T`), as a local rename would. */
  override def commitCopy(from: VfsPath, to: VfsPath, replace: Boolean)(using Cancel): Unit =
    if !replace && client.find(to).isDefined then throw VfsException(VfsError.AlreadyExists(name(to)))
    move(from, to, collection = false, replace = replace)

  override def delete(path: VfsPath)(using Cancel): Unit =
    if path.isEmpty then throw VfsException(VfsError.AccessDenied("/"))
    val found = resource(path)
    if found.collection then
      // DELETE of a collection takes everything in it (RFC 4918 §9.6.1): only an empty folder goes.
      val children = listing(path)
      val any      = try children.hasNext finally children.close()
      if any then throw VfsException(VfsError.DirectoryNotEmpty(name(path)))
    val answer = client.request("DELETE", client.uri(path, found.collection), name = name(path))
    HttpSupport.drain(answer.body)
    answer.statusCode match
      case 200 | 202 | 204 => ()
      case status          => throw client.error(status, name(path), "DELETE")

  override def localPath(path: VfsPath): Option[Path] = None

  override def close(): Unit = client.close()
