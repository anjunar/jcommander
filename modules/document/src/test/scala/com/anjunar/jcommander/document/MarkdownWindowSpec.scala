package com.anjunar.jcommander.document

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.scalaee.ui.component.Runtime
import com.anjunar.scalaee.ui.javafx.component.FxRuntime
import ember.editor.richtext.RichText
import javafx.stage.Stage
import scala.collection.concurrent.TrieMap

import com.anjunar.jcommander.domain.Location
import com.anjunar.jcommander.ui.i18n.Languages
import com.anjunar.jcommander.viewer.{EditRequest, ViewerEnvironment}

final class MarkdownWindowSpec extends AnyFunSuite, DocumentFixture:
  private val file = folder / "README.md"

  private final class Opened(val window: MarkdownWindow, val settings: ViewerEnvironment, val files: TrieMap[Location, Array[Byte]], answers: Answers, texts: () => Int):
    def asText: Int         = texts()
    def errors              = answers.errors
    def content: String     = new String(files(file), "UTF-8")
    def typeAtStart(typed: String): Unit = fx {
      val session = window.editor.get.editorSession.get
      session.update(_.select(RichText.caretAtStart(session.document).get): Unit)
      session.dispatch(RichText.InsertText, typed): Unit
    }
    def save(): Unit = fx(window.save()(using Languages.createRuntime(Some("de"))))

  private def opened(text: String)(check: Opened => Unit): Unit =
    val files   = TrieMap(file -> text.getBytes("UTF-8"))
    val answers = new Answers(None)
    var asText  = 0
    val setting = environment(files, theme = "dark")
    val window  = fx(new MarkdownWindow(setting, answers.interaction, EditRequest(file, () => (), () => asText += 1)))
    val stage   = fx(new Stage())
    val root    = fx(FxRuntime.mountRootStage(stage, "README.md", 900, 700, environment = germanUi)(window))
    try
      eventually(s"the text did not load: ${answers.errors}")(asText > 0 || window.editor.isDefined)
      check(new Opened(window, setting, files, answers, () => fx(asText)))
    finally fx(if !window.isDisposed then Runtime.unmount(root))

  test("front matter is told from a rule at the start of the text"):
    assert(MarkdownText.of("---\ntitle: A\n---\n\n# B\n") == MarkdownText("---\ntitle: A\n---\n\n", "# B\n"))
    assert(MarkdownText.of("+++\na = 1\n+++\nText") == MarkdownText("+++\na = 1\n+++\n", "Text"))
    assert(MarkdownText.of("---\nno end\n").frontMatter.isEmpty)
    assert(MarkdownText.of("# A\n\n---\nb\n---\n").frontMatter.isEmpty)
    assert(MarkdownText.of("") == MarkdownText("", ""))
    assert(MarkdownText.of("---\n" + "x: 1\n" * 100000).frontMatter.isEmpty)

  test("a change is saved with the front matter and the line separator of the file; without one nothing is written"):
    val original = "---\r\ntitle: Über uns\r\n---\r\n\r\n# Titel\r\n\r\nText mit **fett**.\r\n"
    opened(original) { opened =>
      val before = opened.files(file)
      assert(!fx(opened.window.isModified), "opening must not count as a change")
      opened.save()
      Thread.sleep(200)
      assert(opened.files(file) eq before, "an unchanged file is not written")
      opened.typeAtStart("Neuer ")
      assert(fx(opened.window.isModified))
      opened.save()
      eventually(s"not saved: ${opened.errors}")(!opened.window.isModified)
      assert(opened.content.startsWith("---\r\ntitle: Über uns\r\n---\r\n\r\n# Neuer Titel\r\n"), opened.content)
      assert(opened.content.contains("**fett**"))
      assert(!opened.content.replace("\r\n", "").contains("\n"))
    }

  test("raw HTML shows as source, so that nothing of it is lost"):
    val text = "# Titel\n\n<details><summary>Mehr</summary>\nInhalt\n</details>\n\nEnde <!-- Notiz -->\n"
    opened(text) { opened =>
      eventually("the source is not shown")(opened.window.editor.get.sourceView.isDefined)
      assert(fx(opened.window.editor.get.value.get) == text)
      assert(!fx(opened.window.isModified))
    }

  test("a text with an embedded picture goes to the text editor"):
    opened("![x](data:image/png;base64,iVBORw0KGgo=)\n")(opened => assert(opened.asText == 1))

  test("a picture of the web shows the text as source and keeps its address"):
    val text = "![a](https://example.invalid/a.png)\n"
    opened(text) { opened =>
      eventually("the source is not shown")(opened.window.editor.get.sourceView.isDefined)
      fx(opened.window.editor.get.value.set("Neu " + text))
      opened.save()
      eventually("not saved")(!opened.window.isModified)
      assert(opened.content == "Neu " + text)
    }

  test("the editor follows the theme and keeps what was typed"):
    opened("# Titel\n\n- eins\n") { opened =>
      val editor = opened.window.editor.get
      assert(fx(editor.theme) == DocumentColors.markdown(light = false) && fx(editor.theme.isDark))
      opened.typeAtStart("Neuer ")
      fx(opened.settings.store.state.settings.get.general.get.theme.set("light"))
      assert(fx(editor.theme) == DocumentColors.markdown(light = true))
      assert(opened.window.editor.contains(editor) && fx(editor.value.get).startsWith("# Neuer Titel"))
      assert(fx(opened.window.isModified))
    }
