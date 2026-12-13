package com.anjunar.jcommander.app

import java.io.{BufferedInputStream, ByteArrayOutputStream, IOException, InputStream}
import java.net.{InetAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_16LE, UTF_8}
import java.util.HexFormat
import scala.util.Using
import scala.util.control.NonFatal

import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import net.engio.mbassy.listener.Handler

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.vfs.s3.S3VfsProvider
import com.anjunar.jcommander.vfs.smb.SmbVfsProvider
import com.anjunar.jcommander.vfs.webdav.WebDavVfsProvider

/** The network file systems in the delivered build (§14 "Native Image"): WebDAV and S3 against a loopback server with
  * prepared answers (the JDK's HTTP client, StAX, Signature V4), SMB through smbj up to a refused connection, with the
  * reflection of its event bus and the MD4 of its NTLM sign-in.
  */
private[app] object NetworkSmoke:

  def run(directories: AppDirectories)(using Cancel): String =
    Using.resource(new PreparedHttpServer) { server =>
      val closedPort = Using.resource(new ServerSocket(0, 1, InetAddress.getLoopbackAddress))(_.getLocalPort)
      val endpoints = Seq(
        RemoteEndpoint("dav", "127.0.0.1", server.port, "", RemoteAuth.Password, directory = Some("dav"), protocol = "webdav", tls = false),
        RemoteEndpoint("s3", "127.0.0.1", server.port, "smoke", RemoteAuth.Password, directory = Some("bucket"), protocol = "s3", tls = false),
        RemoteEndpoint("smb", "127.0.0.1", closedPort, "smoke", RemoteAuth.Password, directory = Some("Public"), protocol = "smb")
      ).map(e => e.id -> e).toMap
      val profiles = new RemoteProfiles:
        override def find(id: String): Option[RemoteEndpoint] = endpoints.get(id)

      Using.resource(new WebDavVfsProvider(profiles, Unattended, Unattended.vault, directories).open(RootRef.Remote("webdav", "dav"))) {
        session =>
          val names = session.list(VfsPath.Root).flatten.map(_.name).toVector
          check(names == Vector("hello.txt"), s"WebDAV listed ${names.mkString(", ")}")
          check(read(session, VfsPath(Seq("hello.txt"))) == "Hallo WebDAV", "WebDAV read the wrong content")
      }
      Using.resource(new S3VfsProvider(profiles, Unattended, Unattended.vault, directories).open(RootRef.Remote("s3", "s3"))) {
        session =>
          val names = session.list(VfsPath(Seq("bucket"))).flatten.map(_.name).toVector
          check(names == Vector("hello.txt"), s"S3 listed ${names.mkString(", ")}")
          check(read(session, VfsPath(Seq("bucket", "hello.txt"))) == "Hallo S3", "S3 read the wrong content")
      }
      check(server.signed, "the S3 requests carry no signature")

      // smbj finds its event handlers by reflection; without them a closed connection would never be noticed.
      val handlers = classOf[SMBClient].getDeclaredMethods.filter(_.isAnnotationPresent(classOf[Handler])).map(_.getName)
      check(handlers.contains("connectionClosed"), s"smbj's event handlers are not visible: ${handlers.mkString(", ")}")
      val md4 = new BCSecurityProvider().getDigest("MD4")
      md4.update("password".getBytes(UTF_16LE))
      check(HexFormat.of().formatHex(md4.digest()) == "8846f7eaee8fb117ad06bdd830b7586c", "the MD4 of NTLM is wrong")
      val refused =
        try
          new SmbVfsProvider(profiles, Unattended, Unattended.vault).open(RootRef.Remote("smb", "smb")).close()
          None
        catch case e: VfsException => Some(e.error)
      check(refused.exists(_.isInstanceOf[VfsError.ConnectionLost]), s"SMB to a closed port ended with $refused")
      "WebDAV, S3 and SMB reachable"
    }

  private def read(session: VfsSession, path: VfsPath)(using Cancel): String =
    Using.resource(session.read(path))(channel => new String(channel.readAllBytes(1024), UTF_8))

  private def check(condition: Boolean, message: => String): Unit =
    if !condition then throw new IllegalStateException(message)

  /** Nobody to ask: the smoke test signs in from the vault or not at all. */
  private object Unattended extends Interaction:
    override def showError(title: Message, detail: Message): Unit                        = ()
    override def showInfo(title: Message, detail: Message): Unit                         = ()
    override def confirm(title: Message, prompt: Message): Boolean                       = false
    override def askText(title: Message, prompt: Message, initial: String): Option[String] = None
    override def chooseVolume(title: Message, volumes: Seq[VolumeInfo]): Option[Location] = None
    override def chooseFavorite(favorites: Seq[(String, Location)]): Option[FavoriteChoice] = None
    override def editSettings(current: SettingsEdit): Option[SettingsEdit]                = None

    val vault: SecretStore = new SecretStore:
      override def supported: Boolean                           = true
      override def load(key: String): Option[Array[Char]]       = Option.when(key == "s3:s3")("secret".toCharArray)
      override def store(key: String, secret: Array[Char]): Unit = ()
      override def remove(key: String): Unit                    = ()

