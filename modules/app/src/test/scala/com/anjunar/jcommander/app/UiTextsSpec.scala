package com.anjunar.jcommander.app

import com.anjunar.scalaee.ui.i18n.{I18nLocale, I18nRuntime, RuntimeMessage}
import java.nio.file.Files
import java.util.Locale
import scala.util.Using

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.core.{CommandRegistry, JobState}
import com.anjunar.jcommander.domain.{CompareStatus, DecisionScope, Message, OperationAction, PlatformMode, SyncAction, SyncDirection, VfsError, VolumeKind}
import com.anjunar.jcommander.presentation.{ChecksumState, ModifiedRange}
import com.anjunar.jcommander.state.{GeneralSettings, StartupConfig}
import com.anjunar.jcommander.ui.i18n.{ChineseSimplified, English, French, German, Japanese, Languages, Portuguese, Russian, Texts}
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.resolveNow
import com.anjunar.scalaee.cdi.se.SeContainerInitializer

final class UiTextsSpec extends AnyFunSuite:

  private def translated(message: RuntimeMessage, locale: I18nLocale = German.locale): Boolean =
    Languages.catalog.entryFor(message.key).exists(_.value.at(locale).isDefined)

  test("every @Command has a title, translated into German"):
    val dir = Files.createTempDirectory("jcommander-texts")
    val config = dir.resolve("config.json")
    StartupConfig.install(StartupConfig.parseArgs(Vector("--config", config.toString)))
    try
      val ids = Using.resource(SeContainerInitializer().initialize())(_.select[CommandRegistry].get.commandIds)
      assert(ids.nonEmpty)
      val untitled = ids.filter(id => Texts.commandTitle(id).isEmpty)
      assert(untitled.isEmpty, s"Commands without a title in Texts.commandTitle: ${untitled.mkString(", ")}")
      val untranslated = ids.filterNot(id => translated(Texts.command(id)) && translated(Texts.bar(id)))
      assert(untranslated.isEmpty, s"Command titles without German: ${untranslated.mkString(", ")}")
    finally Seq(config, dir).foreach(Files.deleteIfExists)

  test("names of enum values and domain messages are translated into German"):
    val enums =
      JobState.values.map(Texts.jobState) ++ VolumeKind.values.map(Texts.volumeKind) ++
        ModifiedRange.values.map(Texts.modifiedRange) ++ PlatformMode.values.map(Texts.platformMode) ++
        OperationAction.values.map(Texts.operationAction) ++ DecisionScope.values.map(Texts.decisionScope) ++
        CompareStatus.values.map(Texts.compareStatus) ++ SyncAction.values.map(Texts.syncAction) ++
        SyncDirection.values.map(Texts.syncDirection) ++ ChecksumState.values.map(Texts.checksumState) ++
        Seq("system", "light", "dark").map(Texts.theme) ++
        Seq("name", "extension", "date", "size", "attributes", "location").map(Texts.column)
    val errors = Seq(
      VfsError.NotFound("p"), VfsError.AccessDenied("p"), VfsError.AlreadyExists("p"), VfsError.NotDirectory("p"),
      VfsError.DirectoryNotEmpty("p"), VfsError.NoSpace("p"), VfsError.InUse("p"), VfsError.InvalidName("n"),
      VfsError.SameFile("p"), VfsError.WithinSource("p"), VfsError.ConnectionLost("d"), VfsError.AuthFailed("d"),
      VfsError.Unsupported("o"), VfsError.Cancelled, VfsError.IoFailure("d")
    ).map(error => Texts.of(error.toMessage))
    val features = Seq(
      "compare.hint", "compare.running", "compare.done", "compare.identical", "compare.stopped", "compare.syncing",
      "compare.invalidFolder", "compare.sameFolder", "compare.summary", "compare.confirmTrash", "compare.confirmDelete",
      "compare.virtual", "compare.same", "compare.marked",
      "rename.oneFolder", "rename.unclosed", "rename.unknownPlaceholder", "rename.invalidRegex", "rename.invalidCounter",
      "rename.loading", "rename.problems", "rename.summary",
      "mark.byPatternTitle", "mark.unmarkByPatternTitle", "mark.patternPrompt", "mark.emptyPattern", "mark.invalidPattern",
      "mark.noMatch",
      "diff.loading", "diff.identical", "diff.summary", "diff.tooLarge", "diff.binary", "diff.choose",
      "checksum.nothing", "checksum.chooseList", "checksum.running", "checksum.stopped", "checksum.saved",
      "checksum.emptyList", "checksum.allGood", "checksum.verified", "checksum.invalidHash", "checksum.match",
      "checksum.noMatch", "checksum.someFailed", "checksum.done", "checksum.unknownAlgorithm", "checksum.saveTitle",
      "checksum.saveName", "checksum.replace",
      "tool.noProgram", "tool.unclosedQuote", "tool.notLocal", "tool.notLocalFile", "tool.noFile", "tool.started",
      "tool.failed", "tool.none", "tool.noName", "tool.noProgramFor", "tool.sameKey",
      "undo.nothing", "undo.trashUnsupported", "undo.started",
      "secret.password", "secret.passphrase", "secret.accessKey", "secret.archive", "hostKey.unknown", "hostKey.changed",
      "certificate.unknown", "certificate.changed"
    ).map(key => Texts.of(Message.of(key)))
    val missing = (enums ++ errors ++ features).filterNot(translated(_)).map(_.key.source)
    assert(missing.isEmpty, s"Without German: ${missing.mkString(", ")}")

  test("domain messages resolve with their arguments, and unknown keys show as they are"):
    given runtime: I18nRuntime = Languages.createRuntime(Some("de"))
    assert(Texts.of(Message.of("error.notFound", "path" -> "/tmp/x")).resolveNow == "Pfad nicht gefunden: /tmp/x")
    assert(Texts.of(Message.of("panel.entryCount", "count" -> 3, "marked" -> 1)).resolveNow == "Einträge: 3 · markiert: 1")
    assert(Texts.of(Message.of("command.tab.new")).resolveNow == "Neuer Tab")
    assert(Texts.of(Message.of("something.unknown")).resolveNow == "something.unknown")
    runtime.setLocale(Languages.localeFor("EN"))
    assert(Texts.of(Message.of("operation.confirmTrash", "count" -> 2)).resolveNow == "Move 2 entries to the trash?")
    assert(Texts.of(Message.of("operation.confirmTrash", "count" -> 1)).resolveNow == "Move 1 entry to the trash?")
    runtime.setLocale(Languages.localeFor("de"))
    assert(Texts.of(Message.of("operation.confirmTrash", "count" -> 1)).resolveNow == "1 Eintrag in den Papierkorb verschieben?")
    assert(Texts.of(Message.of("operation.confirmDelete", "count" -> 3)).resolveNow == "3 Einträge endgültig löschen?")
    assert(Texts.of(Message.of("operation.confirmTrashOne", "name" -> "a.txt")).resolveNow == "„a.txt“ in den Papierkorb verschieben?")

  test("the language list starts with English and finds languages by code"):
    assert(Languages.supported.head == I18nLocale.En)
    assert(Languages.supported.contains(I18nLocale.De))
    assert(Languages.localeFor("DE") == I18nLocale.De)
    assert(Languages.localeFor("xx") == I18nLocale.En)
    assert(Languages.nameOf(I18nLocale.De) == "Deutsch")
    assert(Languages.supported.distinct == Languages.supported)
    assert(Languages.all.map(_.languageName).distinct.size == Languages.all.size)
    // A region of the same language stands in; Chinese only in simplified characters.
    assert(Languages.localeFor("pt-PT") == Portuguese.locale)
    assert(Languages.localeFor("fr-CA") == French.locale)
    assert(Languages.localeFor("zh-CN") == ChineseSimplified.locale)
    assert(Languages.localeFor("zh-Hans-SG") == ChineseSimplified.locale)
    assert(Languages.localeFor("zh-TW") == I18nLocale.En)

  /** Placeholders of a translated pattern: name -> its word forms (empty for a plain `{name}`). */
  private def placeholders(pattern: String): Seq[(String, Seq[String])] =
    """\{([A-Za-z]\w*)(?:\|([^{}]*))?\}""".r
      .findAllMatchIn(pattern)
      .map(m => m.group(1) -> Option(m.group(2)).fold(Seq.empty[String])(_.split("\\|", -1).toSeq))
      .toSeq

  private def keyOf(message: RuntimeMessage) = message.key.source -> message.key.context

  test("every language translates every message, with the placeholders of its English source"):
    val wanted = German.entries.map(entry => keyOf(entry._1)).toSet
    for language <- Languages.all if language != English do
      val code = language.locale.code
      val keys = language.entries.map(entry => keyOf(entry._1))
      assert(keys.distinct.size == keys.size, s"$code lists a message twice")
      val missing = wanted -- keys
      assert(missing.isEmpty, s"$code misses: ${missing.map(_._1).mkString(" | ")}")
      val extra = keys.toSet -- wanted
      assert(extra.isEmpty, s"$code has messages German does not translate: ${extra.map(_._1).mkString(" | ")}")
      val threeForms = Set("ru", "uk", "pl", "cs").contains(code)
      for (message, pattern) <- language.entries do
        assert(pattern.trim.nonEmpty, s"$code: empty translation of '${message.key.source}'")
        val used = placeholders(pattern)
        assert(
          used.map(_._1).toSet == message.key.placeholders.toSet,
          s"$code: '$pattern' does not use the placeholders ${message.key.placeholders.mkString(", ")} of '${message.key.source}'"
        )
        for (name, forms) <- used if forms.nonEmpty do
          val expected = if threeForms then 3 else 2
          assert(forms.size == expected, s"$code: {$name} in '$pattern' needs $expected word forms")
          assert(forms.forall(_.trim.nonEmpty), s"$code: an empty word form in '$pattern'")

  test("Slavic languages pick one of three word forms by the count"):
    given runtime: I18nRuntime = Languages.createRuntime(Some("ru"))
    def trash(count: Int) = Texts.of(Message.of("operation.confirmTrash", "count" -> count)).resolveNow
    assert(trash(1) == "Переместить 1 элемент в корзину?")
    assert(trash(3) == "Переместить 3 элемента в корзину?")
    assert(trash(5) == "Переместить 5 элементов в корзину?")
    assert(trash(12) == "Переместить 12 элементов в корзину?")
    assert(trash(21) == "Переместить 21 элемент в корзину?")
    assert(trash(24) == "Переместить 24 элемента в корзину?")
    runtime.setLocale(Languages.localeFor("pl"))
    assert(trash(1) == "Przenieść 1 element do kosza?")
    assert(trash(4) == "Przenieść 4 elementy do kosza?")
    assert(trash(21) == "Przenieść 21 elementów do kosza?")
    assert(trash(22) == "Przenieść 22 elementy do kosza?")
    runtime.setLocale(Languages.localeFor("cs"))
    assert(trash(1) == "Přesunout 1 položku do koše?")
    assert(trash(2) == "Přesunout 2 položky do koše?")
    assert(trash(5) == "Přesunout 5 položek do koše?")
    runtime.setLocale(Languages.localeFor("ja"))
    assert(trash(1) == "1 項目をごみ箱に移動しますか?")
    assert(trash(7) == "7 項目をごみ箱に移動しますか?")
    runtime.setLocale(Languages.localeFor("fr"))
    assert(Texts.of(Message.of("command.tab.new")).resolveNow != "New tab")

  test("the setting \"system\" follows the display language of the system"):
    val display = Locale.getDefault(Locale.Category.DISPLAY)
    val format  = Locale.getDefault(Locale.Category.FORMAT)
    try
      Locale.setDefault(Locale.Category.DISPLAY, Locale.forLanguageTag("ru-RU"))
      Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("de-AT"))
      assert(Languages.systemLocale == Russian.locale)
      assert(Languages.localeFor(GeneralSettings.SystemLocale) == Russian.locale)
      assert(Languages.localeFor(null) == Russian.locale)
      assert(GeneralSettings.formatLocale(GeneralSettings.SystemLocale) == Locale.forLanguageTag("de-AT"))
      assert(GeneralSettings.formatLocale("de") == Locale.forLanguageTag("de-AT"))
      assert(GeneralSettings.formatLocale("fr") == Locale.FRENCH)
      assert(Languages.javaLocale(German.locale) == Locale.forLanguageTag("de-AT"))
      assert(Languages.javaLocale(Japanese.locale) == Locale.JAPANESE)
      Locale.setDefault(Locale.Category.DISPLAY, Locale.forLanguageTag("zh-TW"))
      assert(Languages.systemLocale == I18nLocale.En)
      Locale.setDefault(Locale.Category.DISPLAY, Locale.forLanguageTag("zh-CN"))
      assert(Languages.systemLocale == ChineseSimplified.locale)
    finally
      Locale.setDefault(Locale.Category.DISPLAY, display)
      Locale.setDefault(Locale.Category.FORMAT, format)

  test("the native image carries the date and number formats of every UI language"):
    val included = Option(System.getProperty("jcommander.nativeImageLocales"))
    assume(included.isDefined, "set by build.sbt for the tests of the app")
    val locales = included.get.split(',').map(_.trim).toSet
    val missing = Languages.supported.map(locale => Locale.forLanguageTag(locale.code).getLanguage).filterNot(locales)
    assert(missing.isEmpty, s"Add to nativeImageLocales in build.sbt: ${missing.mkString(", ")}")
