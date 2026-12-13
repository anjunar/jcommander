package com.anjunar.jcommander.ui.i18n

import com.anjunar.scalaee.property.javafx.{asObservable, FxScope}
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, RuntimeMessage}
import javafx.beans.property.ReadOnlyStringWrapper
import javafx.beans.value.ObservableValue

/** Messages resolved in a runtime that the code names. Inside a component tree a message resolves through the component
  * in scope, in its root's runtime (Scala EE UI 9.1); the plain JavaFX dialogs and the helpers they share hold the
  * window's runtime as a given instead, as scala-jfx's i18n did everywhere.
  */
object RuntimeTexts:
  extension (message: RuntimeMessage)(using runtime: I18nRuntime)
    def resolveNow: String = runtime.resolveNow(message)
    def text(using FxScope): ObservableValue[String] = runtime.text(message).asObservable

  /** Text that needs no translation, such as a command line. Not a message, because a message cannot be empty
    * (`I18n.literal("")` throws).
    */
  def fixedText(value: String): ObservableValue[String] = new ReadOnlyStringWrapper(value).getReadOnlyProperty

  /** A label with nothing to say. */
  def noText: ObservableValue[String] = fixedText("")
