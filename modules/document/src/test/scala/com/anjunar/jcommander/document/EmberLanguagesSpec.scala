package com.anjunar.jcommander.document

import java.util.Locale

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.ui.i18n.{English, Languages}
import com.anjunar.scalaee.ui.i18n.RuntimeMessage
import ember.editor.actions.RibbonText
import ember.editor.control.EditorMessages

final class EmberLanguagesSpec extends AnyFunSuite:

  private def shown(message: RuntimeMessage, code: String): String =
    Languages.createRuntime(Some(code), EmberLanguages.catalog).resolveNow(message)

  test("Ember speaks every language of the program, in Word documents and in the Markdown field"):
    for language <- Languages.all if language != English do
      val code   = language.locale.code
      val labels = RibbonText.over(EmberLanguages.labels(Languages.javaLocale(language.locale)))
      for key <- Seq("bold", "ribbon-tab-insert", "tip.bold") do
        assert(labels(key) != RibbonText.English.getOrElse(key, "Bold"), s"$code: $key")
      for message <- Seq(EditorMessages.bulletList, EditorMessages.closeDialog, EditorMessages.uploading(2)) do
        assert(shown(message, code) != shown(message, "en"), s"$code: ${message.key.source}")

  test("English, and a language Ember does not speak, show Ember's English"):
    assert(EmberLanguages.labels(Locale.ENGLISH)("bold") == "Bold")
    assert(EmberLanguages.labels(Locale.forLanguageTag("fi"))("bold") == "Bold")
    assert(shown(EditorMessages.bulletList, "en") == "Bulleted list")

  test("a message of both is JCommander's"):
    val undo = EditorMessages.undo
    for language <- Languages.all if language != English do
      val own = language.entries.collectFirst { case (message, text) if message.key.fingerprint == undo.key.fingerprint => text }
      assert(own.contains(shown(undo, language.locale.code)), language.locale.code)
