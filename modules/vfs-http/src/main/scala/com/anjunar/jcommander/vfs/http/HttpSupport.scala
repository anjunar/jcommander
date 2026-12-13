package com.anjunar.jcommander.vfs.http

import java.io.{IOException, InputStream}
import java.net.{ConnectException, URI, UnknownHostException}
import java.net.http.{HttpClient, HttpConnectTimeoutException, HttpRequest, HttpResponse, HttpTimeoutException}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.time.{Duration, Instant, ZonedDateTime}
import java.time.format.DateTimeFormatter
import java.util.concurrent.{CancellationException, ExecutionException, Executors, TimeUnit, TimeoutException}
import javax.net.ssl.{SSLContext, SSLException, SSLParameters}
import javax.xml.stream.{XMLInputFactory, XMLStreamReader}
import scala.util.Try
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.ReadChannel

/** Tunables of the HTTP providers (WebDAV, S3). Tests shorten them. */
final case class HttpSettings(
    connectTimeoutMillis: Int = 15000,
    /** Until the answer of a request without a large body begins. */
    requestTimeoutMillis: Int = 120000,
    listBatchSize: Int = 256,
    /** S3: bytes per uploaded part (at least 5 MiB for real servers). */
    partSize: Int = 8 * 1024 * 1024,
    /** S3: objects up to this size are copied in one request, bigger ones in parts. */
    copyPartSize: Long = 512L * 1024 * 1024,
    singleCopyLimit: Long = 5L * 1024 * 1024 * 1024
)

