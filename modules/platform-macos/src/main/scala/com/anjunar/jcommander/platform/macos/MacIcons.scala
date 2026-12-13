package com.anjunar.jcommander.platform.macos

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.{Files, Path}
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.swing.{Icon, JFileChooser, UIManager}
import scala.util.control.NonFatal

import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** The Finder's file icons through the JDK (§5.2). `FileSystemView.getSystemIcon` only knows a generic file and
  * folder on macOS; the file view of Swing's Aqua look asks `NSWorkspace` per file, so its icons are the Finder's.
  * The Finder answers for existing files only: a file known by its name alone is asked through an empty sample file
  * of the same extension in a private temporary folder. Icons are cached per extension; applications, icon files
  * and aliases, whose icon is their own, are asked per file.
  */
@Candidate
@Backend(id = "finder", os = Os.MacOs, priority = 150, native = false)
@ApplicationScoped
class MacIconService extends IconService:
  private val perFile = Set("app", "icns", "ico", "webloc", "alias", "prefpane", "pkg", "dmg")
  private val cache   = new ConcurrentHashMap[(String, Boolean, Int), Option[IconImage]]()
  private lazy val samples: Path =
    val folder = Files.createTempDirectory("jcommander-icons")
    folder.toFile.deleteOnExit()
    folder
  // Swing's file view is not made for several threads: one asks at a time.
  private lazy val chooser = new JFileChooser()

  override def probe(): Availability =
    try
      if !NativeImage.awtAvailable then Availability.Unavailable("no AWT in the native image on macOS")
      else if !UIManager.getLookAndFeel.getID.equalsIgnoreCase("Aqua") then Availability.Unavailable("no Aqua look and feel")
      else if MacIconService.render(icon(samples.toFile), 16).isEmpty then Availability.Unavailable("no Finder icon")
      else Availability.Available
    catch case NonFatal(error) => Availability.Unavailable(error.toString)

  override def supported: Boolean = true

  override def iconFor(path: Option[Path], name: String, directory: Boolean, size: Int): Option[IconImage] =
    val side = size.max(1).min(256)
    // An application bundle is a folder with an icon of its own.
    val bundle = path.filter(file => directory && perFile(MacIconService.extension(name)) && Files.isDirectory(file))
    if bundle.isDefined then MacIconService.render(icon(bundle.get.toFile), side)
    else if directory then cached("", directory = true, side)(MacIconService.render(icon(samples.toFile), side))
    else
      val extension = MacIconService.extension(name)
      path.filter(file => perFile(extension) && Files.exists(file)) match
        case Some(file) => MacIconService.render(icon(file.toFile), side)
        case None       => cached(extension, directory = false, side)(MacIconService.render(icon(sample(extension)), side))

  private def icon(file: File): Option[Icon] =
    try chooser.synchronized(Option(chooser.getIcon(file)))
    catch case NonFatal(_) => None

  private def sample(extension: String): File =
    val file = samples.resolve(if extension.isEmpty then "file" else s"file.$extension").toFile
    if !file.exists() then
      file.createNewFile()
      file.deleteOnExit()
    file

  private def cached(extension: String, directory: Boolean, size: Int)(load: => Option[IconImage]): Option[IconImage] =
    val key = (extension, directory, size)
    Option(cache.get(key)).getOrElse {
      val loaded = load
      cache.putIfAbsent(key, loaded)
      loaded
    }

object MacIconService:
  def extension(name: String): String =
    val dot = name.lastIndexOf('.')
    if dot > 0 && dot < name.length - 1 then name.substring(dot + 1).toLowerCase(Locale.ROOT) else ""

  /** An icon drawn into a square of `size` pixels, scaled in proportion and centred. */
  def render(icon: Option[Icon], size: Int): Option[IconImage] =
    icon.filter(found => found.getIconWidth > 0 && found.getIconHeight > 0).flatMap { found =>
      try
        val image    = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try
          graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
          graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
          val scale = size.toDouble / math.max(found.getIconWidth, found.getIconHeight)
          graphics.translate((size - found.getIconWidth * scale) / 2, (size - found.getIconHeight * scale) / 2)
          graphics.scale(scale, scale)
          found.paintIcon(new javax.swing.JLabel(), graphics, 0, 0)
        finally graphics.dispose()
        Some(IconImage(size, size, image.getRGB(0, 0, size, size, null, 0, size)))
      catch case NonFatal(_) => None
    }
