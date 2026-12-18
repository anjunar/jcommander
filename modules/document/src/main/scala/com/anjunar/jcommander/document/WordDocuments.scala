package com.anjunar.jcommander.document

import java.util.Locale
import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future}

import com.anjunar.jcommander.viewer.ContentProbe
import ember.editor.actions.{DocumentViewOption, EditorAddition, RibbonOptions}
import ember.editor.autocorrect.{AutoCorrect, AutoCorrectAddition, AutoCorrectSettings}
import ember.editor.core.{DocumentRead, ExtensionResolver, NodeIdGenerator}
import ember.editor.document.DocumentProfile
import ember.editor.docx.{DocxExport, DocxFormat, DocxImport, DocxImported, DocxLoss}
import ember.editor.fxdocumentcontrol.FxDocumentEditorOptions
import ember.editor.fxhandles.FxHandles
import ember.editor.fxpage.FxPageViews
import ember.editor.fxreview.FxReview
import ember.editor.fxribbon.FxEditorRibbon
import ember.editor.icons.EmberIcons
import ember.editor.json.DocumentJson
import ember.editor.pageactions.{HeaderFooterActions, MailingsActions, PageActions, ReferenceActions}
import ember.editor.review.{Author, AuthorProvider, Review, ReviewSettings}
import ember.editor.reviewactions.{CompareAddition, DocumentVersions, ProtectAddition}
import ember.editor.ribbon.RibbonState
import ember.editor.templates.TemplateAddition

/** A Word document as Ember JSON, and what the file holds that Ember could not take over. */
final case class LoadedDocument(json: String, losses: Vector[DocxLoss])

/** A document written as DOCX, and what the file could not say. */
final case class WrittenDocument(bytes: Array[Byte], losses: Vector[DocxLoss])

/** Why a file is no document that can be shown, in the words of the library. */
final class DocumentException(message: String) extends RuntimeException(message)

/** Word files and Ember's document model (§10.1): the profile, reading, writing and the editor's options.
  * Reading and writing need no JavaFX and run in the background.
  */
object WordDocuments:
  val Extensions: Set[String] = Set("docx", "dotx")

  /** A Word file by its name and its first bytes. An empty file is a document that begins empty. */
  def isWord(probe: ContentProbe): Boolean =
    Extensions.contains(probe.extension) && (probe.size == 0 || probe.startsWith(0x50, 0x4b, 0x03, 0x04))

  private def profile(locale: Locale, author: () => Author, autoCorrect: AutoCorrect): DocumentProfile =
    val authors = new AuthorProvider:
      override def current: Author = author()
    new DocumentProfile(
      media = DocumentPictures.policy,
      additions = Vector(
        Review.addition(ReviewSettings(authors = authors)),
        autoCorrect.addition,
        DocxFormat.addition(media = DocumentPictures.policy)
      )
    )

  private def pages(light: Boolean) = FxPageViews.pages(DocumentColors.desk(light))

  /** The options of the editor window: pages under the ribbon, with everything Ember edits. */
  def editing(
      locale: Locale,
      light: Boolean,
      author: () => Author,
      pictures: DocumentPictures,
      own: Vector[EditorAddition]
  ): FxDocumentEditorOptions =
    val autoCorrect = new AutoCorrect(AutoCorrectSettings(language = locale.toLanguageTag))
    FxDocumentEditorOptions(
      text = EmberLanguages.labels(locale),
      view = DocumentViewOption.Page,
      pages = Some(pages(light)),
      profile = profile(locale, author, autoCorrect),
      additions = own ++ Vector(
        PageActions,
        HeaderFooterActions,
        ReferenceActions,
        MailingsActions,
        new FxReview(),
        new CompareAddition(DocumentVersions.asOpened()),
        new ProtectAddition(),
        new AutoCorrectAddition(autoCorrect),
        new TemplateAddition(),
        new FxHandles(),
        FxEditorRibbon.addition(
          RibbonOptions().withIcons(EmberIcons).withPictures(pictures.chosen).withState(new RibbonState(tab = Some("home")))
        )
      )
    )

  /** The options of the viewer: the same documents in the continuous view. */
  def viewing(locale: Locale, light: Boolean): FxDocumentEditorOptions =
    FxDocumentEditorOptions(
      text = EmberLanguages.labels(locale),
      view = DocumentViewOption.Flow,
      pages = Some(pages(light)),
      profile = profile(locale, () => AuthorProvider.anonymous.current, new AutoCorrect())
    )

  /** Reads a DOCX file for an editor with `options`; its pictures go into `pictures`. */
  def read(bytes: Array[Byte], options: FxDocumentEditorOptions, pictures: DocumentPictures): LoadedDocument =
    val imported = readDocument(bytes, options, pictures)
    DocumentJson.encodeToString(imported.document, profileOf(options).json) match
      case Right(json)  => LoadedDocument(json, imported.losses)
      case Left(errors) => throw new DocumentException(errors.map(_.message).mkString("; "))

  /** The document of a DOCX file itself, in the schema of `options`. */
  def readDocument(bytes: Array[Byte], options: FxDocumentEditorOptions, pictures: DocumentPictures): DocxImported =
    val generator = NodeIdGenerator.random("f")
    val resolved  = ExtensionResolver.resolve(profileOf(options).extensions(generator)) match
      case Right(found) => found
      case Left(errors) => throw new DocumentException(errors.map(_.render).mkString("; "))
    now(DocxImport.read(bytes, resolved.schema, pictures, generator)) match
      case Right(found) => found
      case Left(error)  => throw new DocumentException(error.kind)

  // The profile with the pages: the sections of a file are nodes only it knows.
  private def profileOf(options: FxDocumentEditorOptions): DocumentProfile =
    options.pages.fold(options.profile)(_.profile(options.profile))

  /** Writes `document` as DOCX. A template that was read stays one. */
  def write(document: DocumentRead, pictures: DocumentPictures): WrittenDocument =
    now(DocxExport.write(document, pictures)) match
      case Right(written) => WrittenDocument(written.bytes, written.losses)
      case Left(error)    => throw new DocumentException(error.kind)

  /** Runs the library's future on the calling background thread: its store answers at once. */
  private def now[A](future: ExecutionContext ?=> Future[A]): A =
    Await.result(future(using ExecutionContext.parasitic), Duration.Inf)
