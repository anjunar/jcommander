package com.anjunar.jcommander.vfs.s3

import java.io.{ByteArrayInputStream, InputStream}
import java.net.URI
import java.net.http.{HttpClient, HttpHeaders, HttpRequest}
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import scala.jdk.OptionConverters.*

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.{RemoteEndpoint, RemoteLogin}
import com.anjunar.jcommander.vfs.http.{HttpSettings, HttpSupport}

/** An answer of S3: status, headers and the body (the caller closes it). */
private[s3] final case class S3Answer(status: Int, headers: HttpHeaders, body: InputStream):
  def ok: Boolean = status >= 200 && status < 300
  def header(name: String): Option[String] = headers.firstValue(name).toScala

/** The requests of one S3 account (§4.4): signing, addressing (virtual hosts at AWS, paths elsewhere), the region of
  * each bucket as the server reports it, and the translation of S3 errors.
  */
private[s3] final class S3Client(val endpoint: RemoteEndpoint, http: HttpClient, val settings: HttpSettings):
  private val host: String           = endpoint.host.trim.toLowerCase(Locale.ROOT)
  private val anonymous: Boolean     = endpoint.user.trim.isEmpty
  private val scheme: String         = if endpoint.tls then "https" else "http"
  private val regions                = new ConcurrentHashMap[String, String]()
  @volatile private var secret       = Array.emptyCharArray

  /** AWS itself: virtual hosts per bucket and region (`bucket.s3.eu-central-1.amazonaws.com`). */
  val aws: Boolean = host == "amazonaws.com" || host.endsWith(".amazonaws.com")

  val defaultRegion: String =
    endpoint.region.map(_.trim).filter(_.nonEmpty).orElse(S3Client.regionOf(host)).getOrElse("us-east-1")

  def regionOf(bucket: Option[String]): String =
    bucket.flatMap(b => Option(regions.get(b))).getOrElse(defaultRegion)

  /** Signs in with the access key id of the profile and its secret; a key the server does not know is asked again.
    * A key that is valid but may not list everything is accepted: what it may do shows later.
    */
  def signIn(login: RemoteLogin, bucket: Option[String])(using Cancel): Unit =
    if !anonymous then
      login.login { typed =>
        secret = typed.clone()
        val answer = bucket match
          case Some(b) => send("GET", Some(b), "", Seq("list-type" -> "2", "max-keys" -> "1"), target = b)
          case None    => send("GET", None, "", target = "/")
        if answer.ok then
          HttpSupport.drain(answer.body)
          Some(())
        else
          val error = S3Client.errorOf(answer)
          error.code match
            case "InvalidAccessKeyId" | "SignatureDoesNotMatch" | "InvalidToken" => None
            case _ if answer.status == 403                                       => Some(())
            case _ => throw VfsException(S3Client.domainError(error, bucket.getOrElse("/")))
      }

  /** No new requests; those running (an open read) still finish. */
  def close(): Unit = http.shutdown()

  /** One signed request. A bucket in another region is retried there once; a busy server (500, 503) once more. */
  def send(
      method: String,
      bucket: Option[String],
      key: String,
      query: Seq[(String, String)] = Seq.empty,
      headers: Seq[(String, String)] = Seq.empty,
      body: Array[Byte] = Array.emptyByteArray,
      length: Int = -1,
      target: String = "",
      timeout: Boolean = true
  )(using cancel: Cancel): S3Answer =
    val size = if length < 0 then body.length else length
    val hash = if size == 0 then S3Client.EmptyHash else SigV4.sha256Hex(body, 0, size)
    var attempt = 0
    var result  = Option.empty[S3Answer]
    while result.isEmpty do
      val region = regionOf(bucket)
      val answer = once(method, bucket, key, query, headers, body, size, hash, region, target, timeout)
      attempt += 1
      val moved =
        if bucket.isDefined && (answer.status == 301 || answer.status == 307 || answer.status == 400) then
          val bytes = HttpSupport.drain(answer.body)
          val error = S3Error.of(answer.status, bytes, answer.header("x-amz-bucket-region"))
          error.region.filter(r => r.nonEmpty && r != region) match
            case Some(other) if attempt <= 2 =>
              regions.put(bucket.get, other)
              true
            case _ =>
              result = Some(answer.copy(body = new ByteArrayInputStream(bytes)))
              false
        else false
      if !moved && result.isEmpty then
        if (answer.status == 500 || answer.status == 503) && attempt == 1 then
          HttpSupport.drain(answer.body)
          val until = System.nanoTime() + 500_000_000L
          while System.nanoTime() < until do
            cancel.check()
            Thread.sleep(20)
        else result = Some(answer)
    result.get

  private def once(
      method: String,
      bucket: Option[String],
      key: String,
      query: Seq[(String, String)],
      headers: Seq[(String, String)],
      body: Array[Byte],
      size: Int,
      hash: String,
      region: String,
      target: String,
      timeout: Boolean
  )(using Cancel): S3Answer =
    val (hostName, virtual) = bucket match
      case Some(b) if aws && S3Client.virtualHostable(b) => s"$b.s3.$region.amazonaws.com" -> true
      case _ if aws                                       => s"s3.$region.amazonaws.com" -> false
      case _                                              => host -> false
    val authority = HttpSupport.authority(hostName, if aws then -1 else endpoint.port, endpoint.tls)
    val path = bucket match
      case Some(b) if !virtual => "/" + SigV4.encode(b) + "/" + SigV4.encodePath(key)
      case _                   => "/" + SigV4.encodePath(key)
    val queryText = SigV4.canonicalQuery(query)
    val uri       = URI.create(s"$scheme://$authority$path${if queryText.isEmpty then "" else "?" + queryText}")
    val now       = Instant.now()
    val amzDate   = SigV4.amzDate(now)
    val signed    = Seq("host" -> authority, "x-amz-content-sha256" -> hash, "x-amz-date" -> amzDate) ++
      headers.filter(_._1.toLowerCase(Locale.ROOT).startsWith("x-amz-"))
    val builder = HttpRequest
      .newBuilder(uri)
      .method(
        method,
        if size == 0 then HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body, 0, size)
      )
      .header("x-amz-content-sha256", hash)
      .header("x-amz-date", amzDate)
    if timeout then builder.timeout(HttpSupport.timeout(settings))
    headers.foreach((k, v) => builder.header(k, v))
    if !anonymous then
      builder.header(
        "Authorization",
        SigV4.authorization(method, path, query, signed, hash, endpoint.user.trim, secret, region, now)
      )
    val answer = HttpSupport.send(http, builder.build(), target)
    S3Answer(answer.statusCode, answer.headers, answer.body)

