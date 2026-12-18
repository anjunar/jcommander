package com.anjunar.jcommander.platform.linux

import java.nio.file.{Files, Path, Paths}
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import com.github.weisj.jsvg.parser.SVGLoader
import com.github.weisj.jsvg.view.ViewBox

import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** Lookup in freedesktop.org icon themes: the named theme, the themes it inherits, then `hicolor`.
  * A PNG near the size comes first, then an SVG (most current themes ship only SVG), rendered with JSVG.
  *
  * @param bases icon base folders, most specific first (`~/.local/share/icons`, `/usr/share/icons` …)
  */
final class IconThemes(bases: Seq[Path], theme: String):
  private val parents = new ConcurrentHashMap[String, Seq[String]]()

  /** The themes to search, without repetition. */
  def chain: Seq[String] =
    def walk(name: String, seen: Set[String]): Seq[String] =
      if seen.contains(name) then Nil
      else name +: inherits(name).flatMap(parent => walk(parent, seen + name))
    (walk(theme, Set.empty) :+ "hicolor").distinct

  private def inherits(name: String): Seq[String] =
    parents.computeIfAbsent(name, _ =>
      bases.iterator.map(_.resolve(name).resolve("index.theme")).find(Files.isRegularFile(_)).toSeq.flatMap { index =>
        Files.readAllLines(index).asScala.collectFirst {
          case line if line.startsWith("Inherits=") => line.stripPrefix("Inherits=").split(',').map(_.trim).filter(_.nonEmpty).toSeq
        }.getOrElse(Nil)
      }
    )

  /** The icon file for the first of `names` that a theme in the chain has: a PNG near `size` pixels,
    * else an SVG of any size (scalable, or sized as in Breeze), never a symbolic one.
    */
  def find(names: Seq[String], size: Int): Option[Path] =
    val sizes = (Seq(size, size * 2, 48, 32, 24, 22, 16, 64, 96, 128, 256).distinct)
    val folders = Seq("mimetypes", "places", "devices", "apps", "legacy")
    def sized: Iterator[String] =
      for
        px <- sizes.iterator
        folder <- folders.iterator
        layout <- Iterator(s"${px}x$px/$folder", s"$folder/$px", s"${px}x$px@2/$folder")
      yield layout
    def scalable: Iterator[String] = folders.iterator.flatMap(folder => Iterator(s"scalable/$folder", s"$folder/scalable"))
    chain.iterator.flatMap { theme =>
      bases.iterator.map(_.resolve(theme)).filter(Files.isDirectory(_)).flatMap { root =>
        names.iterator.flatMap { name =>
          sized.map(layout => root.resolve(layout).resolve(s"$name.png")) ++
            (scalable ++ sized).map(layout => root.resolve(layout).resolve(s"$name.svg"))
        }
      }
    }.find(Files.isRegularFile(_)).orElse {
      // Old applications put their icons straight into the pixmaps folders.
      bases.iterator.map(_.getParent.resolve("pixmaps")).flatMap(dir => names.iterator.map(n => dir.resolve(s"$n.png")))
        .find(Files.isRegularFile(_))
    }

object IconThemes:
  /** Icon names of the freedesktop naming specification for a file, most specific first. */
  def namesFor(mime: Option[String], directory: Boolean, executable: Boolean): Seq[String] =
    if directory then Seq("folder", "inode-directory")
    else
      val specific = mime.toSeq.flatMap { type0 =>
        val dashed = type0.toLowerCase(Locale.ROOT).replace('/', '-')
        val major  = type0.takeWhile(_ != '/').toLowerCase(Locale.ROOT)
        Seq(dashed, s"gnome-mime-$dashed", s"$major-x-generic")
      }
      specific ++ (if executable then Seq("application-x-executable") else Nil) ++ Seq("text-x-generic", "unknown")

  /** Common types by extension, for when the system's type detection has no answer. */
  def mimeByExtension(name: String): Option[String] =
    val dot = name.lastIndexOf('.')
    if dot < 0 then None
    else
      name.substring(dot + 1).toLowerCase(Locale.ROOT) match
        case "txt" | "log" | "md" | "ini" | "conf" | "cfg" => Some("text/plain")
        case "html" | "htm"                               => Some("text/html")
        case "xml"                                        => Some("application/xml")
        case "json"                                       => Some("application/json")
        case "pdf"                                        => Some("application/pdf")
        case "zip"                                        => Some("application/zip")
        case "gz" | "tgz"                                 => Some("application/gzip")
        case "tar"                                        => Some("application/x-tar")
        case "7z"                                         => Some("application/x-7z-compressed")
        case "png" | "gif" | "bmp" | "webp"               => Some(s"image/${name.substring(dot + 1).toLowerCase(Locale.ROOT)}")
        case "jpg" | "jpeg"                               => Some("image/jpeg")
        case "svg"                                        => Some("image/svg+xml")
        case "mp3" | "flac" | "ogg" | "wav"               => Some("audio/x-generic")
        case "mp4" | "mkv" | "webm" | "avi" | "mov"       => Some("video/x-generic")
        case "sh"                                         => Some("application/x-shellscript")
        case "java" | "scala" | "c" | "cpp" | "h" | "py" | "rs" | "go" | "js" | "ts" => Some("text/x-script")
        case _                                            => None

  def defaultBases: Seq[Path] =
    val home = Paths.get(System.getProperty("user.home", "/"))
    val dataHome = Option(System.getenv("XDG_DATA_HOME")).filter(_.startsWith("/")).map(Paths.get(_))
      .getOrElse(home.resolve(".local/share"))
    val dataDirs = Option(System.getenv("XDG_DATA_DIRS")).filter(_.nonEmpty).getOrElse("/usr/local/share:/usr/share")
      .split(':').filter(_.startsWith("/")).map(Paths.get(_).resolve("icons"))
    (home.resolve(".icons") +: dataHome.resolve("icons") +: dataDirs.toSeq).distinct

  /** The theme the desktop uses: GNOME's setting, KDE's `kdeglobals`, else Adwaita. */
  def currentTheme: String =
    def gnome =
      try
        val result = SystemTools.run(Seq("gsettings", "get", "org.gnome.desktop.interface", "icon-theme"), timeoutSeconds = 5)
        Option.when(result.ok)(result.out.trim.stripPrefix("'").stripSuffix("'")).filter(_.nonEmpty)
      catch case NonFatal(_) => None
    def kde =
      val file = Paths.get(System.getProperty("user.home", "/"), ".config", "kdeglobals")
      if !Files.isRegularFile(file) then None
      else Files.readAllLines(file).asScala.collectFirst { case line if line.startsWith("Theme=") => line.stripPrefix("Theme=").trim }
    (if SystemTools.onPath("gsettings") then gnome else None).orElse(kde).getOrElse("Adwaita")

