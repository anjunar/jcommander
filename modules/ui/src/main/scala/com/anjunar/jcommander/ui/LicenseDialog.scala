package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.i18n.{I18nRuntime, RuntimeMessage, i18n}
import java.io.IOException
import java.time.LocalDate
import java.time.format.{DateTimeFormatter, FormatStyle}
import javafx.application.Platform
import javafx.event.ActionEvent
import javafx.scene.Node
import javafx.scene.control.{Alert, Button, ButtonBar, ButtonType, Dialog, Label, TextArea}
import javafx.scene.layout.{Region, VBox}
import scala.jdk.OptionConverters.*

import com.anjunar.jcommander.core.{LicenseDialog, LicenseService}
import com.anjunar.jcommander.domain.Message
import com.anjunar.jcommander.licensing.{LicenseProblem, LicenseSource, LicenseStatus}
import com.anjunar.jcommander.state.StateStore
import com.anjunar.jcommander.ui.i18n.{Languages, Texts}
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.resolveNow
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.ui.i18n.I18n.named
import com.anjunar.scalaee.ui.javafx.component.FxRuntime

/** The license dialog (§18): who JCommander is licensed to, or how long the trial lasts; a field for a license key
  * and the way to the shop. When the trial is over it is the only way in: closing it ends JCommander.
  */
@Singleton
class FxLicenseDialog(service: LicenseService, store: StateStore) extends LicenseDialog:
  private def language: I18nRuntime =
    Languages.createRuntime(Some(store.state.settings.get.general.get.locale.get))

  override def open(required: Boolean): Boolean =
    given I18nRuntime = language
    val dates = DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(Languages.javaLocale(summon[I18nRuntime].locale.get))
    def date(value: LocalDate): String = dates.format(value)

    val summary = styled(new VBox(4), "dialog-card")
    summary.setMaxWidth(Double.MaxValue)
    summary.getChildren.setAll(describe(service.status.get, date)*)

    val key = styled(new TextArea, "mono", "license-key")
    key.setWrapText(true)
    key.setPrefRowCount(4)
    key.setPromptText(i18n"Paste the license key from your purchase here.".resolveNow)
    val error = styled(wrapping(""), "error-text")
    def showError(text: Option[String]): Unit =
      error.setText(text.getOrElse(""))
      error.setVisible(text.isDefined)
      error.setManaged(text.isDefined)
    val licensed = service.status.get.isInstanceOf[LicenseStatus.Licensed]
    showError(if licensed then None else service.problem.get.map(problem(_, date)))

    val build = service.build
    val version = styled(
      wrapping(i18n"Version ${named("version", build.version)} · build ${named("build", s"${build.commit}.${build.built}")}".resolveNow),
      "muted",
      "dialog-hint"
    )

    val content = new VBox(10)
    content.setFillWidth(true)
    content.getChildren.addAll(summary, styled(label(i18n"License key".resolveNow), "section-title"), key, error, version)

    val activate = new ButtonType(i18n"Activate".resolveNow, ButtonBar.ButtonData.OK_DONE)
    val buy = service.purchaseUrl.map(_ => new ButtonType(i18n"Buy license".resolveNow, ButtonBar.ButtonData.OTHER))
    val close = new ButtonType((if required then i18n"Quit" else i18n"Close").resolveNow, ButtonBar.ButtonData.CANCEL_CLOSE)

    val dialog = new Dialog[ButtonType]
    val pane = dialog.getDialogPane
    pane.setContent(content)
    pane.setPrefWidth(540)
    pane.getButtonTypes.setAll((Seq(activate) ++ buy ++ Seq(close))*)
    val activateButton = pane.lookupButton(activate).asInstanceOf[Button]
    activateButton.disableProperty().bind(key.textProperty().map[java.lang.Boolean](_.isBlank))
    var activatedFor = Option.empty[String]
    // The dialog stays open on a key that does not count, so that it can be corrected.
    activateButton.addEventFilter(
      ActionEvent.ACTION,
      (event: ActionEvent) =>
        try
          service.activate(key.getText) match
            case Right(license) => activatedFor = Some(license.name)
            case Left(reason) =>
              showError(Some(problem(reason, date)))
              event.consume()
        catch
          case failure: IOException =>
            showError(Some(Texts.of(Message.of("error.io", "detail" -> failure.getMessage)).resolveNow))
            event.consume()
    )
    for (button, url) <- buy.zip(service.purchaseUrl) do
      pane.lookupButton(button).addEventFilter(
        ActionEvent.ACTION,
        (event: ActionEvent) =>
          event.consume()
          FxRuntime.hostServices.foreach(_.showDocument(url))
      )
    dialog.setOnShown(_ => Platform.runLater(() => key.requestFocus()))
    DialogChrome.prepare(dialog, Texts.command("app.license").resolveNow)
    dialog.showAndWait().toScala
    activatedFor.foreach(name => thank(name))
    service.status.get.usable

  /** What the status says, line by line, in the card at the top. */
  private def describe(status: LicenseStatus, date: LocalDate => String)(using I18nRuntime): Seq[Node] =
    status match
      case LicenseStatus.Licensed(license, source) =>
        Seq(styled(wrapping(i18n"Licensed to ${named("name", license.name)}".resolveNow), "dialog-strong")) ++
          Option(license.email).filter(_.nonEmpty).map(mail => wrapping(mail)).toSeq ++
          Seq(styled(wrapping(i18n"License number: ${named("id", license.id)}".resolveNow), "muted")) ++
          license.expires.map(last => wrapping(i18n"Valid until ${named("date", date(last))}".resolveNow)).toSeq ++
          Option.when(source == LicenseSource.Build)(
            styled(wrapping(i18n"This copy was built for this license.".resolveNow), "muted")
          ).toSeq
      case LicenseStatus.Trial(days, ends) =>
        Seq(
          styled(wrapping(i18n"Trial version: ${named("days", days)} days left".resolveNow), "dialog-strong"),
          styled(wrapping(i18n"The trial ends on ${named("date", date(ends))}.".resolveNow), "dialog-text")
        )
      case LicenseStatus.Expired(_) =>
        Seq(
          styled(
            wrapping(i18n"The trial period has ended. Enter a license key to keep using JCommander.".resolveNow),
            "dialog-strong"
          )
        )

  private def problem(reason: LicenseProblem, date: LocalDate => String)(using I18nRuntime): String =
    val message: RuntimeMessage = reason match
      case LicenseProblem.Invalid     => i18n"This is not a valid license key."
      case LicenseProblem.Expired(on) => i18n"This license expired on ${named("date", date(on))}."
      case LicenseProblem.Revoked     => i18n"This license key has been revoked."
    message.resolveNow

  private def thank(name: String)(using I18nRuntime): Unit =
    val text = i18n"Thank you! JCommander is now licensed to ${named("name", name)}.".resolveNow
    val alert = new Alert(Alert.AlertType.INFORMATION, text, new ButtonType(i18n"OK".resolveNow, ButtonBar.ButtonData.OK_DONE))
    DialogChrome.prepare(alert, Texts.command("app.license").resolveNow)
    alert.getDialogPane.setContent(styled(wrapping(text), "dialog-text"))
    alert.getDialogPane.setPrefWidth(440)
    alert.showAndWait()

  private def styled[N <: Node](node: N, classes: String*): N =
    node.getStyleClass.addAll(classes*)
    node

  private def label(value: String): Label =
    val label = new Label(value)
    label.setMinWidth(Region.USE_PREF_SIZE)
    label

  private def wrapping(value: String): Label =
    val label = new Label(value)
    label.setWrapText(true)
    label.setMaxWidth(Double.MaxValue)
    label
