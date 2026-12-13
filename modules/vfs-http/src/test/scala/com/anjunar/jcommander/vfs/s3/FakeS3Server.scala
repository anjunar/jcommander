package com.anjunar.jcommander.vfs.s3

import java.nio.charset.StandardCharsets.UTF_8
import java.time.{Instant, ZoneOffset}
import java.time.format.DateTimeFormatter
import java.util.UUID
import scala.collection.mutable

import com.sun.net.httpserver.HttpExchange

import com.anjunar.jcommander.vfs.http.{HttpSupport, HttpTestKit}

/** An S3 service in memory, path style, that checks every Signature V4 the way S3 does: from the request as it
  * arrived (path, query, headers, body hash). Buckets may live in another region; listings come in small pages.
  */
final class FakeS3Server(val accessKey: String = "tester", secretKey: String = "secret", pageSize: Int = 3) extends AutoCloseable:
  private final case class Obj(bytes: Array[Byte], modified: Instant)
  private final case class Upload(bucket: String, key: String, parts: mutable.TreeMap[Int, Array[Byte]])

  private val buckets       = mutable.TreeMap.empty[String, mutable.TreeMap[String, Obj]]
  private val uploads       = mutable.Map.empty[String, Upload]
  val bucketRegions         = mutable.Map.empty[String, String]
  val requests              = mutable.ArrayBuffer.empty[String]
  @volatile var failNext    = Option.empty[Int]
  @volatile var aborted     = 0

  private val server = HttpTestKit.server(handle)
  def port: Int      = server.getAddress.getPort

  def createBucket(name: String, region: String = "us-east-1"): Unit = synchronized {
    buckets.getOrElseUpdate(name, mutable.TreeMap.empty)
    bucketRegions(name) = region
  }

  def put(bucket: String, key: String, content: String): Unit = synchronized {
    buckets(bucket)(key) = Obj(content.getBytes(UTF_8), Instant.now())
  }

  def keys(bucket: String): Vector[String] = synchronized(buckets.get(bucket).toVector.flatMap(_.keys))

  def content(bucket: String, key: String): Option[Array[Byte]] = synchronized(buckets.get(bucket).flatMap(_.get(key)).map(_.bytes))

  def openUploads: Int = synchronized(uploads.size)

  def requestCount(prefix: String): Int = synchronized(requests.count(_.startsWith(prefix)))

  override def close(): Unit = server.stop(0)

  // --- HTTP ---

  private val AmzDate = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
  private val Iso     = DateTimeFormatter.ISO_INSTANT

  private def xml(body: String): Array[Byte] = ("""<?xml version="1.0" encoding="UTF-8"?>""" + body).getBytes(UTF_8)
  private def t(text: String): String       = HttpSupport.xmlText(text)

  private def error(ex: HttpExchange, status: Int, code: String, extra: String = "", headers: Seq[(String, String)] = Seq.empty): Unit =
    HttpTestKit.respond(ex, status, xml(s"<Error><Code>$code</Code><Message>$code</Message>$extra</Error>"), headers)

  private def handle(ex: HttpExchange): Unit =
    val method   = ex.getRequestMethod
    val rawPath  = ex.getRequestURI.getRawPath
    val rawQuery = Option(ex.getRequestURI.getRawQuery).getOrElse("")
    val query = rawQuery.split('&').toSeq.filter(_.nonEmpty).map { part =>
      val i = part.indexOf('=')
      if i < 0 then HttpSupport.decode(part) -> "" else HttpSupport.decode(part.take(i)) -> HttpSupport.decode(part.drop(i + 1))
    }
    val params = query.toMap
    val body   = ex.getRequestBody.readAllBytes()
    synchronized(requests += s"$method $rawPath?$rawQuery")

    val bucketRaw = rawPath.split('/').find(_.nonEmpty)
    val bucket    = bucketRaw.map(HttpSupport.decode)
    val key       = bucketRaw.map(b => HttpSupport.decode(rawPath.stripPrefix("/" + b).stripPrefix("/"))).getOrElse("")

    val busy = failNext
    if busy.isDefined then
      failNext = None
      error(ex, busy.get, "SlowDown")
    else
      signatureProblem(ex, method, rawPath, query, body, bucket) match
        case Some(problem) => problem()
        case None =>
          synchronized {
            (bucket, key) match
              case (None, _)        => service(ex, method)
              case (Some(b), "")    => bucketOperation(ex, method, b, params, body)
              case (Some(b), k)     => objectOperation(ex, method, b, k, params, body)
          }

  /** Checks the signature as S3 does; `Some` answers the request with the error. */
  private def signatureProblem(
      ex: HttpExchange,
      method: String,
      rawPath: String,
      query: Seq[(String, String)],
      body: Array[Byte],
      bucket: Option[String]
  ): Option[() => Unit] =
    HttpTestKit.header(ex, "Authorization") match
      case None => Some(() => error(ex, 403, "AccessDenied"))
      case Some(authorization) =>
        val fields = authorization.stripPrefix("AWS4-HMAC-SHA256").split(',').map(_.trim).flatMap { f =>
          val i = f.indexOf('=')
          Option.when(i > 0)(f.take(i) -> f.drop(i + 1))
        }.toMap
        val credential = fields.getOrElse("Credential", "").split('/')
        val signed     = fields.getOrElse("SignedHeaders", "").split(';').toSeq
        val region     = credential.lift(2).getOrElse("")
        val hash       = HttpTestKit.header(ex, "x-amz-content-sha256").getOrElse("")
        if credential.headOption.forall(_ != accessKey) then Some(() => error(ex, 403, "InvalidAccessKeyId"))
        else if hash != SigV4.sha256Hex(body) then Some(() => error(ex, 400, "XAmzContentSHA256Mismatch"))
        else
          val time     = Instant.from(AmzDate.parse(HttpTestKit.header(ex, "x-amz-date").getOrElse("")))
          val headers  = signed.map(name => name -> HttpTestKit.header(ex, name).getOrElse(""))
          val expected = SigV4.authorization(method, rawPath, query, headers, hash, accessKey, secretKey.toCharArray, region, time)
          if !signed.contains("host") || expected.split("Signature=").last != fields.getOrElse("Signature", "") then
            Some(() => error(ex, 403, "SignatureDoesNotMatch"))
          else
            bucket.flatMap(b => synchronized(bucketRegions.get(b))).filter(_ != region).map { home =>
              () => error(ex, 400, "AuthorizationHeaderMalformed", s"<Region>$home</Region>", Seq("x-amz-bucket-region" -> home))
            }

  private def service(ex: HttpExchange, method: String): Unit =
    if method != "GET" then error(ex, 405, "MethodNotAllowed")
    else
      val list = buckets.keys.map(b => s"<Bucket><Name>${t(b)}</Name><CreationDate>2026-01-01T00:00:00.000Z</CreationDate></Bucket>").mkString
      HttpTestKit.respond(ex, 200, xml(s"<ListAllMyBucketsResult><Owner><ID>1</ID></Owner><Buckets>$list</Buckets></ListAllMyBucketsResult>"))

  private def bucketOperation(ex: HttpExchange, method: String, bucket: String, params: Map[String, String], body: Array[Byte]): Unit =
    method match
      case "HEAD" =>
        if buckets.contains(bucket) then HttpTestKit.respond(ex, 200, headers = Seq("x-amz-bucket-region" -> bucketRegions(bucket)))
        else HttpTestKit.respond(ex, 404)
      case "GET" if params.get("list-type").contains("2") =>
        buckets.get(bucket) match
          case None          => error(ex, 404, "NoSuchBucket")
          case Some(objects) => list(ex, bucket, objects, params)
      case "PUT" =>
        if buckets.contains(bucket) then error(ex, 409, "BucketAlreadyOwnedByYou")
        else
          val region = S3Xml.parse(body).flatMap(_.textOf("LocationConstraint")).getOrElse("us-east-1")
          buckets(bucket) = mutable.TreeMap.empty
          bucketRegions(bucket) = region
          HttpTestKit.respond(ex, 200)
      case "DELETE" =>
        buckets.get(bucket) match
          case None                          => error(ex, 404, "NoSuchBucket")
          case Some(objects) if objects.nonEmpty => error(ex, 409, "BucketNotEmpty")
          case Some(_) =>
            buckets.remove(bucket)
            HttpTestKit.respond(ex, 204)
      case _ => error(ex, 405, "MethodNotAllowed")

  private def list(ex: HttpExchange, bucket: String, objects: mutable.TreeMap[String, Obj], params: Map[String, String]): Unit =
    val prefix    = params.getOrElse("prefix", "")
    val delimiter = params.get("delimiter").filter(_.nonEmpty)
    val matching  = objects.keys.filter(_.startsWith(prefix)).toVector
    val items: Vector[Either[String, String]] = delimiter match
      case Some(d) =>
        matching.map { k =>
          val rest = k.drop(prefix.length)
          val at   = rest.indexOf(d)
          if at >= 0 then Left(prefix + rest.take(at + d.length)) else Right(k)
        }.distinct.sortBy(_.fold(identity, identity))
      case None => matching.map(Right(_))
    val start = params.get("continuation-token").flatMap(_.toIntOption).getOrElse(0)
    val max   = math.min(params.get("max-keys").flatMap(_.toIntOption).getOrElse(1000), pageSize)
    val page  = items.slice(start, start + max)
    val more  = start + page.length < items.length
    val contents = page.collect { case Right(k) =>
      val o = objects(k)
      s"<Contents><Key>${t(k)}</Key><LastModified>${Iso.format(o.modified)}</LastModified><ETag>&quot;${o.bytes.length}&quot;</ETag><Size>${o.bytes.length}</Size></Contents>"
    }.mkString
    val prefixes = page.collect { case Left(p) => s"<CommonPrefixes><Prefix>${t(p)}</Prefix></CommonPrefixes>" }.mkString
    val next     = if more then s"<NextContinuationToken>${start + page.length}</NextContinuationToken>" else ""
    HttpTestKit.respond(ex, 200, xml(
      s"<ListBucketResult><Name>${t(bucket)}</Name><Prefix>${t(prefix)}</Prefix><KeyCount>${page.length}</KeyCount>" +
        s"<IsTruncated>$more</IsTruncated>$next$contents$prefixes</ListBucketResult>"
    ))

  private def objectOperation(ex: HttpExchange, method: String, bucket: String, key: String, params: Map[String, String], body: Array[Byte]): Unit =
    val objects = buckets.getOrElse(bucket, null)
    if objects == null then error(ex, 404, "NoSuchBucket")
    else
      method match
        case "HEAD" =>
          objects.get(key) match
            case Some(o) =>
              HttpTestKit.respond(ex, 200, headers = Seq(
                "Content-Length" -> o.bytes.length.toString,
                "Last-Modified" -> DateTimeFormatter.RFC_1123_DATE_TIME.format(o.modified.atZone(ZoneOffset.UTC)),
                "ETag" -> s"\"${o.bytes.length}\""
              ))
            case None => HttpTestKit.respond(ex, 404)
        case "GET" =>
          objects.get(key) match
            case None => error(ex, 404, "NoSuchKey")
            case Some(o) =>
              HttpTestKit.header(ex, "Range").map(_.stripPrefix("bytes=").split('-')) match
                case Some(Array(from)) =>
                  HttpTestKit.respond(ex, 206, o.bytes.drop(from.toInt))
                case Some(Array(from, to)) =>
                  HttpTestKit.respond(ex, 206, o.bytes.slice(from.toInt, to.toInt + 1))
                case _ => HttpTestKit.respond(ex, 200, o.bytes)
        case "PUT" =>
          val copySource = HttpTestKit.header(ex, "x-amz-copy-source").map(HttpSupport.decode)
          (copySource, params.get("uploadId")) match
            case (Some(source), upload) =>
              val (fromBucket, fromKey) = source.stripPrefix("/").span(_ != '/')
              buckets.get(fromBucket).flatMap(_.get(fromKey.drop(1))) match
                case None => error(ex, 404, "NoSuchKey")
                case Some(from) =>
                  upload match
                    case Some(id) =>
                      val range = HttpTestKit.header(ex, "x-amz-copy-source-range").getOrElse("").stripPrefix("bytes=").split('-')
                      val part  = from.bytes.slice(range(0).toInt, range(1).toInt + 1)
                      uploads(id).parts(params("partNumber").toInt) = part
                      HttpTestKit.respond(ex, 200, xml(s"<CopyPartResult><ETag>&quot;${part.length}&quot;</ETag></CopyPartResult>"))
                    case None =>
                      objects(key) = Obj(from.bytes.clone(), Instant.now())
                      HttpTestKit.respond(ex, 200, xml(s"<CopyObjectResult><ETag>&quot;${from.bytes.length}&quot;</ETag></CopyObjectResult>"))
            case (None, Some(id)) =>
              uploads.get(id) match
                case None => error(ex, 404, "NoSuchUpload")
                case Some(upload) =>
                  upload.parts(params("partNumber").toInt) = body
                  HttpTestKit.respond(ex, 200, headers = Seq("ETag" -> s"\"part-${params("partNumber")}\""))
            case (None, None) =>
              objects(key) = Obj(body, Instant.now())
              HttpTestKit.respond(ex, 200, headers = Seq("ETag" -> s"\"${body.length}\""))
        case "POST" if params.contains("uploads") =>
          val id = UUID.randomUUID().toString
          uploads(id) = Upload(bucket, key, mutable.TreeMap.empty)
          HttpTestKit.respond(ex, 200, xml(s"<InitiateMultipartUploadResult><Bucket>${t(bucket)}</Bucket><Key>${t(key)}</Key><UploadId>$id</UploadId></InitiateMultipartUploadResult>"))
        case "POST" if params.contains("uploadId") =>
          uploads.remove(params("uploadId")) match
            case None => error(ex, 404, "NoSuchUpload")
            case Some(upload) =>
              val numbers = S3Xml.parse(body).toVector.flatMap(_.all("Part")).flatMap(_.textOf("PartNumber")).map(_.toInt)
              val bytes   = numbers.flatMap(upload.parts(_)).toArray
              objects(key) = Obj(bytes, Instant.now())
              HttpTestKit.respond(ex, 200, xml(s"<CompleteMultipartUploadResult><Key>${t(key)}</Key></CompleteMultipartUploadResult>"))
        case "DELETE" if params.contains("uploadId") =>
          if uploads.remove(params("uploadId")).isDefined then aborted += 1
          HttpTestKit.respond(ex, 204)
        case "DELETE" =>
          objects.remove(key)
          HttpTestKit.respond(ex, 204)
        case _ => error(ex, 405, "MethodNotAllowed")