object S3Client:
  val EmptyHash: String = SigV4.EmptyHash

  /** The region in the host name of AWS (`s3.eu-central-1.amazonaws.com`, `s3-eu-west-1.amazonaws.com`) and of providers
    * that name it the same way (Wasabi, Backblaze B2) or as the first label (DigitalOcean, Linode, Hetzner);
    * `s3.amazonaws.com` is `us-east-1`, Cloudflare R2 `auto`. Other servers: the profile's region or `us-east-1`.
    */
  def regionOf(host: String): Option[String] =
    val h      = host.toLowerCase(Locale.ROOT)
    val labels = h.split('.').toVector
    def awsStyle: Option[String] =
      labels.indexWhere(l => l == "s3" || l.startsWith("s3-")) match
        case -1 => None
        case i if labels(i).startsWith("s3-") => Some(labels(i).stripPrefix("s3-"))
        case i =>
          labels.lift(i + 1) match
            case Some("dualstack") => labels.lift(i + 2).filter(_ => labels.length > i + 4)
            case Some(region) if labels.length > i + 3 => Some(region)
            case _ => None
    if h == "s3.amazonaws.com" then Some("us-east-1")
    else if h.endsWith(".amazonaws.com") || h.endsWith(".wasabisys.com") || h.endsWith(".backblazeb2.com") then awsStyle
    else if h.endsWith(".r2.cloudflarestorage.com") then Some("auto")
    else if h.endsWith(".digitaloceanspaces.com") || h.endsWith(".linodeobjects.com") || h.endsWith(".your-objectstorage.com") then
      labels.dropRight(2).lastOption
    else None

  /** A bucket that can be a DNS label under TLS: lower case, no dots. */
  def virtualHostable(bucket: String): Boolean =
    bucket.nonEmpty && bucket.length <= 63 && bucket.forall(c => (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-')

  def errorOf(answer: S3Answer): S3Error =
    S3Error.of(answer.status, HttpSupport.drain(answer.body), answer.header("x-amz-bucket-region"))

  def failure(answer: S3Answer, target: String): VfsException =
    VfsException(domainError(errorOf(answer), target))

  def domainError(error: S3Error, target: String): VfsError =
    (error.status, error.code) match
      case (_, "NoSuchKey" | "NoSuchBucket" | "NoSuchUpload")                  => VfsError.NotFound(target)
      case (_, "InvalidAccessKeyId" | "SignatureDoesNotMatch" | "InvalidToken") => VfsError.AuthFailed("access key rejected")
      case (_, "RequestTimeTooSkewed")  => VfsError.AuthFailed("the clock of this computer differs from the server's")
      case (_, "BucketNotEmpty")        => VfsError.DirectoryNotEmpty(target)
      case (_, "BucketAlreadyExists" | "BucketAlreadyOwnedByYou") => VfsError.AlreadyExists(target)
      case (_, "InvalidBucketName" | "KeyTooLongError" | "InvalidObjectName") => VfsError.InvalidName(target)
      case (_, "EntityTooLarge" | "QuotaExceeded" | "XMinioStorageFull")      => VfsError.NoSpace(target)
      case (404, _)                                                         => VfsError.NotFound(target)
      case (401 | 403, _)                                                   => VfsError.AccessDenied(target)
      case (status, code) =>
        val detail = Seq(code, error.message).filter(_.nonEmpty).mkString(": ")
        VfsError.IoFailure(s"$target: HTTP $status${if detail.isEmpty then "" else s" ($detail)"}")
