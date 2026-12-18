package com.anjunar.jcommander.document

import java.io.{File, IOException}
import java.net.URI
import java.nio.file.{Files, Path}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Using

import ember.editor.actions.PictureStore
import ember.editor.docx.{DocxError, DocxMediaStore}
import ember.editor.image.{MediaReference, MediaUrlPolicy}
import ember.editor.toolbar.ToolbarFailure

/** The pictures of one open document, as files in a folder of its own that goes when the document closes:
  * JavaFX loads a picture only from an address. Only files in that folder are ever written into a document.
  */
final class DocumentPictures private (folder: Path) extends DocxMediaStore, AutoCloseable:

  override def store(bytes: Array[Byte], contentType: String, name: String)(using
      ExecutionContext
  ): Future[Either[DocxError, MediaReference]] =
    Future.successful(
      try
        val file = fresh(name)
        Files.write(file, bytes)
        DocumentPictures.policy.parse(file.toUri.toString).left
          .map(_ => DocxError.Unwritable("the media policy refuses a picture's file"))
          .map(MediaReference(_))
      catch case error: IOException => Left(DocxError.Unwritable(String.valueOf(error.getMessage)))
    )

  override def load(reference: MediaReference)(using ExecutionContext): Future[Option[Array[Byte]]] =
    Future.successful(
      try
        // Not `Path.of(uri)`: it asks for every installed file system, which the native image cannot hold.
        val file = new File(URI.create(reference.src.value)).toPath.toRealPath()
        Option.when(file.startsWith(folder))(Files.readAllBytes(file))
      catch case _: IOException | _: IllegalArgumentException => None
    )

  /** Copies a picture the user chose into the folder; the document then holds the copy's address. */
  val chosen: PictureStore = (picture, done) =>
    done(
      try
        val copy = fresh(picture.name)
        Using.resource(URI.create(picture.source).toURL.openStream())(in => Files.write(copy, in.readAllBytes()))
        Right(copy.toUri.toString)
      catch case error: IOException => Left(ToolbarFailure(String.valueOf(error.getMessage)))
    )

  private def fresh(name: String): Path =
    val plain = name.substring(name.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._-]", "_").takeRight(64)
    Files.createTempFile(folder, "picture-", s"-$plain")

  override def close(): Unit =
    try
      Using.resource(Files.newDirectoryStream(folder))(_.forEach(file => Files.deleteIfExists(file): Unit))
      Files.deleteIfExists(folder): Unit
    catch case _: IOException => () // A picture still being read stays in the temporary folder.

object DocumentPictures:
  /** Pictures come from files only: opening a document never loads anything from the network. */
  val policy: MediaUrlPolicy = MediaUrlPolicy(schemes = Set("file"), allowRelative = false)

  def create(): DocumentPictures =
    new DocumentPictures(Files.createTempDirectory("jcommander-document-").toRealPath())
