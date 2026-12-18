package com.anjunar.jcommander.document

import java.util.Locale

import com.anjunar.jcommander.ui.i18n.Languages
import com.anjunar.scalaee.ui.i18n.MessageCatalog
import ember.editor.actions.ActionText
import ember.editor.languages.EditorLanguage

/** Ember's own words in the languages of JCommander (§10.1); English where Ember does not speak one. */
object EmberLanguages:

  /** The ribbon, the dialogs and the status bar of Word documents. */
  def labels(locale: Locale): ActionText = EditorLanguage.text(locale.toLanguageTag)

  /** The program's messages with those of the Markdown field: its buttons, dialogs and refusals. */
  lazy val catalog: MessageCatalog =
    Languages.catalogWith(locale => EditorLanguage.of(locale.code).fold(Seq.empty)(_.messages))
