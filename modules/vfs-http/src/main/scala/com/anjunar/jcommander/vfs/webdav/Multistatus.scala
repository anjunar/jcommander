package com.anjunar.jcommander.vfs.webdav

import java.io.InputStream
import java.net.URI
import java.time.Instant
import javax.xml.stream.{XMLStreamConstants, XMLStreamReader}
import scala.util.Try

import com.anjunar.jcommander.vfs.http.HttpSupport

/** One resource of a PROPFIND answer: its path on the server (decoded segments) and the properties we asked for. */
private[webdav] final case class DavResource(
    segments: Vector[String],
    collection: Boolean,
    size: Option[Long],
    modified: Option[Instant]
)

/** Streams the `<D:response>` elements of a `207 Multi-Status` answer (RFC 4918 §13), one at a time, so a large folder
  * shows its first entries while the rest is still coming. Properties count only from a `propstat` with status 200.
  */
private[webdav] final class Multistatus(in: InputStream) extends AutoCloseable:
  private val reader: XMLStreamReader = HttpSupport.xml(in)
  private var done                    = false

  /** The next resource, `None` at the end of the answer. */
  def next(): Option[DavResource] =
    var result = Option.empty[DavResource]
    while result.isEmpty && !done do
      if !reader.hasNext then done = true
      else
        reader.next() match
          case XMLStreamConstants.START_ELEMENT if isDav("response") => result = Some(response())
          case XMLStreamConstants.END_DOCUMENT                       => done = true
          case _                                                     => ()
    result

  private def isDav(local: String): Boolean =
    reader.getLocalName == local && Option(reader.getNamespaceURI).forall(ns => ns == "DAV:" || ns.isEmpty)

  /** Reads one `<response>`; the reader stands on its start and ends on its end. */
  private def response(): DavResource =
    var href       = ""
    var collection = false
    var size       = Option.empty[Long]
    var modified   = Option.empty[Instant]
    var depth      = 1
    while depth > 0 && reader.hasNext do
      reader.next() match
        case XMLStreamConstants.START_ELEMENT =>
          if isDav("href") && href.isEmpty then href = reader.getElementText.trim
          else if isDav("propstat") then
            val props = propstat()
            if props.ok then
              collection = collection || props.collection
              size = size.orElse(props.size)
              modified = modified.orElse(props.modified)
          else depth += 1
        case XMLStreamConstants.END_ELEMENT => depth -= 1
        case _                              => ()
    DavResource(Multistatus.segmentsOf(href), collection, if collection then None else size, modified)

  private final case class Props(ok: Boolean, collection: Boolean, size: Option[Long], modified: Option[Instant])

  private def propstat(): Props =
    var status     = ""
    var collection = false
    var size       = Option.empty[Long]
    var modified   = Option.empty[Instant]
    var depth      = 1
    while depth > 0 && reader.hasNext do
      reader.next() match
        case XMLStreamConstants.START_ELEMENT =>
          if isDav("status") then status = reader.getElementText.trim
          else if isDav("getcontentlength") then size = reader.getElementText.trim.toLongOption
          else if isDav("getlastmodified") then modified = HttpSupport.parseDate(reader.getElementText)
          else if isDav("collection") then
            collection = true
            depth += 1
          else depth += 1
        case XMLStreamConstants.END_ELEMENT => depth -= 1
        case _                              => ()
    // "HTTP/1.1 200 OK"; a propstat without status is taken as found.
    Props(status.isEmpty || status.split(' ').lift(1).contains("200"), collection, size, modified)

  override def close(): Unit =
    Try(reader.close())
    HttpSupport.closeQuietly(in)

private[webdav] object Multistatus:
  /** The decoded path segments of an `href`: an absolute path or a whole URL. */
  def segmentsOf(href: String): Vector[String] =
    val path =
      Try(URI.create(href).getRawPath).toOption.filter(_ != null).getOrElse {
        val schemeEnd = href.indexOf("://")
        if schemeEnd < 0 then href
        else
          val slash = href.indexOf('/', schemeEnd + 3)
          if slash < 0 then "/" else href.substring(slash)
      }
    path.split('/').iterator.filter(_.nonEmpty).map(HttpSupport.decode).toVector

  /** The request body: only the properties a listing needs. */
  val PropfindBody: String =
    """<?xml version="1.0" encoding="utf-8"?>
      |<d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>
      |""".stripMargin
