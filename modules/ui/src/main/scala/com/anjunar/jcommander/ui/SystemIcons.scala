package com.anjunar.jcommander.ui

import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javafx.scene.Node
import javafx.scene.image.{Image, ImageView, PixelFormat, WritableImage}
import javafx.scene.layout.StackPane

import com.anjunar.jcommander.core.Tasks
import com.anjunar.jcommander.presentation.FileRow
import com.anjunar.jcommander.spi.{IconImage, IconService}
import com.anjunar.scalaee.cdi.inject.Singleton

/** Icons of the operating system for the file list (setting `iconStyle = "system"`, §5.2). An icon is
  * fetched in the background once per type – per file for programs and links – and cached.
  */
@Singleton
class SystemIcons(icons: IconService, tasks: Tasks):
  private val Size    = 16
  /** Fetched at twice the shown size, so that the icon stays sharp on scaled displays. */
  private val Fetched = 32
  /** Files whose icon is their own: programs, icons and links of Windows, icon files and aliases of macOS. */
  private val perFile =
    Set("exe", "ico", "lnk", "url", "cur", "ani", "scr", "cpl", "msc", "appref-ms", "icns", "webloc", "alias", "pkg", "dmg")
  /** Folders whose icon is their own: macOS bundles. */
  private val bundles = Set("app", "prefpane", "bundle")
  /** Per type, or per file; `None` once the system had no icon, so that the design's icon stays. */
  private val cache   = new ConcurrentHashMap[String, Option[Image]]()

  def available(style: String): Boolean = style == "system" && icons.supported

  /** The icon of a row as a cell graphic; empty until the icon arrived. When the system has no icon for the row,
    * `fallback` (the design's icon) takes its place.
    */
  def node(row: FileRow, local: Option[Path], fallback: () => Node): Node =
    val extension = row.item.entry.extension.toLowerCase(Locale.ROOT)
    val own = local.isDefined && (if row.isDirectory then bundles.contains(extension) else perFile.contains(extension))
    val key =
      if own then local.get.toString
      else if row.isDirectory then "<folder>"
      else s".$extension"
    val view = new ImageView()
    view.setFitWidth(Size)
    view.setFitHeight(Size)
    view.setPreserveRatio(true)
    val cell = new StackPane(view)
    Option(cache.get(key)) match
      case Some(Some(image)) => view.setImage(image)
      case Some(None)        => cell.getChildren.setAll(fallback())
      case None =>
        tasks.run(_ => icons.iconFor(local.filter(_ => own), row.name, row.isDirectory, Fetched).map(SystemIcons.toImage)) {
          case Right(found) =>
            cache.putIfAbsent(key, found)
            found match
              case Some(image) => view.setImage(image)
              case None        => cell.getChildren.setAll(fallback())
          case Left(_) => cell.getChildren.setAll(fallback())
        }
    cell

object SystemIcons:
  def toImage(icon: IconImage): Image =
    val image = new WritableImage(icon.width, icon.height)
    image.getPixelWriter.setPixels(0, 0, icon.width, icon.height, PixelFormat.getIntArgbInstance, icon.argb, 0, icon.width)
    image
