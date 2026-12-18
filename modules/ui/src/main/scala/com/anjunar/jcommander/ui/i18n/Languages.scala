package com.anjunar.jcommander.ui.i18n

import com.anjunar.jcommander.state.GeneralSettings
import com.anjunar.scalaee.ui.i18n.{I18nConfig, I18nLocale, I18nResolver, I18nRuntime, MessageCatalog, PluralRule, RuntimeMessage}
import java.util.Locale


/** The UI languages JCommander offers, and the runtime that switches between them. */
object Languages:

  /** Every language, English first, then by script and name. Add a new [[Translation]] here, and its language to
    * `nativeImageLocales` in build.sbt so that the native image carries its date and number formats.
    */
  val all: Seq[Translation] = Seq(
    English,
    German,
    Spanish,
    French,
    Italian,
    Dutch,
    Polish,
    Portuguese,
    Swedish,
    Turkish,
    Czech,
    Russian,
    Ukrainian,
    Japanese,
    Korean,
    ChineseSimplified
  )

  val supported: Seq[I18nLocale] = all.map(_.locale)

  val catalog: MessageCatalog = MessageCatalog.translations(all.map(language => language.locale -> language.entries)*)

  /** JCommander's messages with those a component of the program brings along, by language. Where both have a message,
    * JCommander's translations stay.
    */
  def catalogWith(component: I18nLocale => Seq[(RuntimeMessage, String)]): MessageCatalog =
    MessageCatalog.translations(supported.map(locale => locale -> component(locale))*) ++ catalog

  /** How a language picks the form of a `{count|…|…}` placeholder. Slavic languages have three forms: Russian and
    * Ukrainian `{n|one|few|many}` (1, 21 · 2–4, 22–24 · 0, 5–20, 25 …), Polish `{n|one|few|many}` (1 · 2–4, 22–24 ·
    * 0, 5–21 …), Czech `{n|one|few|other}` (1 · 2–4 · 0, 5 …). Japanese, Korean and Chinese have one form.
    */
  val pluralRule: I18nLocale => PluralRule = locale =>
    locale.code.takeWhile(_ != '-').toLowerCase(Locale.ROOT) match
      case "ru" | "uk" => EastSlavicRule
      case "pl"        => PolishRule
      case "cs" | "sk" => WestSlavicRule
      case "ja" | "ko" | "zh" => (_, _) => 0
      case _           => PluralRule.forLocale(locale)

  private def wholeNumber(count: BigDecimal): Option[BigInt] =
    if count.isWhole && count >= 0 then Some(count.toBigInt) else None

  private val EastSlavicRule: PluralRule = (count, forms) =>
    if forms < 3 then PluralRule.OneOther.formIndex(count, forms)
    else
      wholeNumber(count).fold(1) { n =>
        val (ten, hundred) = ((n % 10).toInt, (n % 100).toInt)
        if ten == 1 && hundred != 11 then 0
        else if ten >= 2 && ten <= 4 && (hundred < 12 || hundred > 14) then 1
        else 2
      }

  private val PolishRule: PluralRule = (count, forms) =>
    if forms < 3 then PluralRule.OneOther.formIndex(count, forms)
    else
      wholeNumber(count).fold(1) { n =>
        val (ten, hundred) = ((n % 10).toInt, (n % 100).toInt)
        if n == 1 then 0
        else if ten >= 2 && ten <= 4 && (hundred < 12 || hundred > 14) then 1
        else 2
      }

  private val WestSlavicRule: PluralRule = (count, forms) =>
    if forms < 3 then PluralRule.OneOther.formIndex(count, forms)
    else
      wholeNumber(count).fold(1) { n =>
        if n == 1 then 0 else if n >= 2 && n <= 4 then 1 else 2
      }

  /** The language of a `locale` setting: the system's for "system", else the supported language with this code
    * (case ignored, a region of the same language standing in), else English.
    */
  def localeFor(code: String | Null): I18nLocale =
    if GeneralSettings.followsSystem(code) then systemLocale
    else matching(Locale.forLanguageTag(code)).getOrElse(English.locale)

  /** The supported language closest to the system's display language, else English. */
  def systemLocale: I18nLocale =
    matching(Locale.getDefault(Locale.Category.DISPLAY)).getOrElse(English.locale)

  def nameOf(locale: I18nLocale): String =
    all.find(_.locale == locale).fold(locale.code)(_.languageName)

  /** Java's locale for formatting dates and numbers in the given language: the system's formats where the system
    * speaks that language (keeping its region), else the language's own.
    */
  def javaLocale(locale: I18nLocale): Locale =
    val system = Locale.getDefault(Locale.Category.FORMAT)
    if matching(system).contains(locale) then system else Locale.forLanguageTag(locale.code)

  /** Starts in the language of the setting, by default the system's. */
  def createRuntime(savedCode: Option[String], messages: MessageCatalog = catalog): I18nRuntime =
    val config = I18nConfig(new I18nResolver(messages, pluralRule), supported, English.locale)
    I18nRuntime.managed(config, localeFor(savedCode.orNull))

  /** The supported language for a Java locale: the same tag, else the same language; Chinese only where it is
    * written in simplified characters (mainland China, Singapore), so that Taiwan and Hong Kong keep English.
    */
  private[i18n] def matching(wanted: Locale): Option[I18nLocale] =
    val language = wanted.getLanguage
    if language.isEmpty then None
    else
      supported.find(_.code.equalsIgnoreCase(wanted.toLanguageTag)).orElse {
        if language == "zh" then
          val simplified = wanted.getScript == "Hans" ||
            (wanted.getScript.isEmpty && Set("", "CN", "SG").contains(wanted.getCountry))
          Option.when(simplified)(ChineseSimplified.locale)
        else supported.find(locale => Locale.forLanguageTag(locale.code).getLanguage == language)
      }
