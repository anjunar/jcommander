package com.anjunar.jcommander.ui

import java.util.UUID
import javafx.scene.input.{Clipboard, ClipboardContent, DataFormat}
import scala.jdk.CollectionConverters.*

import com.anjunar.jcommander.domain.Location
import com.anjunar.jcommander.spi.{ClipboardFiles, FileClipboard}
import com.anjunar.scalaee.cdi.inject.Singleton

@Singleton
class FxFileClipboard extends FileClipboard:
  private val instance = UUID.randomUUID().toString
  private lazy val cutFormat = FxFilePayload.format("application/x-jcommander-cut")

  override def read(): Option[ClipboardFiles] =
    val clipboard = Clipboard.getSystemClipboard
    val locations = FxFilePayload.locations(clipboard)
    Option.when(locations.nonEmpty)(ClipboardFiles(locations, move = instance == clipboard.getContent(cutFormat)))

  override def write(files: ClipboardFiles): Boolean =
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
