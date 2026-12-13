package com.anjunar.jcommander.ui

import java.util.UUID
import javafx.scene.input.{Clipboard, ClipboardContent, DataFormat}
import scala.jdk.CollectionConverters.*

import com.anjunar.jcommander.domain.Location
import com.anjunar.jcommander.spi.{ClipboardFiles, FileClipboard, NativeFileClipboard}
import com.anjunar.scalaee.cdi.inject.Singleton

/** File clipboard (§5.2): the native one where a backend supports it ("cut" understood by the
  * file manager of the system), otherwise the JavaFX clipboard with an own marker for "cut".
  */
@Singleton
class FxFileClipboard(native: NativeFileClipboard) extends FileClipboard:
  private val instance = UUID.randomUUID().toString
  private lazy val cutFormat = FxFilePayload.format("application/x-jcommander-cut")

  override def read(): Option[ClipboardFiles] =
    if native.supported then
      native.read().filter(_._1.nonEmpty).map((paths, move) => ClipboardFiles(paths.map(Location.fromLocalPath), move))
        .orElse(readFx())
    else readFx()

  override def write(files: ClipboardFiles): Boolean =
    val paths = files.locations.flatMap(Location.toLocalPath)
    if native.supported && paths.nonEmpty && paths.size == files.locations.size && native.write(paths, files.move) then true
    else writeFx(files)

  private def readFx(): Option[ClipboardFiles] =
    val clipboard = Clipboard.getSystemClipboard
    val locations = FxFilePayload.locations(clipboard)
    Option.when(locations.nonEmpty)(ClipboardFiles(locations, move = instance == clipboard.getContent(cutFormat)))

  private def writeFx(files: ClipboardFiles): Boolean =
    FxFilePayload.content(files.locations).exists { content =>
      if files.move then content.put(cutFormat, instance)
      Clipboard.getSystemClipboard.setContent(content)
    }

private[ui] object FxFilePayload:
  def format(mime: String): DataFormat =
    Option(DataFormat.lookupMimeType(mime)).getOrElse(new DataFormat(mime))

  def locations(clipboard: Clipboard): Vector[Location] =
    clipboard.getFiles.asScala.iterator.map(file => Location.fromLocalPath(file.toPath)).toVector

  def content(locations: Vector[Location]): Option[ClipboardContent] =
    val paths = locations.flatMap(Location.toLocalPath)
    Option.when(paths.nonEmpty && paths.size == locations.size) {
      val content = new ClipboardContent
      content.putFiles(paths.map(_.toFile).asJava)
      content
    }
