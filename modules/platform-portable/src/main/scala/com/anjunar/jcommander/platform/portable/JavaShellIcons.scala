package com.anjunar.jcommander.platform.portable

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.{Files, Path}
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.swing.filechooser.FileSystemView
import scala.util.control.NonFatal

import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** The Windows shell's own file icons through the JDK alone (`FileSystemView.getSystemIcon`, §5.2), without the
  * native library. The shell answers for existing files only: a file known by its name alone (an archive entry, a
  * remote file) is asked through an empty sample file of the same extension in a private temporary folder. Icons are
  * cached per extension; programs, icons and links, whose icon is their own, are asked per file.
  */
@Candidate
@Backend(id = "java-shell", os = Os.Windows, priority = 300, native = false)
@ApplicationScoped
class JavaShellIconService extends IconService:
  private val perFile = Set("exe", "ico", "lnk", "url", "cur", "ani", "scr", "cpl", "msc", "appref-ms")
  private val cache   = new ConcurrentHashMap[(String, Boolean, Int), Option[IconImage]]()
  private lazy val samples: Path =
    val folder = Files.createTempDirectory("jcommander-icons")
    folder.toFile.deleteOnExit()
    folder

  /** Not in the native image: the shell folder of Swing reaches into the JDK by JNI and reflection there; the native
    * library's icons (`win32`), which are the same shell icons, take over.
    */
  override def probe(): Availability =
    if NativeImage.running then Availability.Unavailable("native image: the native library provides the shell icons")
    else
      try
        FileSystemView.getFileSystemView
        Availability.Available
      catch case NonFatal(error) => Availability.Unavailable(error.toString)

  override def supported: Boolean = true

  override def iconFor(path: Option[Path], name: String, directory: Boolean, size: Int): Option[IconImage] =
    val side = size.max(1).min(256)
    if directory then cached("", directory = true, side)(icon(samples.toFile, side))
    else
      val dot       = name.lastIndexOf('.')
      val extension = if dot > 0 && dot < name.length - 1 then name.substring(dot + 1).toLowerCase(Locale.ROOT) else ""
      path.filter(file => perFile(extension) && Files.isRegularFile(file)) match
        case Some(file) => icon(file.toFile, side)
        case None       => cached(extension, directory = false, side)(icon(sample(extension), side))

  /** An empty file with the extension, so that the shell has something to look at. */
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

  private def icon(file: File, size: Int): Option[IconImage] =
    try
      Option(FileSystemView.getFileSystemView.getSystemIcon(file, size, size)).map { found =>
        val image    = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try
          graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
          val x = (size - found.getIconWidth) / 2
          val y = (size - found.getIconHeight) / 2
          found.paintIcon(null, graphics, x.max(0), y.max(0))
        finally graphics.dispose()
        IconImage(size, size, image.getRGB(0, 0, size, size, null, 0, size))
      }
    catch case NonFatal(_) => None