/** A loopback HTTP/1.1 server with prepared answers for the WebDAV folder `/dav/` and the S3 bucket `bucket`; one
  * request per connection.
  */
private final class PreparedHttpServer extends AutoCloseable:
  private val socket   = new ServerSocket(0, 50, InetAddress.getLoopbackAddress)
  @volatile var signed = false

  def port: Int = socket.getLocalPort

  private val acceptor = Thread.ofPlatform().daemon().name("smoke-http").start { () =>
    while !socket.isClosed do
      try
        val client = socket.accept()
        Thread.ofVirtual().start(() => serve(client))
      catch case _: IOException => ()
  }

  override def close(): Unit =
    socket.close()
    acceptor.join(2000)

  private def line(in: InputStream): String =
    val out = new ByteArrayOutputStream()
    var b   = in.read()
    while b >= 0 && b != '\n' do
      if b != '\r' then out.write(b)
      b = in.read()
    new String(out.toByteArray, ISO_8859_1)

  private def serve(client: Socket): Unit =
    try
      val in      = new BufferedInputStream(client.getInputStream)
      val request = line(in).split(' ')
      val headers = Iterator.continually(line(in)).takeWhile(_.nonEmpty).flatMap { h =>
        val i = h.indexOf(':')
        Option.when(i > 0)(h.take(i).trim.toLowerCase -> h.drop(i + 1).trim)
      }.toMap
      in.readNBytes(headers.get("content-length").flatMap(_.toIntOption).getOrElse(0))
      val method = request.toSeq.lift(0).getOrElse("")
      val target = request.toSeq.lift(1).getOrElse("/")
      val path   = target.takeWhile(_ != '?')
      if headers.get("authorization").exists(_.startsWith("AWS4-HMAC-SHA256 Credential=smoke/")) then signed = true
      val (status, body) = (method, path) match
        case ("PROPFIND", "/dav" | "/dav/") =>
          val self = response("/dav/", "<d:resourcetype><d:collection/></d:resourcetype>")
          val file = response("/dav/hello.txt", "<d:resourcetype/><d:getcontentlength>12</d:getcontentlength>")
          val all  = if headers.get("depth").contains("1") then self + file else self
          207 -> s"""<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:">$all</d:multistatus>"""
        case ("GET", "/dav/hello.txt") => 200 -> "Hallo WebDAV"
        case ("GET", "/bucket/") if target.contains("list-type=2") =>
          200 -> ("""<?xml version="1.0" encoding="UTF-8"?><ListBucketResult><Name>bucket</Name><IsTruncated>false</IsTruncated>""" +
            "<Contents><Key>hello.txt</Key><Size>8</Size><LastModified>2026-12-08T08:00:00.000Z</LastModified></Contents></ListBucketResult>")
        case ("GET", "/bucket/hello.txt") => 200 -> "Hallo S3"
        case _                            => 404 -> ""
      val bytes = body.getBytes(UTF_8)
      val head =
        s"HTTP/1.1 $status ${if status == 404 then "Not Found" else "OK"}\r\nContent-Length: ${bytes.length}\r\n" +
          "Content-Type: application/xml; charset=utf-8\r\nConnection: close\r\n\r\n"
      val out = client.getOutputStream
      out.write(head.getBytes(ISO_8859_1))
      out.write(bytes)
      out.flush()
    catch case NonFatal(_) => ()
    finally client.close()

  private def response(href: String, props: String): String =
    s"<d:response><d:href>$href</d:href><d:propstat><d:prop>$props</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
