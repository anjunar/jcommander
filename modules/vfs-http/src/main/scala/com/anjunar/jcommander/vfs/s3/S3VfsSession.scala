package com.anjunar.jcommander.vfs.s3

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.time.Instant
import java.util.Locale
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.vfs.http.{HttpReadChannel, HttpSupport}

/** An S3 account as a file system (§4.2): the root lists the buckets, below them the keys appear as folders and files
  * along `/`. A folder is a common prefix; an empty one keeps a marker object `name/`, as the S3 consoles create it.
  * There are no renames in S3: a rename copies on the server and deletes, also for every object of a folder.
  */
private[s3] final class S3VfsSession(client: S3Client, startBucket: Option[String]) extends VfsSession:

  override val capabilities: Set[VfsCapability] =
    Set(VfsCapability.Write, VfsCapability.Rename, VfsCapability.RandomAccess)

  private def name(path: VfsPath): String = if path.isEmpty then "/" else path.toString

  /** The bucket and the key of a path (`/bucket/a/b` → `bucket`, `a/b`). */
  private def split(path: VfsPath): (Option[String], String) =
    path.segments.headOption match
      case None         => (None, "")
      case Some(bucket) => (Some(bucket), path.segments.drop(1).mkString("/"))

  private def bucketOf(path: VfsPath): String = path.segments.headOption.getOrElse("")

  /** The folder of the profile, when it names one: a key without permission to list all buckets still works there. */
  override def home(using Cancel): Option[VfsPath] = startBucket.map(bucket => VfsPath(Seq(bucket)))

  // --- objects and prefixes ---

  private final case class Listed(entries: Vector[Entry], marker: Boolean, next: Option[String])

  /** One page of `ListObjectsV2` with `/` as delimiter below `prefix` (`""` or ending in `/`). */
  private def page(bucket: String, prefix: String, token: Option[String], max: Int = 1000)(using Cancel): Listed =
    val query = Seq("list-type" -> "2", "delimiter" -> "/", "max-keys" -> max.toString, "prefix" -> prefix) ++
      token.map("continuation-token" -> _).toSeq
    val answer = client.send("GET", Some(bucket), "", query, target = bucket + "/" + prefix)
    if !answer.ok then throw S3Client.failure(answer, s"/$bucket/$prefix")
    val result  = S3Xml.parse(HttpSupport.drain(answer.body, Int.MaxValue)).getOrElse(S3Xml("ListBucketResult", "", Vector.empty))
    var marker  = false
    val folders = result.all("CommonPrefixes").flatMap(_.textOf("Prefix")).flatMap { p =>
      val child = p.stripPrefix(prefix).stripSuffix("/")
      Option.when(child.nonEmpty && !child.contains('/'))(directory(child, None))
    }
    val files = result.all("Contents").flatMap { item =>
      val key = item.textOf("Key").getOrElse("")
      if key == prefix then
        marker = true
        None
      else
        val child = key.stripPrefix(prefix)
        Option.when(child.nonEmpty && !child.contains('/')) {
          file(child, item.textOf("Size").flatMap(_.toLongOption), item.textOf("LastModified").flatMap(HttpSupport.parseDate(_)))
        }
    }
    val truncated = result.textOf("IsTruncated").exists(_.equalsIgnoreCase("true"))
    Listed(folders ++ files, marker, if truncated then result.textOf("NextContinuationToken") else None)

  private def directory(entryName: String, modified: Option[Instant]): Entry =
    Entry(entryName, EntryKind.Directory, None, modified, EntryAttributes(hidden = entryName.startsWith(".")))

  private def file(entryName: String, size: Option[Long], modified: Option[Instant]): Entry =
    Entry(entryName, EntryKind.File, size, modified, EntryAttributes(hidden = entryName.startsWith(".")))

  /** The object at `key` as a file, `None` when there is none. */
  private def head(bucket: String, key: String)(using Cancel): Option[Entry] =
    if key.isEmpty then None
    else
      val answer = client.send("HEAD", Some(bucket), key, target = s"/$bucket/$key")
      HttpSupport.drain(answer.body)
      answer.status match
        case 200 =>
          Some(file(key.split('/').last, answer.header("Content-Length").flatMap(_.toLongOption),
            HttpSupport.parseDate(answer.header("Last-Modified").orNull)))
        case 404 => None
        case 403 => None // without s3:GetObject the key may still be a folder; the listing decides
        case status => throw VfsException(S3Client.domainError(S3Error(status, "", "", None), s"/$bucket/$key"))

  /** Whether a folder (`key/` prefix or marker) exists. */
  private def folderExists(bucket: String, key: String)(using Cancel): Boolean =
    val listed = page(bucket, key + "/", None, max = 1)
    listed.marker || listed.entries.nonEmpty

  private def bucketExists(bucket: String)(using Cancel): Boolean =
    val answer = client.send("HEAD", Some(bucket), "", target = bucket)
    HttpSupport.drain(answer.body)
    answer.status match
      case 404 => false
      case _   => true // 200, or 403: it exists, but is not ours to see

  private def exists(path: VfsPath)(using Cancel): Boolean =
    split(path) match
      case (None, _)          => true
      case (Some(bucket), "") => bucketExists(bucket)
      case (Some(bucket), key) => head(bucket, key).isDefined || folderExists(bucket, key)

  // --- reading ---

  override def stat(path: VfsPath)(using Cancel): Entry =
    split(path) match
      case (None, _) => directory("/", None)
      case (Some(bucket), "") =>
        if bucketExists(bucket) then directory(bucket, None) else throw VfsException(VfsError.NotFound(name(path)))
      case (Some(bucket), key) =>
        head(bucket, key)
          .orElse(Option.when(folderExists(bucket, key))(directory(path.name.get, None)))
          .getOrElse(throw VfsException(VfsError.NotFound(name(path))))

  override def list(dir: VfsPath)(using Cancel): Iterator[Seq[Entry]] =
    split(dir) match
      case (None, _) => Iterator.single(buckets())
      case (Some(bucket), key) =>
        val prefix = if key.isEmpty then "" else key + "/"
        val first  = page(bucket, prefix, None)
        if key.nonEmpty && first.entries.isEmpty && !first.marker then
          if head(bucket, key).isDefined then throw VfsException(VfsError.NotDirectory(name(dir)))
          else throw VfsException(VfsError.NotFound(name(dir)))
        new Pages(bucket, prefix, first)

  /** The pages of a folder; the next one is asked for when the previous one is taken. */
  private final class Pages(bucket: String, prefix: String, first: Listed)(using cancel: Cancel) extends Iterator[Seq[Entry]]:
    private var current: Option[Listed] = Some(first)
    private var token: Option[String]   = first.next

    override def hasNext: Boolean =
      while current.exists(_.entries.isEmpty) do
        current = token.map { t =>
          cancel.check()
          val next = page(bucket, prefix, Some(t))
          token = next.next
          next
        }
      current.isDefined

    override def next(): Seq[Entry] =
      if !hasNext then throw new NoSuchElementException("End of directory listing")
      val out = current.get.entries
      current = Some(Listed(Vector.empty, false, None))
      if token.isEmpty then current = None
      out

  private def buckets()(using Cancel): Seq[Entry] =
    val answer = client.send("GET", None, "", target = "/")
    if !answer.ok then
      val error = S3Client.errorOf(answer)
      // A key limited to some buckets may not list them: the profile's bucket is shown all the same.
      if error.status == 403 && startBucket.isDefined then return startBucket.toSeq.map(directory(_, None))
      throw VfsException(S3Client.domainError(error, "/"))
    val result = S3Xml.parse(HttpSupport.drain(answer.body, Int.MaxValue))
    result.toVector.flatMap(_.first("Buckets").toVector).flatMap(_.all("Bucket")).flatMap { bucket =>
      bucket.textOf("Name").map(n => directory(n, bucket.textOf("CreationDate").flatMap(HttpSupport.parseDate(_))))
    }

  override def read(path: VfsPath)(using Cancel): ReadChannel =
    split(path) match
      case (Some(bucket), key) if key.nonEmpty =>
        val answer = client.send("GET", Some(bucket), key, target = name(path))
        if answer.ok then new HttpReadChannel(answer.body, name(path))
        else throw S3Client.failure(answer, name(path))
      case _ => throw VfsException(VfsError.NotFound(name(path)))

  override def openRandom(path: VfsPath)(using Cancel): Option[RandomReadChannel] =
    split(path) match
      case (Some(bucket), key) if key.nonEmpty =>
        val size = head(bucket, key).flatMap(_.size).getOrElse(throw VfsException(VfsError.NotFound(name(path))))
        Some(new RangeChannel(bucket, key, size, name(path)))
      case _ => throw VfsException(VfsError.NotFound(name(path)))

  /** Positioned reads over ranged GETs; the stream is kept while reads continue where the last one ended. */
  private final class RangeChannel(bucket: String, key: String, override val size: Long, target: String)
      extends RandomReadChannel:
    private var in: InputStream | Null = null
    private var at                     = -1L
    private var closed                 = false
    private val buffer                 = new Array[Byte](64 * 1024)

    private def drop(): Unit =
      HttpSupport.closeQuietly(in)
      in = null
      at = -1L

    override def read(position: Long, dst: ByteBuffer)(using cancel: Cancel): Int = synchronized {
      cancel.check()
      if closed then throw VfsException(VfsError.IoFailure("channel closed"))
      if position >= size then -1
      else if dst.remaining() == 0 then 0
      else
        if in == null || at != position then
          drop()
          val answer = client.send("GET", Some(bucket), key, headers = Seq("Range" -> s"bytes=$position-"), target = target)
          if !answer.ok then throw S3Client.failure(answer, target)
          in = answer.body
          at = position
        val stream = in.nn
        val hook   = HttpSupport.onCancel(() => HttpSupport.closeQuietly(stream))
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
            else throw VfsException(VfsError.ConnectionLost(s"$target: ${HttpSupport.message(e)}"), e)
        finally hook.close()
    }

    override def close(): Unit = synchronized {
      if !closed then
        closed = true
        drop()
    }

  // --- writing ---

  override def write(path: VfsPath, mode: WriteMode)(using Cancel): WriteChannel =
    split(path) match
      case (Some(bucket), key) if key.nonEmpty =>
        val existing = head(bucket, key)
        if existing.isDefined && mode == WriteMode.CreateNew then throw VfsException(VfsError.AlreadyExists(name(path)))
        if existing.isEmpty && folderExists(bucket, key) then throw VfsException(VfsError.AlreadyExists(name(path)))
        val channel = new UploadChannel(bucket, key, name(path))
        if mode == WriteMode.Append && existing.isDefined then
          try
            val answer = client.send("GET", Some(bucket), key, target = name(path))
            if !answer.ok then throw S3Client.failure(answer, name(path))
            val reader = new HttpReadChannel(answer.body, name(path))
            try
              val buffer = ByteBuffer.allocate(64 * 1024)
              while reader.read(buffer) >= 0 do
                buffer.flip()
                while buffer.hasRemaining do channel.write(buffer)
                buffer.clear()
            finally reader.close()
          catch
            case NonFatal(e) =>
              channel.abort()
              throw e
        channel
      case _ => throw VfsException(VfsError.InvalidName(name(path)))

  /** Uploads in parts while the bytes come: up to one part in one PUT, more as a multipart upload. A cancelled or
    * failed upload is aborted, so no half object appears.
    */
  private final class UploadChannel(bucket: String, key: String, target: String)(using cancel: Cancel) extends WriteChannel:
    private var buffer   = new Array[Byte](client.settings.partSize)
    private var filled   = 0
    private var uploadId = Option.empty[String]
    private val parts    = Vector.newBuilder[(Int, String)]
    private var number   = 0
    private var closed   = false
    private var failed   = false

    /** Parts grow after every thousand, so the 10 000 parts S3 allows reach far beyond 80 GB. */
    private def partSize: Int =
      val factor = 1 + number / 1000
      math.min(client.settings.partSize.toLong * factor, Int.MaxValue - 16L).toInt

    override def write(src: ByteBuffer)(using Cancel): Int = synchronized {
      summon[Cancel].check()
      if closed then throw VfsException(VfsError.IoFailure("channel closed"))
      val n = math.min(src.remaining(), buffer.length - filled)
      src.get(buffer, filled, n)
      filled += n
      if filled == buffer.length then guard(flushPart())
      n
    }

    private def guard[A](body: => A): A =
      try body
      catch
        case NonFatal(e) =>
          failed = true
          abort()
          throw e

    private def flushPart()(using Cancel): Unit =
      if uploadId.isEmpty then
        val answer = client.send("POST", Some(bucket), key, Seq("uploads" -> ""), target = target)
        if !answer.ok then throw S3Client.failure(answer, target)
        val result = S3Xml.parse(HttpSupport.drain(answer.body))
        uploadId = Some(result.flatMap(_.textOf("UploadId")).getOrElse(throw VfsException(VfsError.IoFailure(s"$target: no upload id"))))
      number += 1
      val answer = client.send("PUT", Some(bucket), key,
        Seq("partNumber" -> number.toString, "uploadId" -> uploadId.get), body = buffer, length = filled,
        target = target, timeout = false)
      HttpSupport.drain(answer.body)
      if !answer.ok then throw S3Client.failure(answer, target)
      val etag = answer.header("ETag").getOrElse(throw VfsException(VfsError.IoFailure(s"$target: part without ETag")))
      parts += number -> etag
      filled = 0
      if buffer.length != partSize then buffer = new Array[Byte](partSize)

    def abort(): Unit =
      closed = true
      uploadId.foreach { id =>
        try
          val answer = client.send("DELETE", Some(bucket), key, Seq("uploadId" -> id), target = target)(using Cancel.Uncancelled)
          HttpSupport.drain(answer.body)
        catch case NonFatal(_) => ()
      }
      uploadId = None

    override def close(): Unit = synchronized {
      if !closed then
        if failed || cancel.isCancelled then abort()
        else
          closed = true
          guard {
            uploadId match
              case None =>
                val answer = client.send("PUT", Some(bucket), key, body = buffer, length = filled, target = target, timeout = false)
                HttpSupport.drain(answer.body)
                if !answer.ok then throw S3Client.failure(answer, target)
              case Some(id) =>
                if filled > 0 then flushPart()
                val body = parts.result().map((n, etag) =>
                  s"<Part><PartNumber>$n</PartNumber><ETag>${HttpSupport.xmlText(etag)}</ETag></Part>"
                ).mkString("<CompleteMultipartUpload>", "", "</CompleteMultipartUpload>").getBytes(UTF_8)
                val answer = client.send("POST", Some(bucket), key, Seq("uploadId" -> id), body = body, target = target, timeout = false)
                if !answer.ok then throw S3Client.failure(answer, target)
                // S3 may answer 200 and report the failure in the body.
                val result = S3Xml.parse(HttpSupport.drain(answer.body))
                result.filter(_.name == "Error").foreach { error =>
                  throw VfsException(S3Client.domainError(S3Error(500, error.textOf("Code").getOrElse(""), error.textOf("Message").getOrElse(""), None), target))
                }
                uploadId = None
          }
          buffer = Array.emptyByteArray
    }

  override def createDirectory(path: VfsPath)(using Cancel): Unit =
    split(path) match
      case (None, _) => throw VfsException(VfsError.AlreadyExists("/"))
      case (Some(bucket), "") =>
        val region = client.regionOf(None)
        val body =
          if region == "us-east-1" then Array.emptyByteArray
          else
            s"""<CreateBucketConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/"><LocationConstraint>$region</LocationConstraint></CreateBucketConfiguration>"""
              .getBytes(UTF_8)
        val answer = client.send("PUT", Some(bucket), "", body = body, target = name(path))
        if !answer.ok then throw S3Client.failure(answer, name(path))
        HttpSupport.drain(answer.body)
      case (Some(bucket), key) =>
        if exists(path) then throw VfsException(VfsError.AlreadyExists(name(path)))
        val answer = client.send("PUT", Some(bucket), key + "/", target = name(path))
        HttpSupport.drain(answer.body)
        if !answer.ok then throw S3Client.failure(answer, name(path))

  /** Copies one object on the server: in one request up to 5 GiB, in parts beyond. */
  private def copyObject(fromBucket: String, fromKey: String, toBucket: String, toKey: String, size: Long, target: String)(using
      Cancel
  ): Unit =
    val source = "/" + SigV4.encode(fromBucket) + "/" + SigV4.encodePath(fromKey)
    if size <= client.settings.singleCopyLimit then
      val answer = client.send("PUT", Some(toBucket), toKey, headers = Seq("x-amz-copy-source" -> source), target = target, timeout = false)
      if !answer.ok then throw S3Client.failure(answer, target)
      S3Xml.parse(HttpSupport.drain(answer.body)).filter(_.name == "Error").foreach { error =>
        throw VfsException(S3Client.domainError(S3Error(500, error.textOf("Code").getOrElse(""), error.textOf("Message").getOrElse(""), None), target))
      }
    else
      val started = client.send("POST", Some(toBucket), toKey, Seq("uploads" -> ""), target = target)
      if !started.ok then throw S3Client.failure(started, target)
      val id = S3Xml.parse(HttpSupport.drain(started.body)).flatMap(_.textOf("UploadId"))
        .getOrElse(throw VfsException(VfsError.IoFailure(s"$target: no upload id")))
      try
        val step  = client.settings.copyPartSize
        val parts = (0L until size by step).zipWithIndex.map { (offset, index) =>
          val last   = math.min(size, offset + step) - 1
          val answer = client.send("PUT", Some(toBucket), toKey,
            Seq("partNumber" -> (index + 1).toString, "uploadId" -> id),
            headers = Seq("x-amz-copy-source" -> source, "x-amz-copy-source-range" -> s"bytes=$offset-$last"),
            target = target, timeout = false)
          if !answer.ok then throw S3Client.failure(answer, target)
          val etag = S3Xml.parse(HttpSupport.drain(answer.body)).flatMap(_.textOf("ETag"))
            .getOrElse(throw VfsException(VfsError.IoFailure(s"$target: part without ETag")))
          (index + 1) -> etag
        }
        val body = parts.map((n, etag) => s"<Part><PartNumber>$n</PartNumber><ETag>${HttpSupport.xmlText(etag)}</ETag></Part>")
          .mkString("<CompleteMultipartUpload>", "", "</CompleteMultipartUpload>").getBytes(UTF_8)
        val done = client.send("POST", Some(toBucket), toKey, Seq("uploadId" -> id), body = body, target = target, timeout = false)
        if !done.ok then throw S3Client.failure(done, target)
        HttpSupport.drain(done.body)
      catch
        case NonFatal(e) =>
          try HttpSupport.drain(client.send("DELETE", Some(toBucket), toKey, Seq("uploadId" -> id), target = target)(using Cancel.Uncancelled).body)
          catch case NonFatal(_) => ()
          throw e

  private def deleteObject(bucket: String, key: String, target: String)(using Cancel): Unit =
    val answer = client.send("DELETE", Some(bucket), key, target = target)
    HttpSupport.drain(answer.body)
    if !answer.ok && answer.status != 404 then throw VfsException(S3Client.domainError(S3Error(answer.status, "", "", None), target))

  /** Every key below `prefix`, without delimiter, page by page. */
  private def keysBelow(bucket: String, prefix: String)(using cancel: Cancel): Vector[(String, Long)] =
    val out   = Vector.newBuilder[(String, Long)]
    var token = Option.empty[String]
    var more  = true
    while more do
      cancel.check()
      val query = Seq("list-type" -> "2", "prefix" -> prefix) ++ token.map("continuation-token" -> _).toSeq
      val answer = client.send("GET", Some(bucket), "", query, target = s"/$bucket/$prefix")
      if !answer.ok then throw S3Client.failure(answer, s"/$bucket/$prefix")
      val result = S3Xml.parse(HttpSupport.drain(answer.body, Int.MaxValue))
      result.toVector.flatMap(_.all("Contents")).foreach { item =>
        item.textOf("Key").foreach(k => out += k -> item.textOf("Size").flatMap(_.toLongOption).getOrElse(0L))
      }
      token = result.filter(_.textOf("IsTruncated").exists(_.equalsIgnoreCase("true"))).flatMap(_.textOf("NextContinuationToken"))
      more = token.isDefined
    out.result()

  override def rename(from: VfsPath, to: VfsPath)(using Cancel): Unit =
    (split(from), split(to)) match
      case ((Some(fromBucket), fromKey), (Some(toBucket), toKey)) if fromKey.nonEmpty && toKey.nonEmpty =>
        if from != to then
          val caseOnly = from.toString.toLowerCase(Locale.ROOT) == to.toString.toLowerCase(Locale.ROOT)
          head(fromBucket, fromKey) match
            case Some(entry) =>
              if !caseOnly && exists(to) then throw VfsException(VfsError.AlreadyExists(name(to)))
              copyObject(fromBucket, fromKey, toBucket, toKey, entry.size.getOrElse(0L), name(to))
              deleteObject(fromBucket, fromKey, name(from))
            case None =>
              if !folderExists(fromBucket, fromKey) then throw VfsException(VfsError.NotFound(name(from)))
              if !caseOnly && exists(to) then throw VfsException(VfsError.AlreadyExists(name(to)))
              val keys = keysBelow(fromBucket, fromKey + "/")
              keys.foreach { (key, size) =>
                copyObject(fromBucket, key, toBucket, toKey + "/" + key.stripPrefix(fromKey + "/"), size, name(to))
              }
              keys.foreach((key, _) => deleteObject(fromBucket, key, name(from)))
      case _ => throw VfsException(VfsError.Unsupported(s"rename ${name(from)}"))

  /** The staged copy takes the name of the target by a copy on the server. */
  override def commitCopy(from: VfsPath, to: VfsPath, replace: Boolean)(using Cancel): Unit =
    (split(from), split(to)) match
      case ((Some(fromBucket), fromKey), (Some(toBucket), toKey)) if fromKey.nonEmpty && toKey.nonEmpty =>
        val source = head(fromBucket, fromKey).getOrElse(throw VfsException(VfsError.NotFound(name(from))))
        if !replace && exists(to) then throw VfsException(VfsError.AlreadyExists(name(to)))
        copyObject(fromBucket, fromKey, toBucket, toKey, source.size.getOrElse(0L), name(to))
        deleteObject(fromBucket, fromKey, name(from))
      case _ => throw VfsException(VfsError.Unsupported(s"rename ${name(from)}"))

  override def delete(path: VfsPath)(using Cancel): Unit =
    split(path) match
      case (None, _) => throw VfsException(VfsError.AccessDenied("/"))
      case (Some(bucket), "") =>
        val answer = client.send("DELETE", Some(bucket), "", target = name(path))
        if !answer.ok then throw S3Client.failure(answer, name(path))
        HttpSupport.drain(answer.body)
      case (Some(bucket), key) =>
        if head(bucket, key).isDefined then deleteObject(bucket, key, name(path))
        else
          val listed = page(bucket, key + "/", None, max = 2)
          if listed.entries.nonEmpty then throw VfsException(VfsError.DirectoryNotEmpty(name(path)))
          else if listed.marker then deleteObject(bucket, key + "/", name(path))
          else throw VfsException(VfsError.NotFound(name(path)))

  override def localPath(path: VfsPath): Option[Path] = None

  override def close(): Unit = client.close()