/** What WebDAV and S3 share: the HTTP client, cancellable requests, error translation, URL encoding and XML. */
object HttpSupport:

  /** An HTTP/1.1 client: some WebDAV servers mishandle HTTP/2, and every request is ours to redirect. */
  def client(tls: Option[SSLContext], settings: HttpSettings): HttpClient =
    val builder = HttpClient
      .newBuilder()
      .version(HttpClient.Version.HTTP_1_1)
      .followRedirects(HttpClient.Redirect.NEVER)
      .connectTimeout(Duration.ofMillis(settings.connectTimeoutMillis.toLong))
      .executor(Executors.newVirtualThreadPerTaskExecutor())
    tls.foreach { context =>
      builder.sslContext(context)
      val parameters = new SSLParameters()
      parameters.setEndpointIdentificationAlgorithm("HTTPS")
      builder.sslParameters(parameters)
    }
    builder.build()

  /** Sends `request` and waits for the start of the answer, checking `cancel` meanwhile. The body comes as a stream
    * the caller closes.
    */
  def send(client: HttpClient, request: HttpRequest, target: String)(using cancel: Cancel): HttpResponse[InputStream] =
    cancel.check()
    val future = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
    try
      var response: HttpResponse[InputStream] | Null = null
      while response == null do
        if cancel.isCancelled then
          future.cancel(true)
          throw VfsException(VfsError.Cancelled)
        try response = future.get(50, TimeUnit.MILLISECONDS)
        catch case _: TimeoutException => ()
      response
    catch
      case e: ExecutionException => throw failure(request.uri(), target, e.getCause)
      case e: CancellationException => throw VfsException(VfsError.Cancelled, e)
      case e: InterruptedException =>
        future.cancel(true)
        Thread.currentThread().interrupt()
        throw VfsException(VfsError.Cancelled, e)

  /** A failure of the transport (not an HTTP status) as a domain error. */
  def failure(uri: URI, target: String, error: Throwable | Null)(using cancel: Cancel): VfsException =
    val where = s"${uri.getHost}${if uri.getPort > 0 then s":${uri.getPort}" else ""}"
    if cancel.isCancelled then VfsException(VfsError.Cancelled, error)
    else
      error match
        case v: VfsException                => v
        case e: HttpConnectTimeoutException => VfsException(VfsError.ConnectionLost(s"timeout connecting to $where"), e)
        case e: HttpTimeoutException        => VfsException(VfsError.ConnectionLost(s"$where did not answer in time"), e)
        case e: ConnectException =>
          val detail = Option(e.getCause) match
            case Some(u: UnknownHostException) => s"unknown host: ${message(u)}"
            case _                             => s"cannot connect to $where: ${message(e)}"
          VfsException(VfsError.ConnectionLost(detail), e)
        case e: UnknownHostException => VfsException(VfsError.ConnectionLost(s"unknown host: ${message(e)}"), e)
        case e: SSLException         => VfsException(VfsError.ConnectionLost(s"TLS with $where failed: ${message(e)}"), e)
        case e: IOException          => VfsException(VfsError.ConnectionLost(s"$where: ${message(e)}"), e)
        case null                    => VfsException(VfsError.IoFailure(target))
        case other                   => VfsException(VfsError.IoFailure(s"$target: ${message(other)}"), other)

  def message(t: Throwable): String =
    Option(t.getMessage).filter(_.nonEmpty).getOrElse(t.getClass.getSimpleName)

  /** Registers `action` to run when the given cancel token fires (closing a stream unblocks its reader). */
  def onCancel(action: () => Unit)(using c: Cancel): AutoCloseable = c match
    case token: CancelToken => token.onCancel(action)
    case _                  => () => ()

  def closeQuietly(closeable: AutoCloseable | Null): Unit =
    if closeable != null then
      try closeable.close()
      catch case NonFatal(_) => ()

  /** Reads what is left of an answer (small error bodies), at most `limit` bytes, and closes it. */
  def drain(in: InputStream, limit: Int = 64 * 1024): Array[Byte] =
    try in.readNBytes(limit)
    catch case NonFatal(_) => Array.emptyByteArray
    finally closeQuietly(in)

  def timeout(settings: HttpSettings): Duration = Duration.ofMillis(settings.requestTimeoutMillis.toLong)

  // --- URLs ---

  private val Hex = "0123456789ABCDEF"

  /** Percent-encodes the UTF-8 bytes of `text`; letters, digits, `-._~` and the characters of `keep` stay. */
  def encode(text: String, keep: String = ""): String =
    val bytes = text.getBytes(UTF_8)
    val out   = new java.lang.StringBuilder(bytes.length + 8)
    bytes.foreach { byte =>
      val c = (byte & 0xff).toChar
      if (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '.' ||
        c == '_' || c == '~' || (c < 128 && keep.indexOf(c) >= 0)
      then out.append(c)
      else out.append('%').append(Hex.charAt((byte >> 4) & 0xf)).append(Hex.charAt(byte & 0xf))
    }
    out.toString

  /** Decodes `%XX` sequences as UTF-8; a malformed sequence stays as it is. `+` stays a plus. */
  def decode(text: String): String =
    if text.indexOf('%') < 0 then text
    else
      val out = new java.io.ByteArrayOutputStream(text.length)
      var i   = 0
      while i < text.length do
        val c = text.charAt(i)
        if c == '%' && i + 2 < text.length &&
          Character.digit(text.charAt(i + 1), 16) >= 0 && Character.digit(text.charAt(i + 2), 16) >= 0
        then
          out.write(Character.digit(text.charAt(i + 1), 16) * 16 + Character.digit(text.charAt(i + 2), 16))
          i += 3
        else
          out.writeBytes(String.valueOf(c).getBytes(UTF_8))
          i += 1
      new String(out.toByteArray, UTF_8)

  /** "host" or "host:port" when the port is not the default of the scheme; IPv6 literals in brackets. */
  def authority(host: String, port: Int, tls: Boolean): String =
    val bare = host.trim
    val name = if bare.contains(':') && !bare.startsWith("[") then s"[$bare]" else bare
    val default = if tls then 443 else 80
    if port <= 0 || port == default then name else s"$name:$port"

  // --- dates ---

  /** An HTTP date (`Last-Modified`, `getlastmodified`): RFC 1123, else ISO 8601. */
  def parseDate(text: String | Null): Option[Instant] =
    Option(text).map(_.trim).filter(_.nonEmpty).flatMap { value =>
      Try(ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant)
        .orElse(Try(Instant.parse(value)))
        .orElse(Try(java.time.OffsetDateTime.parse(value).toInstant))
        .toOption
    }

  // --- XML ---

  /** A namespace-aware StAX reader without DTDs or external entities. */
  def xml(in: InputStream): XMLStreamReader =
    val factory = XMLInputFactory.newDefaultFactory()
    factory.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, true)
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false)
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
    factory.setProperty(XMLInputFactory.IS_COALESCING, true)
    factory.createXMLStreamReader(in)

  /** Escapes text for an XML element. */
  def xmlText(text: String): String =
    text.flatMap {
      case '&'  => "&amp;"
      case '<'  => "&lt;"
      case '>'  => "&gt;"
      case '"'  => "&quot;"
      case '\'' => "&apos;"
      case c    => c.toString
    }

/** A sequential read of an HTTP answer body; cancelling closes the stream so a blocked read returns. */
final class HttpReadChannel(in: InputStream, target: String, onClose: () => Unit = () => ()) extends ReadChannel:
  private var closed = false
  private val buffer = new Array[Byte](64 * 1024)

  override def read(dst: ByteBuffer)(using cancel: Cancel): Int = synchronized {
    cancel.check()
    if closed then throw VfsException(VfsError.IoFailure("channel closed"))
    if dst.remaining() == 0 then 0
    else
      val hook = HttpSupport.onCancel(() => HttpSupport.closeQuietly(in))
      try
        val n = in.read(buffer, 0, math.min(dst.remaining(), buffer.length))
        if n > 0 then dst.put(buffer, 0, n)
        n
      catch
        case NonFatal(e) =>
          if cancel.isCancelled then throw VfsException(VfsError.Cancelled, e)
          else throw VfsException(VfsError.ConnectionLost(s"$target: ${HttpSupport.message(e)}"), e)
      finally hook.close()
  }

  override def close(): Unit = synchronized {
    if !closed then
      closed = true
      HttpSupport.closeQuietly(in)
      onClose()
  }
