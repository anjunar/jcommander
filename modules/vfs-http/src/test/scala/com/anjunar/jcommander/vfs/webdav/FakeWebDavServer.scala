package com.anjunar.jcommander.vfs.webdav

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.security.MessageDigest
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.{Base64, HexFormat, UUID}
import javax.net.ssl.SSLContext
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import com.sun.net.httpserver.HttpExchange

import com.anjunar.jcommander.vfs.http.{HttpSupport, HttpTestKit}

/** A WebDAV server (RFC 4918, class 1) over a local folder, mounted at `/dav`: PROPFIND, GET with ranges, PUT, MKCOL,
  * MOVE, DELETE. It signs in with Basic or Digest (MD5, `qop=auth`), or not at all.
  */
final class FakeWebDavServer(root: Path, secure: Option[SSLContext] = None) extends AutoCloseable:
  val prefix = "/dav"

  @volatile var scheme: String     = "basic"
  @volatile var user: String       = "tester"
  @volatile var password: String   = "secret"
  @volatile var ranges: Boolean    = true
  @volatile var staleOnce: Boolean = false
  @volatile private var nonce      = UUID.randomUUID().toString
  private val usedNonceCounts      = mutable.Set.empty[String]

  val requests   = mutable.ArrayBuffer.empty[String]
  val putLengths = mutable.ArrayBuffer.empty[Option[String]]
  @volatile var chunkedPuts = 0

  private val server = HttpTestKit.server(handle, secure)
  def port: Int      = server.getAddress.getPort

  override def close(): Unit = server.stop(0)

  private def md5(text: String): String = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(text.getBytes(UTF_8)))

  private def challenge(stale: Boolean = false): Seq[(String, String)] =
    scheme match
      case "digest" =>
        Seq(
          "WWW-Authenticate" -> s"""Digest realm="jc", qop="auth", nonce="$nonce", algorithm=MD5, opaque="op"${if stale then ", stale=true" else ""}""",
          "WWW-Authenticate" -> """Basic realm="jc""""
        )
      case _ => Seq("WWW-Authenticate" -> """Basic realm="jc"""")

  /** `None` when the request may go on, else the reason for 401 (`stale` when only the nonce is old). */
  private def unauthorized(ex: HttpExchange, method: String): Option[Boolean] =
    val sent = HttpTestKit.header(ex, "Authorization").getOrElse("")
    scheme match
      case "none" => None
      case "basic" =>
        val expected = "Basic " + Base64.getEncoder.encodeToString(s"$user:$password".getBytes(UTF_8))
        Option.when(sent != expected)(false)
      case _ =>
        Challenge.parse(sent).headOption.filter(_.scheme == "digest") match
          case None => Some(false)
          case Some(answer) =>
            val p        = answer.params
            val target   = ex.getRequestURI.getRawPath + Option(ex.getRequestURI.getRawQuery).fold("")("?" + _)
            val ha1      = md5(s"$user:jc:$password")
            val ha2      = md5(s"$method:${p.getOrElse("uri", "")}")
            val expected = md5(s"$ha1:${p.getOrElse("nonce", "")}:${p.getOrElse("nc", "")}:${p.getOrElse("cnonce", "")}:auth:$ha2")
            val count    = s"${p.getOrElse("cnonce", "")}/${p.getOrElse("nc", "")}"
            if p.get("response").forall(_ != expected) || p.get("uri").forall(_ != target) || p.get("opaque").forall(_ != "op") then Some(false)
            else if p.get("nonce").forall(_ != nonce) then Some(true)
            else if staleOnce then
              staleOnce = false
              nonce = UUID.randomUUID().toString
              Some(true)
            else if !usedNonceCounts.add(count) then Some(false) // a replayed nonce count
            else None

  private def fileOf(rawPath: String): Option[(Path, Vector[String])] =
    if rawPath != prefix && !rawPath.startsWith(prefix + "/") then None
    else
      val segments = rawPath.drop(prefix.length).split('/').toVector.filter(_.nonEmpty).map(HttpSupport.decode)
      if segments.exists(s => s == ".." || s == ".") then None
      else Some(segments.foldLeft(root)(_.resolve(_)) -> segments)

  private def href(segments: Vector[String], directory: Boolean): String =
    (prefix +: segments.map(HttpSupport.encode(_))).mkString("/") + (if directory then "/" else "")

  private def handle(ex: HttpExchange): Unit =
    val method  = ex.getRequestMethod
    val rawPath = ex.getRequestURI.getRawPath
    val body    = ex.getRequestBody.readAllBytes()
    synchronized(requests += s"$method $rawPath")
    synchronized(unauthorized(ex, method)) match
      case Some(stale) => HttpTestKit.respond(ex, 401, "sign in".getBytes(UTF_8), challenge(stale))
      case None =>
        fileOf(rawPath) match
          case None                    => HttpTestKit.respond(ex, 404)
          case Some((file, segments)) => synchronized(operation(ex, method, file, segments, body))

  private def operation(ex: HttpExchange, method: String, file: Path, segments: Vector[String], body: Array[Byte]): Unit =
    method match
      case "PROPFIND" =>
        if !Files.exists(file) then HttpTestKit.respond(ex, 404)
        else
          val depth    = HttpTestKit.header(ex, "Depth").getOrElse("infinity")
          val children =
            if depth == "1" && Files.isDirectory(file) then
              val stream = Files.list(file)
              try stream.iterator().asScala.toVector.sortBy(_.getFileName.toString)
              finally stream.close()
            else Vector.empty
          val responses = (file -> segments) +: children.map(c => c -> (segments :+ c.getFileName.toString))
          val xml = responses.map { (path, segs) =>
            val directory = Files.isDirectory(path)
            val modified  = DateTimeFormatter.RFC_1123_DATE_TIME.format(Files.getLastModifiedTime(path).toInstant.atZone(ZoneOffset.UTC))
            val props =
              if directory then s"<d:resourcetype><d:collection/></d:resourcetype><d:getlastmodified>$modified</d:getlastmodified>"
              else s"<d:resourcetype/><d:getcontentlength>${Files.size(path)}</d:getcontentlength><d:getlastmodified>$modified</d:getlastmodified>"
            s"<d:response><d:href>${HttpSupport.xmlText(href(segs, directory))}</d:href>" +
              s"<d:propstat><d:prop>$props</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
          }.mkString
          HttpTestKit.respond(ex, 207,
            s"""<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:">$xml</d:multistatus>""".getBytes(UTF_8),
            Seq("Content-Type" -> "application/xml; charset=utf-8"))
      case "GET" =>
        if Files.isDirectory(file) then HttpTestKit.respond(ex, 405)
        else if !Files.exists(file) then HttpTestKit.respond(ex, 404)
        else
          val bytes = Files.readAllBytes(file)
          HttpTestKit.header(ex, "Range").filter(_ => ranges).map(_.stripPrefix("bytes=").takeWhile(_ != '-').toInt) match
            case Some(from) if from >= bytes.length => HttpTestKit.respond(ex, 416)
            case Some(from)                          => HttpTestKit.respond(ex, 206, bytes.drop(from))
            case None                                => HttpTestKit.respond(ex, 200, bytes)
      case "PUT" =>
        putLengths += HttpTestKit.header(ex, "Content-Length")
        if HttpTestKit.header(ex, "Transfer-Encoding").isDefined then chunkedPuts += 1
        if Files.isDirectory(file) then HttpTestKit.respond(ex, 405)
        else if !Option(file.getParent).exists(Files.isDirectory(_)) then HttpTestKit.respond(ex, 409)
        else
          val existed = Files.exists(file)
          Files.write(file, body)
          HttpTestKit.respond(ex, if existed then 204 else 201)
      case "MKCOL" =>
        if Files.exists(file) then HttpTestKit.respond(ex, 405)
        else if !Option(file.getParent).exists(Files.isDirectory(_)) then HttpTestKit.respond(ex, 409)
        else
          Files.createDirectory(file)
          HttpTestKit.respond(ex, 201)
      case "MOVE" =>
        val destination = HttpTestKit.header(ex, "Destination").map(d => URI.create(d).getRawPath).flatMap(fileOf)
        val overwrite   = !HttpTestKit.header(ex, "Overwrite").contains("F")
        destination match
          case None => HttpTestKit.respond(ex, 400)
          case Some((target, _)) =>
            if !Files.exists(file) then HttpTestKit.respond(ex, 404)
            else if !Option(target.getParent).exists(Files.isDirectory(_)) then HttpTestKit.respond(ex, 409)
            else if Files.exists(target) && !overwrite then HttpTestKit.respond(ex, 412)
            else
              val existed = Files.exists(target)
              if existed then HttpTestKit.deleteTree(target)
              Files.move(file, target, StandardCopyOption.ATOMIC_MOVE)
              HttpTestKit.respond(ex, if existed then 204 else 201)
      case "DELETE" =>
        if !Files.exists(file) then HttpTestKit.respond(ex, 404)
        else
          HttpTestKit.deleteTree(file)
          HttpTestKit.respond(ex, 204)
      case _ => HttpTestKit.respond(ex, 405)
