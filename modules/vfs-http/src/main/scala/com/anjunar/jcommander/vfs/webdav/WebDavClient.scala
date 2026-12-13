package com.anjunar.jcommander.vfs.webdav

import java.io.InputStream
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Locale
import scala.jdk.CollectionConverters.*

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.{RemoteEndpoint, RemoteLogin}
import com.anjunar.jcommander.vfs.http.{HttpSettings, HttpSupport}

/** The requests of one mounted WebDAV server: addresses below the profile's path, sign-in (none, Basic or Digest) and
  * the translation of HTTP statuses (§4.4).
  */
private[webdav] final class WebDavClient(
    val endpoint: RemoteEndpoint,
    http: HttpClient,
    login: RemoteLogin,
    val settings: HttpSettings
):
  private val origin: String =
    s"${if endpoint.tls then "https" else "http"}://${HttpSupport.authority(endpoint.host, endpoint.port, endpoint.tls)}"

  /** The folder of the profile on the server: the root of the mounted file system. */
  val base: Vector[String] =
    endpoint.directory.toVector.flatMap(_.split('/').iterator.map(_.trim).filter(_.nonEmpty))

  @volatile private var auth: Option[WebDavAuth] = None

  def segmentsOf(path: VfsPath): Vector[String] = base ++ path.segments

  def uri(path: VfsPath, collection: Boolean): URI =
    val segments = segmentsOf(path)
    val encoded  = segments.map(HttpSupport.encode(_, "!$&'()*+,;=:@")).mkString("/", "/", "")
    val tail     = if collection && segments.nonEmpty then "/" else ""
    URI.create(origin + encoded + tail)

  /** Signs in: asks the server, without credentials first; on 401 with the profile's user and its password. */
  def signIn()(using Cancel): Unit =
    val probe = request("PROPFIND", uri(VfsPath.Root, collection = true), Seq("Depth" -> "0"), Multistatus.PropfindBody, "/", signed = false)
    probe.statusCode match
      case 401 =>
        HttpSupport.drain(probe.body)
        if endpoint.user.isEmpty then throw VfsException(VfsError.AuthFailed("sign-in required"))
        val challenges = Challenge.parseAll(probe.headers.allValues("WWW-Authenticate").asScala.toSeq)
        if !challenges.exists(c => c.scheme == "basic" || (c.scheme == "digest" && WebDavAuth.Digest.supports(c))) then
          throw VfsException(VfsError.AuthFailed(s"unsupported sign-in: ${challenges.map(_.scheme).mkString(", ")}"))
        login.login { password =>
          auth = WebDavAuth.choose(challenges, endpoint.user, password)
          val answer = request("PROPFIND", uri(VfsPath.Root, collection = true), Seq("Depth" -> "0"), Multistatus.PropfindBody, "/")
          HttpSupport.drain(answer.body)
          answer.statusCode match
            case 401 =>
              auth = None
              None
            case status if status < 300 => Some(())
            case status                 => throw error(status, "/", "PROPFIND")
        }
      case status if status < 300 => HttpSupport.drain(probe.body)
      case status =>
        HttpSupport.drain(probe.body)
        throw error(status, "/", "PROPFIND")

  /** One request with the current sign-in; a stale Digest nonce is renewed once. The caller closes the body. */
  def request(
      method: String,
      target: URI,
      headers: Seq[(String, String)] = Seq.empty,
      body: String | java.nio.file.Path | Null = null,
      name: String = "",
      signed: Boolean = true,
      timeout: Boolean = true
  )(using Cancel): HttpResponse[InputStream] =
    def build(): HttpRequest =
      val publisher = body match
        case null                    => HttpRequest.BodyPublishers.noBody()
        case text: String            => HttpRequest.BodyPublishers.ofString(text, UTF_8)
        case file: java.nio.file.Path => HttpRequest.BodyPublishers.ofFile(file)
      val builder = HttpRequest.newBuilder(target).method(method, publisher)
      if timeout then builder.timeout(HttpSupport.timeout(settings))
      headers.foreach((k, v) => builder.header(k, v))
      if body.isInstanceOf[String] then builder.header("Content-Type", "application/xml; charset=utf-8")
      if signed then
        val requestTarget = Option(target.getRawPath).getOrElse("/") + Option(target.getRawQuery).fold("")("?" + _)
        auth.foreach(a => builder.header("Authorization", a.header(method, requestTarget)))
      builder.build()
    val first = HttpSupport.send(http, build(), name)
    if first.statusCode == 401 && signed then
      val stale = Challenge.parseAll(first.headers.allValues("WWW-Authenticate").asScala.toSeq)
        .find(c => c.scheme == "digest" && c.param("stale").exists(_.equalsIgnoreCase("true")))
      (auth, stale) match
        case (Some(digest: WebDavAuth.Digest), Some(fresh)) =>
          HttpSupport.drain(first.body)
          digest.renew(fresh)
          HttpSupport.send(http, build(), name)
        case _ => first
    else first

  /** The domain error of an HTTP status; `parent` names the folder a conflict (409) refers to. */
  def error(status: Int, target: String, method: String, parent: Option[String] = None): VfsException =
    val e = status match
      case 401                         => VfsError.AuthFailed("sign-in rejected")
      case 403                         => VfsError.AccessDenied(target)
      case 404 | 410                   => VfsError.NotFound(target)
      case 409                         => VfsError.NotFound(parent.getOrElse(target))
      case 412                         => VfsError.AlreadyExists(target)
      case 423                         => VfsError.InUse(target)
      case 413 | 507                   => VfsError.NoSpace(target)
      case 405 if method == "MKCOL"    => VfsError.AlreadyExists(target)
      case 405 | 501                   => VfsError.Unsupported(s"$method $target")
      case other                       => VfsError.IoFailure(s"$target: $method answered HTTP $other")
    VfsException(e)

  /** The resource of `path` (one PROPFIND, depth 0); `None` when there is none. */
  def find(path: VfsPath)(using Cancel): Option[DavResource] =
    val answer = request("PROPFIND", uri(path, collection = false), Seq("Depth" -> "0"), Multistatus.PropfindBody, path.toString)
    answer.statusCode match
      case 404 | 410 =>
        HttpSupport.drain(answer.body)
        None
      case 301 | 302 | 307 | 308 if path.nonEmpty =>
        // Some servers want the slash of a collection.
        HttpSupport.drain(answer.body)
        val again = request("PROPFIND", uri(path, collection = true), Seq("Depth" -> "0"), Multistatus.PropfindBody, path.toString)
        resourceOf(again, path)
      case _ => resourceOf(answer, path)

  private def resourceOf(answer: HttpResponse[InputStream], path: VfsPath)(using Cancel): Option[DavResource] =
    answer.statusCode match
      case 207 | 200 =>
        val reader = new Multistatus(answer.body)
        try reader.next()
        finally reader.close()
      case 404 | 410 =>
        HttpSupport.drain(answer.body)
        None
      case status =>
        HttpSupport.drain(answer.body)
        throw error(status, path.toString, "PROPFIND")

  /** No new requests; those running (an open read) still finish. */
  def close(): Unit = http.shutdown()

  /** Whether two paths differ only in case (a rename that must replace "itself"). */
  def sameIgnoringCase(a: VfsPath, b: VfsPath): Boolean =
    a.toString.toLowerCase(Locale.ROOT) == b.toString.toLowerCase(Locale.ROOT)
