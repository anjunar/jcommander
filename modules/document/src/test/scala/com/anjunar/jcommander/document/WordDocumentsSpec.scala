package com.anjunar.jcommander.document

import java.util.Locale
import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.viewer.{ContentEditor, ContentProbe, EditRequest, EditorComponent, ViewerLimits}
import ember.editor.docx.{DocxLoss, DocxLossKind}

final class WordDocumentsSpec extends AnyFunSuite:
  private def probe(name: String, bytes: Array[Byte]) = ContentProbe(name, bytes.length, bytes.take(8192))

  test("a Word file is told by its name and its first bytes"):
    val word = WordSamples.word("x")
    assert(WordDocuments.isWord(probe("a.docx", word)) && WordDocuments.isWord(probe("a.DOTX", word)))
    assert(WordDocuments.isWord(probe("new.docx", Array.emptyByteArray)))
    assert(!WordDocuments.isWord(probe("a.docx", "plain text".getBytes)))
    assert(!WordDocuments.isWord(probe("a.zip", word)))

  test("the highest rank opens the file, and a file nobody accepts has no editor"):
    def editor(name: String, rank: Option[Int]) = new ContentEditor:
      override def id: String                                                        = name
      override def accepts(probe: ContentProbe, limits: ViewerLimits): Option[Int] = rank
      override def open(request: EditRequest): EditorComponent                      = throw new IllegalStateException
    val any = probe("a.docx", Array.emptyByteArray)
    val all = Seq(editor("low", Some(10)), editor("high", Some(90)), editor("none", None))
    assert(ContentEditor.choose(all, any, ViewerLimits.Default).map(_.id).contains("high"))
    assert(ContentEditor.choose(Seq(editor("none", None)), any, ViewerLimits.Default).isEmpty)

  test("content that is only shown as a frame is no loss, and a loss is listed once"):
    val losses = Vector(new DocxLoss(DocxLossKind.PreservedOnly, "a"), new DocxLoss(DocxLossKind.DroppedPart, "b", 2), new DocxLoss(DocxLossKind.DroppedPart, "b"))
    assert(DocumentWindow.lost(losses) == Vector(new DocxLoss(DocxLossKind.DroppedPart, "b", 2)))
    assert(DocumentWindow.copyName("Bericht.docx") == "Bericht (2).docx")

  test("a file that is no Word document is refused with a reason, and its pictures go away"):
    val pictures = DocumentPictures.create()
    try
      val options = WordDocuments.viewing(Locale.GERMAN, light = true)
      val error   = intercept[DocumentException](WordDocuments.read("PK\u0003\u0004 broken".getBytes, options, pictures))
      assert(error.getMessage.nonEmpty)
      assert(WordDocuments.read(WordSamples.word("Hallo"), options, pictures).json.contains("Hallo"))
    finally pictures.close()
