package com.anjunar.jcommander.document

import scala.collection.concurrent.TrieMap

import com.anjunar.scalaee.ui.component.{AbstractComponent, AbstractCustomComponent, Runtime}
import com.anjunar.scalaee.ui.dsl.DslLayer.render
import com.anjunar.scalaee.ui.i18n.I18nRuntime
import com.anjunar.scalaee.ui.javafx.component.FxRuntime
import com.anjunar.scalaee.ui.javafx.layout.VBox.vbox
import ember.editor.core.TextNode
import ember.editor.fxdocumentcontrol.FxDocumentEditor
import ember.editor.image.ImageNode
import ember.editor.review.ReviewCommands
import ember.editor.richtext.RichText
import ember.editor.table.TableCellNode
import javafx.scene.paint.Color
import javafx.stage.Stage
import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.ui.CommanderTheme
import com.anjunar.jcommander.viewer.{ContentProbe, EditRequest, ModeView}

final class DocumentWindowSpec extends AnyFunSuite, DocumentFixture:
  private val file   = folder / "Bericht.docx"

  private def opened(files: TrieMap[Location, Array[Byte]], answers: Answers, author: String = "")(check: DocumentWindow => Unit): Unit =
    val window = fx(new DocumentWindow(environment(files, author), answers.interaction, EditRequest(file, () => (), () => ())))
    val root = fx {
      val stage = new Stage()
      FxRuntime.mountRootStage(stage, "Bericht.docx", 1100, 800, environment = germanUi)(window)
    }
    try
      eventually(s"the document did not load: ${answers.errors}")(window.editor.isDefined)
      check(window)
    finally fx(Runtime.unmount(root))

  private def text(window: DocumentWindow): String =
    window.editor.get.session.document.inDocumentOrder.collect { case node: TextNode => node.text }.mkString("|")

  private def typeAtStart(window: DocumentWindow, typed: String): Unit = fx {
    val session = window.editor.get.session
    session.update(_.select(RichText.caretAtStart(session.document).get): Unit)
    session.dispatch(RichText.InsertText, typed): Unit
  }

  private def save(window: DocumentWindow): Unit =
    fx(window.save()(using com.anjunar.jcommander.ui.i18n.Languages.createRuntime(Some("de"))))

  test("a Word file opens on pages, keeps text, table and picture, and saves what was typed"):
    val files   = TrieMap(file -> WordSamples.word("Hallo Welt"))
    val answers = new Answers(None)
    opened(files, answers) { window =>
      assert(fx(text(window)) == "Hallo Welt|Zelle")
      assert(fx(window.editor.get.session.selection.isDefined), "typing needs a caret")
      eventually("the text has no keyboard focus")(window.editor.get.hasFocus)
      val nodes = fx(window.editor.get.session.document.inDocumentOrder.toVector)
      assert(nodes.exists(_.isInstanceOf[TableCellNode]))
      val pictures = nodes.collect { case image: ImageNode => image.source.src.value }
      assert(pictures.size == 1 && pictures.head.startsWith("file:"), pictures)
      eventually("no pages are shown")(window.editor.get.pages.exists(_.pageCount >= 1))
      assert(!fx(window.isModified), "loading must not count as a change")

      typeAtStart(window, "Neu: ")
      assert(fx(window.isModified))
      save(window)
      eventually(s"the document was not saved: ${answers.errors}")(!window.isModified)
      assert(answers.asked.isEmpty)
      val saved = files(file)
      assert(WordSamples.documentXml(saved).contains("Neu: Hallo Welt"))
      assert(WordSamples.entries(saved).keys.exists(_.endsWith(".png")))
    }
    // What was saved opens again with the same content.
    opened(files, answers)(window => assert(fx(text(window)) == "Neu: Hallo Welt|Zelle"))

  test("a loss is asked about before the file is written: cancel, copy, and once for saving anyway"):
    val original = WordSamples.word("Verlust", lossy = true)
    def after(answer: Option[Int])(check: (TrieMap[Location, Array[Byte]], Answers, DocumentWindow) => Unit): Unit =
      val files   = TrieMap(file -> original)
      val answers = new Answers(answer)
      opened(files, answers) { window =>
        typeAtStart(window, "x")
        save(window)
        eventually("no question about the loss")(answers.asked.size == 1)
        assert(answers.asked.head.exists(_.key == "document.loss.content"), answers.asked)
        check(files, answers, window)
      }
    after(None) { (files, _, window) =>
      assert(files(file) eq original)
      assert(fx(window.isModified))
    }
    after(Some(1)) { (files, _, window) =>
      eventually("no copy was written")(files.contains(folder / "Kopie.docx"))
      assert(files(file) eq original)
      assert(fx(window.isModified))
    }
    after(Some(0)) { (files, answers, window) =>
      eventually("the file was not written")(!window.isModified)
      assert(WordSamples.documentXml(files(file)).contains("xVerlust"))
      typeAtStart(window, "y")
      save(window)
      eventually("the second save did not happen")(!window.isModified)
      assert(answers.asked.size == 1, "the same loss is asked about once")
    }

  test("an empty or missing Word file begins as an empty document that saving writes"):
    Seq(TrieMap(file -> Array.emptyByteArray), TrieMap.empty[Location, Array[Byte]]).foreach { files =>
      opened(files, new Answers(None)) { window =>
        typeAtStart(window, "Erster Satz")
        save(window)
        eventually("the new document was not saved")(!window.isModified)
        assert(WordSamples.documentXml(files(file)).contains("Erster Satz"))
      }
    }

  test("a tracked change carries the author of the settings"):
    val files = TrieMap(file -> WordSamples.word("Text"))
    opened(files, new Answers(None), author = "Erika Beispiel") { window =>
      fx(window.editor.get.session.dispatch(ReviewCommands.SetTracking, true))
      typeAtStart(window, "Neu ")
      save(window)
      eventually("the document was not saved")(!window.isModified)
      val xml = WordSamples.documentXml(files(file))
      assert(xml.contains("w:ins") && xml.contains("w:author=\"Erika Beispiel\""), xml)
    }

  test("the viewer shows a Word file read only in the continuous view"):
    val files  = TrieMap(file -> WordSamples.word("Nur lesen"))
    val viewer = environment(files)
    given Cancel = Cancel.Uncancelled
    val source = viewer.content.open(file)
    val probe  = ContentProbe(file.name, source.size, source.head(8192))
    val mode   = new WordMode
    assert(mode.accepts(probe, viewer.limits).isDefined)
    val view = mode.open(source, probe, fx(viewer.context))
    val root = fx(FxRuntime.mountRootStage(new Stage(), "Bericht.docx", 900, 700, environment = germanUi)(new ModeFrame(view, viewer.language)))
    try
      val editor = fx(Iterator.iterate(Vector[AbstractComponent](root))(_.flatMap(_.children)).takeWhile(_.nonEmpty).flatten
        .collectFirst { case found: FxDocumentEditor => found })
      assert(editor.isDefined)
      assert(fx(!editor.get.editable && !editor.get.showsPages))
      eventually("the toolbar still shows")(!editor.get.toolbar.node.isVisible && editor.get.toolbar.node.getHeight == 0)
    finally
      fx(Runtime.unmount(root))
      view.close()

  test("the continuous view follows the theme, pages stay white, and the document does not change"):
    val files    = TrieMap(file -> WordSamples.word("Farben"))
    val settings = environment(files, theme = "dark")
    def theme(value: String): Unit = fx(settings.store.state.settings.get.general.get.theme.set(value))
    val window = fx(new DocumentWindow(settings, new Answers(None).interaction, EditRequest(file, () => (), () => ())))
    val root   = fx(FxRuntime.mountRootStage(new Stage(), "Bericht.docx", 1100, 800, environment = germanUi)(window))
    try
      eventually("the document did not load")(window.editor.exists(_.showsPages))
      val editor = window.editor.get
      assert(fx(editor.theme) == DocumentColors.paper)
      fx(editor.showPages(false))
      assert(fx(editor.theme) == DocumentColors.flow(light = false) && fx(editor.theme.isDark))
      theme("light")
      assert(fx(editor.theme) == DocumentColors.flow(light = true))
      theme("dark")
      fx(editor.showPages(true))
      assert(fx(editor.theme) == DocumentColors.paper)
      assert(!fx(window.isModified))
    finally fx(Runtime.unmount(root))

  test("the colours of the continuous view are those of the stylesheets"):
    def named(sheet: String): Map[String, String] =
      val source = classOf[com.anjunar.jcommander.ui.CommanderWindow].getResourceAsStream(sheet)
      val css    = try new String(source.readAllBytes(), "UTF-8") finally source.close()
      """(-jc-[a-z]+):\s*(#[0-9a-f]{6});""".r.findAllMatchIn(css).map(found => found.group(1) -> found.group(2)).toMap
    Seq("commander.css" -> false, "commander-light.css" -> true).foreach { (sheet, light) =>
      val css   = named(sheet).view.mapValues(Color.web).toMap
      val theme = DocumentColors.flow(light)
      assert(theme.textColor == css("-jc-text") && theme.background == css("-jc-well") && theme.mutedColor == css("-jc-muted"), sheet)
      assert(theme.codeBackground == css("-jc-strip") && theme.ruleColor == css("-jc-edge"), sheet)
    }

/** Renders a mode view as the viewer does. */
private[document] final class ModeFrame(view: ModeView, language: I18nRuntime, theme: String = "light") extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime       = language
    CommanderTheme.follow(new javafx.beans.property.SimpleStringProperty(theme))
    render(this)(vbox(view.render()))
