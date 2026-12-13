package com.anjunar.jcommander.domain

import java.net.{URLDecoder, URLEncoder}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Path, Paths}
import java.util.Locale

/** Normalized slash-separated path inside a [[RootRef]]. */
final case class VfsPath private (segments: Vector[String]):

  def isEmpty: Boolean = segments.isEmpty

  def nonEmpty: Boolean = segments.nonEmpty

  def name: Option[String] = segments.lastOption

  def /(child: String): VfsPath =
    val extra = VfsPath.splitClean(child)
    VfsPath(segments ++ extra)

  def parent: Option[VfsPath] =
    if segments.isEmpty then None
    else Some(VfsPath(segments.dropRight(1)))

  def startsWith(prefix: VfsPath): Boolean =
    segments.length >= prefix.segments.length &&
      segments.take(prefix.segments.length) == prefix.segments

  def relativize(descendant: VfsPath): Option[VfsPath] =
    if startsWith(this) && descendant.startsWith(this) then
      Some(VfsPath(descendant.segments.drop(segments.length)))
    else None

  override def toString: String =
    if segments.isEmpty then "/"
    else "/" + segments.mkString("/")

object VfsPath:
  val Root: VfsPath = new VfsPath(Vector.empty)

  def apply(segments: Seq[String]): VfsPath =
    new VfsPath(segments.iterator.flatMap(splitClean).toVector)

  def of(raw: String): VfsPath =
    new VfsPath(splitClean(raw))

  def isWindowsDrive(segment: String): Boolean =
    segment.length == 2 && segment.charAt(1) == ':' && segment.charAt(0).isLetter

  private def splitClean(raw: String): Vector[String] =
    if raw == null || raw.isEmpty then Vector.empty
    else
      val unified = raw.replace('\\', '/')
      val parts   = unified.split('/').iterator.filter(s => s.nonEmpty && s != ".").toVector
      val stack   = scala.collection.mutable.ArrayBuffer.empty[String]
      parts.foreach {
        case ".." =>
          if stack.nonEmpty && !(stack.length == 1 && isWindowsDrive(stack.head)) then
            stack.remove(stack.length - 1)
        case seg =>
          val normalized =
            if isWindowsDrive(seg) then s"${seg.charAt(0).toUpper}:"
            else seg
          stack += normalized
      }
      stack.toVector

enum RootRef:
  case Local
  case Remote(override val scheme: String, profile: String)
  case Archive(container: Location)
  case Virtual(kind: String, id: String)

  def scheme: String = this match
    case Local              => "file"
    case Remote(scheme, _)  => scheme
    case Archive(_)         => "archive"
    case Virtual(kind, _)   => kind