/** File icons from the desktop's icon theme (§5.2 "Icon-Themes"), cached per type. */
@Candidate
@Backend(id = "icon-theme", os = Os.Linux, priority = 150, native = true)
@ApplicationScoped
class IconThemeService extends IconService:
  private lazy val themes = new IconThemes(IconThemes.defaultBases, IconThemes.currentTheme)
  private val cache = new ConcurrentHashMap[(Seq[String], Int), Option[IconImage]]()

  override def probe(): Availability =
    // Without a theme that has the basic icons, the design's icons stay; so they do without AWT, which draws the icons.
    if !NativeImage.awtAvailable then Availability.Unavailable("native image: no AWT on Linux")
    else if themes.find(Seq("folder"), 16).isDefined && themes.find(Seq("text-x-generic"), 16).isDefined then Availability.Available
    else Availability.Unavailable("no icon theme")

  override def supported: Boolean = true

  override def iconFor(path: Option[Path], name: String, directory: Boolean, size: Int): Option[IconImage] =
    val mime = path.flatMap(p => try Option(Files.probeContentType(p)) catch case NonFatal(_) => None)
      .orElse(IconThemes.mimeByExtension(name))
    val executable = path.exists(p => !directory && Files.isExecutable(p) && !name.contains('.'))
    val names = IconThemes.namesFor(mime, directory, executable)
    cache.computeIfAbsent((names, size), _ => themes.find(names, size).flatMap(file => IconThemeService.load(file, size)))

object IconThemeService:
  def load(file: Path, size: Int): Option[IconImage] =
    if file.getFileName.toString.toLowerCase(Locale.ROOT).endsWith(".svg") then loadSvg(file, size)
    else loadRaster(file, size)

  /** An SVG drawn into its square at `size` pixels, kept in proportion and centred. */
  def loadSvg(file: Path, size: Int): Option[IconImage] =
    try
      Option(new SVGLoader().load(file.toUri.toURL)).map { document =>
        val image    = new java.awt.image.BufferedImage(size, size, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try
          graphics.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
          graphics.setRenderingHint(java.awt.RenderingHints.KEY_STROKE_CONTROL, java.awt.RenderingHints.VALUE_STROKE_PURE)
          val natural = document.size()
          val scale   = size / math.max(1f, math.max(natural.width, natural.height))
          val width   = natural.width * scale
          val height  = natural.height * scale
          document.render(null: java.awt.Component, graphics, new ViewBox((size - width) / 2, (size - height) / 2, width, height))
        finally graphics.dispose()
        IconImage(size, size, image.getRGB(0, 0, size, size, null, 0, size))
      }
    catch case NonFatal(_) => None

  private def loadRaster(file: Path, size: Int): Option[IconImage] =
    try
      Option(ImageIO.read(file.toFile)).map { source =>
        val scaled =
          if source.getWidth == size && source.getHeight == size then source
          else
            val target = new java.awt.image.BufferedImage(size, size, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            val g = target.createGraphics()
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.drawImage(source, 0, 0, size, size, null)
            g.dispose()
            target
        IconImage(size, size, scaled.getRGB(0, 0, size, size, null, 0, size))
      }
    catch case NonFatal(_) => None