/** Address of any object in the virtual file system (§4.1). */
final case class Location(root: RootRef, path: VfsPath):

  def /(child: String): Location =
    if child == ".." then parent.getOrElse(this)
    else copy(path = path / child)

  def name: String =
    path.name match
      case Some(seg) =>
        if root == RootRef.Local && path.segments.length == 1 && VfsPath.isWindowsDrive(seg) then s"$seg\\"
        else seg
      case None =>
        root match
          case RootRef.Local                => "/"
          case RootRef.Remote(s, p)         => s"$s://$p"
          case RootRef.Archive(container)   => container.name
          case RootRef.Virtual(kind, id)    => s"$kind:$id"

  def isRoot: Boolean = root match
    case RootRef.Local =>
      path.isEmpty || (path.segments.length == 1 && VfsPath.isWindowsDrive(path.segments.head))
    case _ =>
      path.isEmpty

  /** Moves to the parent directory; at the root of an archive, exits the archive container (§4.1). */
  def parent: Option[Location] = root match
    case RootRef.Local =>
      if path.isEmpty then None
      else if path.segments.length == 1 && VfsPath.isWindowsDrive(path.segments.head) then None
      else Some(Location(RootRef.Local, VfsPath(path.segments.dropRight(1))))
    case RootRef.Archive(container) =>
      if path.isEmpty then container.parent
      else Some(Location(root, VfsPath(path.segments.dropRight(1))))
    case _ =>
      path.parent.map(Location(root, _))

  /** Moves to the root of the current `RootRef`. */
  def rootLocation: Location = root match
    case RootRef.Local =>
      path.segments.headOption.filter(VfsPath.isWindowsDrive) match
        case Some(drive) => Location(RootRef.Local, VfsPath(Vector(drive)))
        case None        => Location(RootRef.Local, VfsPath.Root)
    case other =>
      Location(other, VfsPath.Root)

  /** Human-readable display string for the address bar. */
  def displayString: String = root match
    case RootRef.Local =>
      val win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")
      path.segments match
        case Vector() => "/"
        case Vector(drive) if VfsPath.isWindowsDrive(drive) =>
          if win then s"$drive\\" else s"/$drive/"
        case head +: tail if VfsPath.isWindowsDrive(head) =>
          val sep = if win then "\\" else "/"
          (head +: tail).mkString(sep)
        case segs =>
          "/" + segs.mkString("/")
    // An archive on a local disk reads like a folder of that disk: C:\Temp\bundle.zip\docs.
    case RootRef.Archive(container) if container.root == RootRef.Local =>
      val base = container.displayString
      if path.isEmpty then base
      else
        val sep = if base.contains('\\') then "\\" else "/"
        base.stripSuffix(sep) + sep + path.segments.mkString(sep)
    case _ =>
      toUri

  /** Canonical URI representation for `config.json` and inter-module persistence (§4.1, §9.4). */
  def toUri: String = root match
    case RootRef.Local =>
      path.segments match
        case Vector() => "file:///"
        case Vector(drive) if VfsPath.isWindowsDrive(drive) =>
          s"file:///$drive/"
        case head +: tail if VfsPath.isWindowsDrive(head) =>
          s"file:///$head/" + tail.map(Location.encodeSegment).mkString("/")
        case segs =>
          "file:///" + segs.map(Location.encodeSegment).mkString("/")
    case RootRef.Remote(scheme, profile) =>
      val suffix =
        if path.isEmpty then ""
        else "/" + path.segments.map(Location.encodeSegment).mkString("/")
      s"$scheme://${Location.encodeSegment(profile)}$suffix"
    case RootRef.Archive(container) =>
      val suffix =
        if path.isEmpty then ""
        else path.segments.map(Location.encodeSegment).mkString("/")
      s"archive:${container.toUri}!/$suffix"
    case RootRef.Virtual(kind, id) =>
      val suffix =
        if path.isEmpty then ""
        else "/" + path.segments.map(Location.encodeSegment).mkString("/")
      s"$kind:${Location.encodeSegment(id)}$suffix"

object Location:

  def home: Location =
    fromLocalPath(Paths.get(System.getProperty("user.home", ".")))

  def fromLocalPath(nioPath: Path): Location =
    val norm = nioPath.toAbsolutePath.normalize()
    val rootSeg = Option(norm.getRoot)
      .map(_.toString.replace('\\', '/').stripSuffix("/"))
      .filter(_.nonEmpty)
    val names = (0 until norm.getNameCount).iterator.map(i => norm.getName(i).toString).toVector
    val all   = rootSeg.toVector ++ names
    Location(RootRef.Local, VfsPath(all))

  def toLocalPath(location: Location): Option[Path] = location.root match
    case RootRef.Local =>
      location.path.segments match
        case Vector() =>
          Some(Paths.get("/"))
        case Vector(drive) if VfsPath.isWindowsDrive(drive) =>
          Some(Paths.get(s"$drive\\"))
        case head +: tail if VfsPath.isWindowsDrive(head) =>
          Some(Paths.get(s"$head\\", tail*))
        case segs =>
          Some(Paths.get("/", segs*))
    case _ => None

  /** Parses either a canonical `Location` URI (`file:///...`, `archive:...!/...`, `sftp://...`) or
    * a user-typed local path (`C:\Temp`, `/var/log`, or relative to `base`).
    */
  def resolveUserInput(input: String, base: Option[Location] = None): Either[String, Location] =
    val trimmed = if input == null then "" else input.trim
    // A local path that runs through the archive being shown (as its display string reads) stays inside it.
    def intoOpenArchive(local: Location): Location = base match
      case Some(Location(archive @ RootRef.Archive(container), _))
          if container.root == RootRef.Local && local.path.startsWith(container.path) =>
        Location(archive, VfsPath(local.path.segments.drop(container.path.segments.length)))
      case _ => local
    if trimmed.isEmpty then Left("Empty location")
    else if trimmed.startsWith("file://") || trimmed.startsWith("archive:") || trimmed.contains("://") then
      parseUri(trimmed)
    else if VfsPath.isWindowsDrive(trimmed.take(2)) && (trimmed.length == 2 || trimmed.charAt(2) == '/' || trimmed.charAt(2) == '\\') then
      Right(intoOpenArchive(Location(RootRef.Local, VfsPath.of(trimmed))))
    else if trimmed.startsWith("/") || trimmed.startsWith("\\") then
      val drive = base.flatMap { b =>
        val local = b.root match
          case RootRef.Archive(container) => container
          case _                          => b
        if local.root == RootRef.Local then local.path.segments.headOption.filter(VfsPath.isWindowsDrive) else None
      }
      Right(intoOpenArchive(Location(RootRef.Local, VfsPath(drive.toVector ++ VfsPath.of(trimmed).segments))))
    else
      base match
        case Some(current) => Right(current / trimmed)
        case None          => parseUri(trimmed)

  def parseUri(uri: String): Either[String, Location] =
    if uri == null || uri.trim.isEmpty then Left("URI must not be empty.")
    else
      val s = uri.trim
      if s.startsWith("archive:") then
        val body = s.stripPrefix("archive:")
        val bang = body.lastIndexOf("!/")
        if bang < 0 then Left(s"Archive URI missing '!/' separator: $s")
        else
          val containerUri = body.substring(0, bang)
          val innerRaw     = body.substring(bang + 2)
          parseUri(containerUri).map { container =>
            val decoded = innerRaw.split('/').iterator.filter(_.nonEmpty).map(decodeSegment).toVector
            Location(RootRef.Archive(container), VfsPath(decoded))
          }
      else if s.startsWith("file:///") then
        val rest = s.stripPrefix("file:///")
        if rest.isEmpty then Right(Location(RootRef.Local, VfsPath.Root))
        else
          val rawParts = rest.split('/').iterator.filter(_.nonEmpty).map(decodeSegment).toVector
          Right(Location(RootRef.Local, VfsPath(rawParts)))
      else if s.startsWith("file://") then
        val rest     = s.stripPrefix("file://")
        val rawParts = rest.split('/').iterator.filter(_.nonEmpty).map(decodeSegment).toVector
        Right(Location(RootRef.Local, VfsPath(rawParts)))
      else
        val schemeSep = s.indexOf("://")
        if schemeSep > 0 then
          val scheme   = s.substring(0, schemeSep).toLowerCase(Locale.ROOT)
          val after    = s.substring(schemeSep + 3)
          val slashIdx = after.indexOf('/')
          val (profileEnc, pathPart) =
            if slashIdx < 0 then (after, "")
            else (after.substring(0, slashIdx), after.substring(slashIdx + 1))
          val profile = decodeSegment(profileEnc)
          if profile.isEmpty then Left(s"Remote URI missing profile/authority: $s")
          else
            val segs = pathPart.split('/').iterator.filter(_.nonEmpty).map(decodeSegment).toVector
            Right(Location(RootRef.Remote(scheme, profile), VfsPath(segs)))
        else
          val colon = s.indexOf(':')
          if colon > 1 then
            val kind    = s.substring(0, colon).toLowerCase(Locale.ROOT)
            val rest    = s.substring(colon + 1)
            val slash   = rest.indexOf('/')
            val (idEnc, sub) =
              if slash < 0 then (rest, "")
              else (rest.substring(0, slash), rest.substring(slash + 1))
            val id = decodeSegment(idEnc)
            if id.isEmpty then Left(s"Virtual URI missing id: $s")
            else
              val segs = sub.split('/').iterator.filter(_.nonEmpty).map(decodeSegment).toVector
              Right(Location(RootRef.Virtual(kind, id), VfsPath(segs)))
          else Left(s"Unrecognized Location URI: $s")

  private[domain] def encodeSegment(segment: String): String =
    URLEncoder.encode(segment, UTF_8).replace("+", "%20")

  private[domain] def decodeSegment(encoded: String): String =
    URLDecoder.decode(encoded.replace("+", "%2B"), UTF_8)
