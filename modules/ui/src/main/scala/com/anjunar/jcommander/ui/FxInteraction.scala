package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.i18n.{I18nRuntime, RuntimeMessage, i18n}
import java.time.ZoneId
import java.time.format.{DateTimeFormatter, FormatStyle}
import java.util.Locale
import javafx.application.Platform
import javafx.geometry.{Insets, Pos}
import javafx.scene.Node
import javafx.scene.control.{
  PasswordField,
  Spinner,
  Alert,
  Button,
  ButtonBar,
  ButtonType,
  CheckBox,
  ChoiceBox,
  ComboBox,
  Dialog,
  Label,
  ListCell,
  ListView,
  ProgressBar,
  RadioButton,
  TextField,
  ToggleGroup
}
import javafx.scene.input.{KeyCode, MouseButton}
import javafx.scene.layout.{GridPane, HBox, Priority, Region, StackPane, VBox}
import javafx.stage.Window
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.presentation.RowFormatting
import com.anjunar.jcommander.core.{DesktopPresence, PointerPosition, RemoteCommands, RemoteConnectChoice, RemoteConnectDialog}
import com.anjunar.jcommander.spi.{
  EntryProperties,
  FavoriteChoice,
  HostKeyDecision,
  HostKeyQuestion,
  Interaction,
  RemoteAuth,
  RootChoice,
  SecretAnswer,
  SecretKind,
  SecretRequest,
  ServerInfo,
  SettingsEdit,
  VolumeInfo
}
import com.anjunar.jcommander.state.{GeneralSettings, RemoteProfile}
import com.anjunar.jcommander.state.StateStore
import com.anjunar.jcommander.ui.i18n.{Languages, Texts}
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.{resolveNow, text}
import com.anjunar.scalaee.ui.javafx.control.dialog.DialogHeader
import com.anjunar.scalaee.ui.i18n.I18n.named
import com.anjunar.scalaee.ui.javafx.stage.{PopoverPlacement, PopoverWindow, WindowHeaderBar}
import com.anjunar.scalaee.cdi.inject.Singleton

/** Frame shared by all JavaFX dialogs: the window header with the title instead of the native title
  * bar, the buttons in the desktop's order, the focused window as owner and its stylesheets and theme.
  *
  * Where the native title bar stays (Linux, §3.8), it already carries the title: the header is then
  * left out of the pane, and only handed back so that callers can still fill it.
  */
private[ui] object DialogChrome:
  def prepare(dialog: Dialog[?], title: String): WindowHeaderBar =
    dialog.setTitle(title)
    dialog.setHeaderText(null)
    dialog.setGraphic(null)
    dialog.getDialogPane.getStyleClass.add("jc-dialog")
    val header = DialogHeader.install(dialog)
    if !header.native then
      dialog.getDialogPane.setHeader(null)
      dialog.getDialogPane.getStyleClass.add("native-title")
    DesktopConventions.applyButtonOrder(dialog)
    Window.getWindows.asScala.find(_.isFocused).foreach { owner =>
      dialog.initOwner(owner)
      dialog.getDialogPane.getStylesheets.setAll(owner.getScene.getStylesheets)
      // The system close button picks its colours from the scene fill.
      Option(dialog.getDialogPane.getScene).foreach(_.setFill(CommanderTheme.canvas(CommanderTheme.isLight(owner.getScene))))
    }
    header

/** JavaFX implementation of the dialog port, laid out after the design canvas (§6.4). Dialogs carry
  * the shared window header (title, system close button) instead of the native title bar.
  */
@Singleton
class FxInteraction(store: StateStore, anchors: PanelAnchors) extends Interaction, RemoteConnectDialog:
  private def language: I18nRuntime =
    Languages.createRuntime(Some(store.state.settings.get.general.get.locale.get))

  private def javaLocale(using rt: I18nRuntime): Locale =
    Languages.javaLocale(rt.locale.get)

  private def prepare[A](dialog: Dialog[A], title: String): Dialog[A] =
    DialogChrome.prepare(dialog, title)
    dialog

  private def button(title: RuntimeMessage, data: ButtonBar.ButtonData)(using I18nRuntime): ButtonType =
    new ButtonType(title.resolveNow, data)

  // --- small building blocks -------------------------------------------------------------------

  private def styled[N <: Node](node: N, classes: String*): N =
    node.getStyleClass.addAll(classes*)
    node

  private def text(value: String, classes: String*): Label =
    val label = styled(new Label(value), classes*)
    label.setMinWidth(Region.USE_PREF_SIZE)
    label

  private def wrapping(value: String, classes: String*): Label =
    val label = styled(new Label(value), classes*)
    label.setWrapText(true)
    label.setMaxWidth(Double.MaxValue)
    label


  private def card(children: Node*): VBox =
    val box = styled(new VBox(4, children*), "dialog-card")
    box.setMaxWidth(Double.MaxValue)
    box

  private def column(spacing: Double, children: Node*): VBox =
    val box = new VBox(spacing, children*)
    box.setFillWidth(true)
    box

  private def spacer(): Region =
    val region = new Region
    HBox.setHgrow(region, Priority.ALWAYS)
    region

  private final class Choice[A](label: String, val value: A):
    override def toString: String = label

  private def radios[A](choices: Seq[Choice[A]], selected: A): (VBox, ToggleGroup) =
    val group = new ToggleGroup
    val box = styled(new VBox(5), "radio-list")
    choices.foreach { choice =>
      val radio = new RadioButton(choice.toString)
      radio.setUserData(choice.value)
      radio.setToggleGroup(group)
      radio.setSelected(choice.value == selected)
      box.getChildren.add(radio)
    }
    (box, group)

  private def selectedValue[A](group: ToggleGroup, fallback: A): A =
    Option(group.getSelectedToggle).map(_.getUserData.asInstanceOf[A]).getOrElse(fallback)

  private def formatDate(instant: Option[java.time.Instant])(using I18nRuntime): String =
    instant.fold("–") { value =>
      DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(javaLocale)
        .withZone(ZoneId.systemDefault()).format(value)
    }

  private def routeName(root: RootRef)(using I18nRuntime): String = root match
    case RootRef.Local                  => i18n"local".resolveNow
    case RootRef.Remote(scheme, profile) => s"${scheme.toUpperCase(Locale.ROOT)} · $profile"
    case RootRef.Archive(_)             => i18n"archive".resolveNow
    case RootRef.Virtual(kind, _)       => Texts.virtualRoot(kind).resolveNow

  // --- simple messages -------------------------------------------------------------------------

  private def alert(kind: Alert.AlertType, title: Message, detail: Message): Boolean =
    given I18nRuntime = language
    // A confirmation names its action on the button ("Delete", "Quit") instead of a bare "OK".
    val ok =
      if kind == Alert.AlertType.CONFIRMATION then button(Texts.of(title), ButtonBar.ButtonData.OK_DONE)
      else button(i18n"OK", ButtonBar.ButtonData.OK_DONE)
    val detailText = Texts.of(detail).resolveNow
    val dialog = new Alert(kind, detailText, ok)
    if kind == Alert.AlertType.CONFIRMATION then
      dialog.getButtonTypes.add(button(i18n"Cancel", ButtonBar.ButtonData.CANCEL_CLOSE))
    val shown = prepare(dialog, Texts.of(title).resolveNow)
    shown.getDialogPane.setContent(column(10, wrapping(detailText, "dialog-text")))
    shown.getDialogPane.setPrefWidth(440)
    shown.showAndWait().toScala.contains(ok)

  override def showError(title: Message, detail: Message): Unit =
    alert(Alert.AlertType.ERROR, title, detail)

  override def showInfo(title: Message, detail: Message): Unit =
    alert(Alert.AlertType.INFORMATION, title, detail)

  override def confirm(title: Message, prompt: Message): Boolean =
    alert(Alert.AlertType.CONFIRMATION, title, prompt)

  override def showProperties(properties: EntryProperties): Option[String] =
    given I18nRuntime = language
    val facts = new GridPane
    facts.getStyleClass.add("properties-grid")
    facts.setHgap(18)
    facts.setVgap(6)
    properties.facts.zipWithIndex.foreach { case ((id, value), row) =>
      val caption = text(InfoFacts.title(id).resolveNow, "muted")
      // Values can be selected and copied, but not edited.
      val field = styled(new TextField(Texts.of(value).resolveNow), "properties-value")
      field.setEditable(false)
      field.setFocusTraversable(false)
      facts.addRow(row, caption, field)
      GridPane.setHgrow(field, Priority.ALWAYS)
    }
    val editor = properties.permissions.map(PermissionsEditor(_))
    val content = column(16, (facts +: editor.map(_.node).toSeq)*)
    val dialog = new Dialog[String]
    dialog.getDialogPane.setContent(content)
    dialog.getDialogPane.setPrefWidth(520)
    editor match
      case Some(permissions) =>
        val apply = button(i18n"Apply", ButtonBar.ButtonData.OK_DONE)
        dialog.getDialogPane.getButtonTypes.setAll(apply, button(i18n"Close", ButtonBar.ButtonData.CANCEL_CLOSE))
        dialog.setResultConverter(result => if result == apply then permissions.value else null)
      case None =>
        dialog.getDialogPane.getButtonTypes.setAll(button(i18n"Close", ButtonBar.ButtonData.CANCEL_CLOSE))
        dialog.setResultConverter(_ => null)
    prepare(dialog, s"${Texts.command("file.properties").resolveNow} – ${properties.name}").showAndWait().toScala

  /** Read, write and execute for owner, group and others, as check boxes, with the octal value. */
  private final class PermissionsEditor(initial: String)(using I18nRuntime):
    private val boxes = Vector.tabulate(9) { index =>
      val box = new CheckBox
      box.setSelected(initial.lift(index).exists(_ != '-'))
      box
    }
    private val octal = text("", "mono", "muted")

    def value: String =
      boxes.zipWithIndex.map((box, index) => if box.isSelected then "rwx".charAt(index % 3) else '-').mkString

    val node: VBox =
      val grid = new GridPane
      grid.getStyleClass.add("permissions-grid")
      grid.setHgap(18)
      grid.setVgap(4)
      grid.addRow(0, new Region, text(i18n"Read".resolveNow, "muted"), text(i18n"Write".resolveNow, "muted"), text(i18n"Execute".resolveNow, "muted"))
      Seq(i18n"Owner", i18n"Group", i18n"Others").zipWithIndex.foreach { (who, row) =>
        grid.addRow(row + 1, (text(who.resolveNow) +: boxes.slice(row * 3, row * 3 + 3))*)
      }
      def update(): Unit = octal.setText(s"$value  (${com.anjunar.jcommander.core.EntryPropertiesReader.octal(value)})")
      boxes.foreach(_.selectedProperty().addListener((_, _, _) => update()))
      update()
      column(6, text(InfoFacts.title("permissions").resolveNow, "dialog-caption"), grid, octal)

  override def choose(title: Message, prompt: Message, details: Seq[Message], answers: Seq[Message]): Option[Int] =
    given I18nRuntime = language
    val dialog  = new Dialog[Integer]
    val pane    = dialog.getDialogPane
    val buttons = answers.map(answer => button(Texts.of(answer), ButtonBar.ButtonData.OTHER))
    val list    = details.map(detail => wrapping("• " + Texts.of(detail).resolveNow, "dialog-text"))
    pane.setContent(column(6, (wrapping(Texts.of(prompt).resolveNow, "dialog-text") +: list)*))
    pane.setPrefWidth(480)
    pane.getButtonTypes.setAll((buttons :+ button(i18n"Cancel", ButtonBar.ButtonData.CANCEL_CLOSE))*)
    dialog.setResultConverter(result => buttons.indexOf(result) match
      case -1    => null
      case index => Integer.valueOf(index)
    )
    prepare(dialog, Texts.of(title).resolveNow).showAndWait().toScala.map(_.intValue)

  override def askText(title: Message, prompt: Message, initial: String): Option[String] =
    given I18nRuntime = language
    // The prompt above a field as wide as the dialog, so that long names and paths fit.
    val field = new TextField(initial)
    val dialog = new Dialog[String]
    val pane = dialog.getDialogPane
    pane.setContent(column(6, text(Texts.of(prompt).resolveNow), field))
    pane.setPrefWidth(440)
    val ok = button(i18n"OK", ButtonBar.ButtonData.OK_DONE)
    pane.getButtonTypes.setAll(ok, button(i18n"Cancel", ButtonBar.ButtonData.CANCEL_CLOSE))
    pane.lookupButton(ok).disableProperty().bind(field.textProperty().map[java.lang.Boolean](_.isBlank))
    // A name with an extension starts with its stem selected, as in a rename.
    dialog.setOnShown(_ =>
      Platform.runLater { () =>
        field.requestFocus()
        val dot = initial.lastIndexOf('.')
        if dot > 0 then field.selectRange(0, dot) else field.selectAll()
      }
    )
    dialog.setResultConverter(result => if result == ok then field.getText.trim else null)
    prepare(dialog, Texts.of(title).resolveNow).showAndWait().toScala

  override def askPattern(title: Message, prompt: Message, recent: Seq[String]): Option[String] =
    given I18nRuntime = language
    // An editable list: the newest pattern is preselected, the earlier ones are one click away.
    val field = new ComboBox[String](javafx.collections.FXCollections.observableArrayList(recent*))
    field.setEditable(true)
    field.setMaxWidth(Double.MaxValue)
    field.getStyleClass.add("mono")
    field.getEditor.setText(recent.headOption.getOrElse("*.*"))
    val dialog = new Dialog[String]
    val pane = dialog.getDialogPane
    pane.setContent(column(6, text(Texts.of(prompt).resolveNow), field))
    pane.setPrefWidth(440)
    val ok = button(i18n"OK", ButtonBar.ButtonData.OK_DONE)
    pane.getButtonTypes.setAll(ok, button(i18n"Cancel", ButtonBar.ButtonData.CANCEL_CLOSE))
    pane.lookupButton(ok).disableProperty().bind(field.getEditor.textProperty().map[java.lang.Boolean](_.isBlank))
    // Enter takes the pattern, also while the editor of the list has the focus.
    field.addEventFilter(
      javafx.scene.input.KeyEvent.KEY_PRESSED,
      (event: javafx.scene.input.KeyEvent) =>
        if event.getCode == KeyCode.ENTER && !field.isShowing && !field.getEditor.getText.isBlank then
          event.consume()
          pane.lookupButton(ok).asInstanceOf[Button].fire()
    )
    dialog.setOnShown(_ =>
      Platform.runLater { () =>
        field.getEditor.requestFocus()
        field.getEditor.selectAll()
      }
    )
    dialog.setResultConverter(result => if result == ok then field.getEditor.getText.trim else null)
    prepare(dialog, Texts.of(title).resolveNow).showAndWait().toScala

  // --- F5 / F6 destination ---------------------------------------------------------------------

  override def chooseDestination(title: Message, sources: Seq[Location], initial: Location): Option[String] =
    given I18nRuntime = language
    val name = Texts.of(title).resolveNow
    val origin = sources.headOption.flatMap(_.parent)
    val listed = sources.take(4).map(source => text(source.name, "mono", "source-name"))
    val more = Option.when(sources.size > 4)(text(i18n"+ ${named("count", sources.size - 4)} more".resolveNow, "muted"))
    val from = card(
      (Seq(
        text(i18n"From".resolveNow, "dialog-caption"),
        text(i18n"${named("count", sources.size)} entries".resolveNow, "dialog-strong")
      ) ++ listed ++ more.toSeq ++ origin.map(parent => text(parent.displayString, "mono", "muted")).toSeq)*
    )

    val field = styled(new TextField(initial.displayString), "mono", "destination-field")
    field.setPrefColumnCount(36)
    val route = styled(new Label, "route-line")
    val target = column(6, text(i18n"To".resolveNow, "dialog-caption"), field, route)

    val dialog = new Dialog[String]
    val pane = dialog.getDialogPane
    pane.setContent(column(14, from, target))
    pane.setPrefWidth(540)
    pane.getButtonTypes.setAll(ButtonType.OK, ButtonType.CANCEL)
    val ok = pane.lookupButton(ButtonType.OK).asInstanceOf[Button]
    ok.setText(name)
    pane.lookupButton(ButtonType.CANCEL).asInstanceOf[Button].setText(i18n"Cancel".resolveNow)

    def update(raw: String): Unit =
      Location.resolveUserInput(raw, Some(initial)) match
        case Right(directory) =>
          val start = sources.headOption.fold(RootRef.Local)(_.root)
          route.setText(i18n"Route: ${named("from", routeName(start))} → ${named("to", routeName(directory.root))}".resolveNow)
          route.getStyleClass.remove("invalid")
          ok.setDisable(false)
        case Left(_) =>
          route.setText(i18n"This is not a valid folder path".resolveNow)
          if !route.getStyleClass.contains("invalid") then route.getStyleClass.add("invalid")
          ok.setDisable(true)
    update(field.getText)
    field.textProperty().addListener((_, _, value) => update(value))
    dialog.setOnShown(_ => Platform.runLater(() => { field.requestFocus(); field.selectAll() }))
    dialog.setResultConverter(result => if result == ButtonType.OK then field.getText else null)
    prepare(dialog, name).showAndWait().toScala

  // --- conflicts and failures during a job -----------------------------------------------------

  override def decideOperation(question: OperationQuestion): OperationDecision =
    given I18nRuntime = language
    val choices = question.actions.filterNot(_ == OperationAction.Abort).map { action =>
      new Choice(Texts.operationAction(action).resolveNow, action)
    }
    val preferred =
      if question.actions.contains(OperationAction.Merge) then OperationAction.Merge
      else if question.actions.contains(OperationAction.Retry) then OperationAction.Retry
      else OperationAction.Skip
    val (actionBox, actionGroup) = radios(choices, preferred)
    val scopes = DecisionScope.values.toVector.map(scope => new Choice(Texts.decisionScope(scope).resolveNow, scope))
    val (scopeBox, scopeGroup) = radios(scopes, DecisionScope.Entry)

    val (title, summary, name) = question match
      case OperationQuestion.Conflict(source, destination, incoming, existing, _) =>
        val cards = new HBox(
          10,
          entryCard(i18n"Source", source, incoming, incoming.newerThan(existing)),
          entryCard(i18n"Destination", destination, existing, existing.newerThan(incoming))
        )
        cards.getChildren.asScala.foreach(node => HBox.setHgrow(node, Priority.ALWAYS))
        (i18n"Destination already exists", column(12, wrapping(destination.displayString, "dialog-subtitle"), cards), destination.name)
      case OperationQuestion.Failure(location, error) =>
        val problem = styled(
          card(
            text(i18n"Location".resolveNow, "dialog-caption"),
            wrapping(location.displayString, "mono"),
            wrapping(Texts.of(error.toMessage).resolveNow, "error-text")
          ),
          "error-card"
        )
        (i18n"File operation failed", column(12, problem), "")

    // Another name starts as a free variant of the taken one: "README (2).md".
    val dot = name.lastIndexOf('.')
    val suggested =
      if name.isEmpty then ""
      else if dot > 0 then s"${name.substring(0, dot)} (2)${name.substring(dot)}"
      else s"$name (2)"
    val renamed = styled(new TextField(suggested), "mono")
    renamed.setPromptText(i18n"Name".resolveNow)
    def chosen: OperationAction = selectedValue(actionGroup, preferred)
    def refresh(): Unit =
      val action = chosen
      renamed.setDisable(action != OperationAction.Rename)
      scopeBox.setDisable(action == OperationAction.Rename || action == OperationAction.Retry)
      if action == OperationAction.Rename then
        Platform.runLater { () =>
          renamed.requestFocus()
          val stemEnd = renamed.getText.lastIndexOf('.')
          if stemEnd > 0 then renamed.selectRange(0, stemEnd) else renamed.selectAll()
        }

    val decisions = new GridPane
    decisions.getStyleClass.add("decision-grid")
    decisions.setHgap(28)
    decisions.setVgap(6)
    decisions.addRow(0, text(i18n"Action".resolveNow, "dialog-caption"), text(i18n"Apply to".resolveNow, "dialog-caption"))
    decisions.addRow(1, actionBox, scopeBox)
    val content = column(14, summary, decisions)
    if question.actions.contains(OperationAction.Rename) then
      content.getChildren.add(column(6, text(i18n"Name".resolveNow, "dialog-caption"), renamed))

    val dialog = new Dialog[OperationDecision]
    val ok = button(i18n"Apply", ButtonBar.ButtonData.OK_DONE)
    val abort = button(i18n"Cancel job", ButtonBar.ButtonData.CANCEL_CLOSE)
    dialog.getDialogPane.setContent(content)
    dialog.getDialogPane.setPrefWidth(580)
    dialog.getDialogPane.getButtonTypes.setAll(ok, abort)
    val apply = dialog.getDialogPane.lookupButton(ok)
    def validate(): Unit =
      apply.setDisable(
        chosen == OperationAction.Rename &&
          (renamed.getText == name || scala.util.Try(OperationRequest.child(Location.home, renamed.getText)).isFailure)
      )
    actionGroup.selectedToggleProperty().addListener((_, _, _) => { refresh(); validate() })
    renamed.textProperty().addListener((_, _, _) => validate())
    refresh()
    validate()
    dialog.setResultConverter { result =>
      if result == ok then
        val selected = chosen
        OperationDecision(selected, selectedValue(scopeGroup, DecisionScope.Entry), Option.when(selected == OperationAction.Rename)(renamed.getText))
      else OperationDecision(OperationAction.Abort)
    }
    prepare(dialog, title.resolveNow).showAndWait().toScala.getOrElse(OperationDecision(OperationAction.Abort))

  private def entryCard(title: RuntimeMessage, location: Location, entry: Entry, newer: Boolean)(using I18nRuntime): VBox =
    val caption = new HBox(6, text(title.resolveNow, "dialog-caption"))
    caption.setAlignment(Pos.CENTER_LEFT)
    if newer then caption.getChildren.add(text(i18n"newer".resolveNow, "newer-chip"))
    val size =
      if entry.isDirectory then i18n"Folder".resolveNow
      else entry.size.fold("–")(bytes => RowFormatting.formatBytes(bytes, javaLocale))
    val box = card(
      caption,
      wrapping(entry.name, "dialog-strong"),
      wrapping(location.parent.fold(location.displayString)(_.displayString), "mono", "muted"),
      text(s"$size · ${formatDate(entry.modified)}", "muted")
    )
    if newer then box.getStyleClass.add("newer")
    box

  // --- lists: roots and favourites --------------------------------------------------------------

  private def pick[A](
      title: String,
      hint: String,
      items: Seq[A],
      cell: A => Node,
      extra: Option[(ButtonType, A)] = None
  )(using I18nRuntime): Option[A] =
    val list = styled(new ListView[A], "pick-list")
    list.getItems.setAll(items.asJava)
    list.setPrefHeight(math.min(360, math.max(120, items.size * 46 + 8)))
    list.setCellFactory(_ =>
      new ListCell[A]:
        override def updateItem(item: A, empty: Boolean): Unit =
          super.updateItem(item, empty)
          setText(null)
          setGraphic(if empty || item == null then null else cell(item))
    )
    if items.nonEmpty then list.getSelectionModel.select(0)
    val placeholder = text(i18n"No favorites saved yet".resolveNow, "muted")
    list.setPlaceholder(placeholder)

    val dialog = new Dialog[A]
    val ok = button(i18n"Choose", ButtonBar.ButtonData.OK_DONE)
    val pane = dialog.getDialogPane
    // An empty list has nothing to choose: neither the hint on choosing nor the choose button.
    pane.setContent(if items.isEmpty then list else column(10, list, text(hint, "muted", "dialog-hint")))
    pane.setPrefWidth(500)
    val choose = if items.isEmpty then Seq.empty else Seq(ok)
    pane.getButtonTypes.setAll((choose ++ Seq(button(i18n"Cancel", ButtonBar.ButtonData.CANCEL_CLOSE)) ++ extra.map(_._1).toSeq)*)
    if items.nonEmpty then pane.lookupButton(ok).disableProperty().bind(list.getSelectionModel.selectedItemProperty().isNull)
    def accept(): Unit =
      if items.nonEmpty && list.getSelectionModel.getSelectedItem != null then pane.lookupButton(ok).asInstanceOf[Button].fire()
    list.setOnMouseClicked(event => if event.getButton == MouseButton.PRIMARY && event.getClickCount == 2 then accept())
    list.setOnKeyPressed(event => if event.getCode == KeyCode.ENTER then { accept(); event.consume() })
    // The list's own key handling swallows Escape, which should close the dialog as everywhere else.
    list.addEventFilter(
      javafx.scene.input.KeyEvent.KEY_PRESSED,
      (event: javafx.scene.input.KeyEvent) =>
        if event.getCode == KeyCode.ESCAPE then
          event.consume()
          dialog.close()
    )
    dialog.setOnShown(_ => Platform.runLater(() => list.requestFocus()))
    dialog.setResultConverter { result =>
      if result == ok then list.getSelectionModel.getSelectedItem
      else extra.collect { case (kind, value) if kind == result => value }.getOrElse(null.asInstanceOf[A])
    }
    prepare(dialog, title).showAndWait().toScala

  override def chooseVolume(title: Message, volumes: Seq[VolumeInfo]): Option[Location] =
    given I18nRuntime = language
    val locale = javaLocale
    def render(volume: VolumeInfo): Node =
      val name = new HBox(8, CommanderIcons.fxNode(CommanderIcons.drive), text(volume.label, "dialog-strong"), text(Texts.volumeKind(volume.kind).resolveNow, "muted"))
      name.setAlignment(Pos.CENTER_LEFT)
      val row = column(4, name)
      for
        free <- volume.freeBytes
        total <- volume.totalBytes if total > 0
      do
        val bar = styled(new ProgressBar((total - free).toDouble / total), "capacity-bar")
        bar.setMaxWidth(Double.MaxValue)
        HBox.setHgrow(bar, Priority.ALWAYS)
        val capacity = text(
          capacityText(free, total, locale),
          "muted",
          "mono"
        )
        capacity.setMinWidth(210)
        capacity.setAlignment(Pos.CENTER_RIGHT)
        val line = new HBox(10, bar, capacity)
        line.setAlignment(Pos.CENTER_LEFT)
        row.getChildren.add(line)
      row
    pick(Texts.of(title).resolveNow, i18n"Double-click or Enter switches the panel".resolveNow, volumes, render).map(_.location)

  // --- root picker: popover below the panel's drive button (design "Helles Theme") ------------

  override def chooseRoot(
      panelId: String,
      current: Option[Location],
      volumes: Seq[VolumeInfo],
      servers: Seq[ServerInfo]
  ): Option[RootChoice] =
    anchors.driveButton(panelId) match
      case None => chooseVolume(Message.of("dialog.roots.title"), volumes).map(RootChoice.Open(_))
      case Some(anchor) =>
        given I18nRuntime = language
        val locale = javaLocale
        var chosen = Option.empty[RootChoice]
        val popover = new PopoverWindow(PopoverPlacement.BelowStart)
        popover.surface.getStyleClass.add("root-picker")
        def choosing(row: Button, choice: RootChoice): Button =
          row.setOnAction { _ =>
            chosen = Some(choice)
            popover.hide()
          }
          row
        val driveRows = volumes.map(volume =>
          choosing(rootRow(volume, isCurrentRoot(current, volume), locale), RootChoice.Open(volume.location))
        )
        val serverRows = servers.map { server =>
          val isCurrent = current.exists(_.root == server.location.root)
          choosing(
            pickerRow(CommanderIcons.server, server.name, server.address, isCurrent),
            RootChoice.Open(server.location)
          )
        }
        val connectRow = choosing(
          pickerRow(CommanderIcons.plus, i18n"New connection…".resolveNow, i18n"Connect to a server".resolveNow, false),
          RootChoice.NewConnection
        )
        val rows = driveRows ++ serverRows :+ connectRow
        val sections =
          (text(i18n"Drives".resolveNow, "root-section-title") +: driveRows) ++
            (text(i18n"Servers".resolveNow, "root-section-title", "root-section-gap") +: serverRows :+ connectRow)
        val list = styled(column(0, sections*), "root-list")
        list.setAccessibleText(i18n"Choose a drive or root".resolveNow)
        list.addEventFilter(
          javafx.scene.input.KeyEvent.KEY_PRESSED,
          (event: javafx.scene.input.KeyEvent) =>
            if event.getCode == KeyCode.ENTER then
              rows.find(_.isFocused).foreach(_.fire())
              event.consume()
        )
        popover.surface.getChildren.add(list)
        popover.setOnShown(_ => rows.find(_.getPseudoClassStates.contains(CurrentRoot)).orElse(rows.headOption).foreach(_.requestFocus()))
        popover.showAndWait(anchor)
        chosen

  private val CurrentRoot = javafx.css.PseudoClass.getPseudoClass("current")

  /** The drive of the panel's location; the home folder is a shortcut and never "current". */
  private def isCurrentRoot(current: Option[Location], volume: VolumeInfo): Boolean =
    volume.kind != VolumeKind.Home &&
      current.exists(_.rootLocation.displayString.equalsIgnoreCase(volume.location.displayString))

  private def rootRow(volume: VolumeInfo, isCurrent: Boolean, locale: Locale)(using I18nRuntime): Button =
    val kindName = Texts.volumeKind(volume.kind).resolveNow
    val letter = text(if volume.kind == VolumeKind.Home then "~" else FileListRenderer.rootLabel(volume.location), "root-letter")
    val space = for
      free <- volume.freeBytes
      total <- volume.totalBytes if total > 0
    yield (free, total)
    val capacity = space.map((free, total) => capacityText(free, total, locale))
    val detail = volume.kind match
      case VolumeKind.Home  => volume.location.displayString
      case VolumeKind.Fixed => capacity.getOrElse(kindName)
      case _                => (kindName +: capacity.toSeq).mkString(" · ")
    val name = text(if volume.label.nonEmpty then volume.label else kindName, "root-name")
    val names = column(1, name, text(detail, "root-detail"))
    HBox.setHgrow(names, Priority.ALWAYS)
    val content = new HBox(10, letter, names)
    content.setAlignment(Pos.CENTER_LEFT)
    space.foreach { (free, total) =>
      val usage = styled(new ProgressBar((total - free).toDouble / total), "usage-bar")
      content.getChildren.add(usage)
    }
    val row = new Button
    row.getStyleClass.setAll("root-row")
    row.setGraphic(content)
    row.setContentDisplay(javafx.scene.control.ContentDisplay.GRAPHIC_ONLY)
    row.setMaxWidth(Double.MaxValue)
    row.setAccessibleText(s"${letter.getText} ${name.getText}, $detail")
    row.pseudoClassStateChanged(CurrentRoot, isCurrent)
    row

  /** A root picker row led by an icon instead of a drive letter: servers and "New connection…". */
  private def pickerRow(glyph: CommanderIcons.Glyph, title: String, detail: String, isCurrent: Boolean): Button =
    val mark = new StackPane(CommanderIcons.fxNode(glyph))
    mark.getStyleClass.add("root-icon")
    StackPane.setAlignment(mark.getChildren.get(0), Pos.CENTER_LEFT)
    val name = text(title, "root-name")
    val names = column(1, name, text(detail, "root-detail"))
    HBox.setHgrow(names, Priority.ALWAYS)
    val content = new HBox(10, mark, names)
    content.setAlignment(Pos.CENTER_LEFT)
    val row = new Button
    row.getStyleClass.setAll("root-row")
    row.setGraphic(content)
    row.setContentDisplay(javafx.scene.control.ContentDisplay.GRAPHIC_ONLY)
    row.setMaxWidth(Double.MaxValue)
    row.setAccessibleText(s"$title, $detail")
    row.pseudoClassStateChanged(CurrentRoot, isCurrent)
    row

  private def capacityText(freeBytes: Long, totalBytes: Long, locale: Locale)(using I18nRuntime): String =
    val free = RowFormatting.formatBytes(freeBytes, locale)
    val total = RowFormatting.formatBytes(totalBytes, locale)
    i18n"$free free of $total".resolveNow

  override def chooseFavorite(favorites: Seq[(String, Location)]): Option[FavoriteChoice] =
    given I18nRuntime = language
    val toggle = button(Texts.command("favorites.toggle"), ButtonBar.ButtonData.LEFT)
    def render(choice: FavoriteChoice): Node = choice match
      case FavoriteChoice.NavigateTo(location) =>
        val name = favorites.collectFirst { case (label, place) if place == location => label }.getOrElse(location.name)
        column(1, text(name, "dialog-strong"), text(location.displayString, "mono", "muted"))
      case FavoriteChoice.ToggleCurrent => text(Texts.command("favorites.toggle").resolveNow)
    val items: Seq[FavoriteChoice] = favorites.map((_, location) => FavoriteChoice.NavigateTo(location))
    pick(
      Texts.command("favorites.show").resolveNow,
      i18n"Double-click or Enter opens the favorite".resolveNow,
      items,
      render,
      Some(toggle -> FavoriteChoice.ToggleCurrent)
    )

  // --- settings ---------------------------------------------------------------------------------

  override def editSettings(current: SettingsEdit): Option[SettingsEdit] =
    given I18nRuntime = language
    // Each language under its own name, so that one can find one's way back from any of them; first the setting that
    // follows the system, naming the language it stands for now.
    val systemLanguage = Languages.nameOf(Languages.systemLocale)
    val languages =
      new Choice(i18n"System default (${named("language", systemLanguage)})".resolveNow, GeneralSettings.SystemLocale) +:
        Languages.all.map(entry => new Choice(entry.languageName, entry.locale.code))
    val savedLanguage =
      if GeneralSettings.followsSystem(current.locale) then GeneralSettings.SystemLocale
      else Languages.localeFor(current.locale).code
    val themes = Seq("system", "light", "dark").map(id => new Choice(Texts.theme(id).resolveNow, id))
    def field(values: Seq[Choice[String]], selected: String): ChoiceBox[Choice[String]] =
      val control = new ChoiceBox[Choice[String]]
      control.getItems.setAll(values.asJava)
      control.setValue(values.find(_.value == selected).orElse(values.headOption).orNull)
      control.setMaxWidth(Double.MaxValue)
      control

    def check(title: RuntimeMessage, selected: Boolean): CheckBox =
      val control = new CheckBox(title.resolveNow)
      control.setSelected(selected)
      control

    def section(title: RuntimeMessage, rows: Node*): VBox =
      column(8, (text(title.resolveNow, "section-title") +: rows)*)

    def labelled(title: RuntimeMessage, control: Node): GridPane =
      val grid = new GridPane
      grid.setHgap(14)
      val caption = text(title.resolveNow)
      // Wide enough for the longest caption in every language, so that all controls line up.
      caption.setMinWidth(185)
      caption.setPrefWidth(185)
      grid.addRow(0, caption, control)
      GridPane.setHgrow(control, Priority.ALWAYS)
      grid

    val locale = field(languages, savedLanguage)
    val theme = field(themes, current.theme)
    val hidden = check(i18n"Show hidden and system files", current.showHidden)
    val folders = check(i18n"Sort folders before files", current.foldersFirst)
    val restore = check(i18n"Restore session on startup", current.restoreSession)
    val icons = field(
      Seq(new Choice(i18n"Line icons of the design".resolveNow, "theme"), new Choice(i18n"Icons of the system".resolveNow, "system")),
      current.iconStyle
    )
    def megabytes(value: Int): Spinner[Integer] =
      val spinner = new Spinner[Integer](1, 4096, value, 8)
      spinner.setEditable(true)
      spinner.setPrefWidth(110)
      spinner
    val parseLimit = megabytes(current.parseLimitMb)
    val imageLimit = megabytes(current.imageLimitMb)
    val editorLimit = megabytes(current.editorLimitMb)
    val author = new TextField(current.author)
    author.setPromptText(System.getProperty("user.name", ""))
    val mode = store.effectivePlatformMode
    val configPath = styled(new TextField(store.configPath.toString), "mono")
    configPath.setEditable(false)

    val content = column(
      18,
      section(i18n"General", labelled(i18n"Language", locale), labelled(i18n"Theme", theme), restore),
      section(i18n"Panels", hidden, folders, labelled(i18n"Icons", icons)),
      section(
        i18n"Viewer and editor",
        labelled(i18n"Parse up to (MB)", parseLimit),
        labelled(i18n"Show images up to (MB)", imageLimit),
        labelled(i18n"Edit files up to (MB)", editorLimit),
        labelled(i18n"Author in documents", author)
      ),
      section(
        i18n"Platform",
        labelled(i18n"Platform mode", text(Texts.platformMode(mode).resolveNow, "dialog-strong")),
        text(i18n"Set in config.json, takes effect after a restart.".resolveNow, "muted", "dialog-hint"),
        labelled(i18n"Configuration file", configPath)
      )
    )
    content.setPadding(new Insets(0, 0, 4, 0))

    val dialog = new Dialog[SettingsEdit]
    val ok = button(i18n"OK", ButtonBar.ButtonData.OK_DONE)
    dialog.getDialogPane.setContent(content)
    dialog.getDialogPane.setPrefWidth(560)
    dialog.getDialogPane.getButtonTypes.setAll(ok, button(i18n"Cancel", ButtonBar.ButtonData.CANCEL_CLOSE))
    dialog.setResultConverter { result =>
      if result == ok then
        SettingsEdit(
          Option(locale.getValue).fold(current.locale)(_.value),
          theme.getValue.value,
          hidden.isSelected,
          folders.isSelected,
          restore.isSelected,
          Option(icons.getValue).fold(current.iconStyle)(_.value),
          parseLimit.getValue.intValue,
          imageLimit.getValue.intValue,
          editorLimit.getValue.intValue,
          author.getText.trim
        )
      else null
    }
    prepare(dialog, Texts.command("app.settings").resolveNow).showAndWait().toScala

  // --- remote: host keys, secrets (§4.4, §12.6), called from provider threads ------------------

  /** Runs a dialog on the FX thread and waits for it when called from a background thread. */
  private def onFxThread[A](dialog: () => A): A =
    if Platform.isFxApplicationThread then dialog()
    else
      val task = new java.util.concurrent.FutureTask[A](() => dialog())
      Platform.runLater(task)
      try task.get()
      catch case _: InterruptedException => throw com.anjunar.jcommander.domain.VfsException(VfsError.Cancelled)

  override def trustHostKey(question: HostKeyQuestion): HostKeyDecision = onFxThread { () =>
    given I18nRuntime = language
    val changed     = question.known.exists(_ != question.fingerprint)
    val certificate = question.keyType == HostKeyQuestion.TlsCertificate
    val usualPort   = if certificate then 443 else 22
    val host        = if question.port == usualPort then question.host else s"${question.host}:${question.port}"
    val message =
      if certificate then Message.of(if changed then "certificate.changed" else "certificate.unknown", "host" -> host)
      else if changed then Message.of("hostKey.changed", "host" -> host)
      else Message.of("hostKey.unknown", "host" -> host, "type" -> question.keyType)
    // The sentence reads as prose; the fingerprints stand apart in a fixed-width font to compare them.
    def fingerprint(caption: String, value: String): VBox =
      column(2, text(caption, "muted"), wrapping(value, "mono"))
    val once = button(i18n"Trust once", ButtonBar.ButtonData.OTHER)
    val always = button(i18n"Trust and remember", ButtonBar.ButtonData.OK_DONE)
    val reject = button(i18n"Cancel", ButtonBar.ButtonData.CANCEL_CLOSE)
    val dialog = new Dialog[HostKeyDecision]
    val sentence = wrapping(Texts.of(message).resolveNow, "dialog-text")
    if changed then sentence.getStyleClass.add("error-text")
    val prints =
      if changed then
        Seq(fingerprint(i18n"Known".resolveNow, question.known.getOrElse("")), fingerprint(i18n"Now".resolveNow, question.fingerprint))
      else Seq(wrapping(question.fingerprint, "mono"))
    dialog.getDialogPane.setContent(column(12, (sentence +: prints)*))
    dialog.getDialogPane.setPrefWidth(560)
    dialog.getDialogPane.getButtonTypes.setAll(once, always, reject)
    // A changed key may mean an attack: Enter must not trust it for good, it cancels instead.
    if changed then
      dialog.getDialogPane.lookupButton(always).asInstanceOf[Button].setDefaultButton(false)
      val cancel = dialog.getDialogPane.lookupButton(reject).asInstanceOf[Button]
      cancel.setDefaultButton(true)
      dialog.setOnShown(_ => cancel.requestFocus())
    dialog.setResultConverter { result =>
      if result == always then HostKeyDecision.AcceptAndRemember
      else if result == once then HostKeyDecision.AcceptOnce
      else HostKeyDecision.Reject
    }
    val title = if certificate then i18n"Server certificate" else i18n"Server key"
    prepare(dialog, title.resolveNow).showAndWait().toScala.getOrElse(HostKeyDecision.Reject)
  }

  override def askSecret(request: SecretRequest): Option[SecretAnswer] = onFxThread { () =>
    given I18nRuntime = language
    val prompt = request.kind match
      case SecretKind.Password      => Message.of("secret.password", "user" -> request.user, "host" -> request.host)
      case SecretKind.KeyPassphrase => Message.of("secret.passphrase", "host" -> request.host)
      case SecretKind.AccessSecret  => Message.of("secret.accessKey", "user" -> request.user, "host" -> request.host)
      case SecretKind.Archive       => Message.of("secret.archive", "name" -> request.host)
    val storable = request.kind != SecretKind.Archive
    val field = new PasswordField
    val remember = new CheckBox(i18n"Remember in the password vault of the system".resolveNow)
    val content = column(8, wrapping(Texts.of(prompt).resolveNow, "dialog-text"), field)
    if storable then content.getChildren.add(remember)
    if request.failedBefore then
      content.getChildren.add(1, wrapping(i18n"That did not work – please try again.".resolveNow, "error-text"))
    val ok = button(if storable then i18n"Connect" else i18n"Open", ButtonBar.ButtonData.OK_DONE)
    val dialog = new Dialog[SecretAnswer]
    dialog.getDialogPane.setContent(content)
    dialog.getDialogPane.setPrefWidth(440)
    dialog.getDialogPane.getButtonTypes.setAll(ok, button(i18n"Cancel", ButtonBar.ButtonData.CANCEL_CLOSE))
    dialog.setOnShown(_ => Platform.runLater(() => field.requestFocus()))
    dialog.setResultConverter { result =>
      if result == ok then SecretAnswer(field.getText.toCharArray, remember.isSelected) else null
    }
    val answer = prepare(dialog, request.profile).showAndWait().toScala
    field.clear()
    answer
  }

  // --- F11: connect to a server (§4.4 sftp, §9.1 remotes[]) ---------------------------------------

  override def choose(profiles: Seq[RemoteProfile]): Option[RemoteConnectChoice] =
    given I18nRuntime = language
    val saved = new ListView[RemoteProfile]
    saved.getStyleClass.add("pick-list")
    saved.getItems.setAll(profiles.asJava)
    saved.setPrefHeight(math.min(200, math.max(80, profiles.size * 34 + 8)))
    saved.setPlaceholder(text(i18n"No servers saved yet".resolveNow, "muted"))
    saved.setCellFactory(_ =>
      new ListCell[RemoteProfile]:
        override def updateItem(item: RemoteProfile, empty: Boolean): Unit =
          super.updateItem(item, empty)
          setText(if empty || item == null then null else s"${item.id}  ·  ${RemoteCommands.address(item)}")
    )
    val protocols = Seq(
      new Choice("SFTP (SSH)", "sftp"),
      new Choice("WebDAV", "webdav"),
      new Choice(i18n"SMB (Windows share)".resolveNow, "smb"),
      new Choice(i18n"S3 (object storage)".resolveNow, "s3")
    )
    val protocol = new ChoiceBox[Choice[String]]
    protocol.getItems.setAll(protocols.asJava)
    protocol.setValue(protocols.head)
    def chosenProtocol: String = Option(protocol.getValue).fold("sftp")(_.value)
    val name = styled(new TextField, "mono")
    val host = styled(new TextField, "mono")
    val port = new Spinner[Integer](1, 65535, 22)
    port.setEditable(true)
    port.setPrefWidth(100)
    val tls = new CheckBox(i18n"Encrypted (HTTPS)".resolveNow)
    tls.setSelected(true)
    val region = styled(new TextField, "mono")
    region.setPromptText("eu-central-1")
    val systemUser = System.getProperty("user.name", "")
    val user = styled(new TextField(systemUser), "mono")
    val auths = RemoteAuth.values.toSeq.map { auth =>
      val title = auth match
        case RemoteAuth.Password => i18n"Password"
        case RemoteAuth.Key      => i18n"Key file"
        case RemoteAuth.Agent    => i18n"SSH agent"
      new Choice(title.resolveNow, auth.id)
    }
    val auth = new ChoiceBox[Choice[String]]
    auth.getItems.setAll(auths.asJava)
    auth.setValue(auths.find(_.value == "key").orNull)
    val keyFile = styled(new TextField, "mono")
    keyFile.setPromptText("~/.ssh/id_ed25519")
    val directory = styled(new TextField, "mono")
    directory.setPromptText("/home/user")
    val remember = new CheckBox(i18n"Save this server".resolveNow)
    remember.setSelected(true)
    keyFile.disableProperty().bind(auth.valueProperty().map(choice => choice == null || choice.value != "key"))

    val grid = new GridPane
    grid.setHgap(12)
    grid.setVgap(8)
    def row(index: Int, title: RuntimeMessage, control: Node): Label =
      val caption = text(title.resolveNow)
      caption.setMinWidth(110)
      grid.addRow(index, caption, control)
      GridPane.setHgrow(control, Priority.ALWAYS)
      caption
    val portAndTls = new HBox(16, port, tls)
    portAndTls.setAlignment(Pos.CENTER_LEFT)
    row(0, i18n"Protocol", protocol)
    row(1, i18n"Name", name)
    row(2, i18n"Server", host)
    row(3, i18n"Port", portAndTls)
    val userCaption      = row(4, i18n"User", user)
    val authCaption      = row(5, i18n"Sign-in", auth)
    val keyFileCaption   = row(6, i18n"Key file", keyFile)
    val directoryCaption = row(7, i18n"Start folder", directory)
    val regionCaption    = row(8, i18n"Region", region)

    val ok = button(i18n"Connect", ButtonBar.ButtonData.OK_DONE)
    val dialog = new Dialog[RemoteConnectChoice]
    val pane = dialog.getDialogPane

    // What the chosen protocol asks for: the key only for SFTP, HTTPS for WebDAV and S3, the region for S3.
    def show(visible: Boolean, nodes: Node*): Unit = nodes.foreach { node =>
      node.setVisible(visible)
      node.setManaged(visible)
    }
    def layout(): Unit =
      val chosen = chosenProtocol
      show(chosen == "sftp", authCaption, auth, keyFileCaption, keyFile)
      show(chosen == "webdav" || chosen == "s3", tls)
      show(chosen == "s3", regionCaption, region)
      userCaption.setText((if chosen == "s3" then i18n"Access key" else i18n"User").resolveNow)
      user.setPromptText(chosen match
        case "smb" => "DOMAIN\\user"
        case "s3"  => "AKIA…"
        case _     => ""
      )
      host.setPromptText(chosen match
        case "s3"     => "s3.eu-central-1.amazonaws.com"
        case "webdav" => "cloud.example.org"
        case _        => ""
      )
      val folder = chosen match
        case "webdav" => i18n"Path on the server"
        case "smb"    => i18n"Share and folder"
        case "s3"     => i18n"Bucket and folder"
        case _        => i18n"Start folder"
      directoryCaption.setText(folder.resolveNow)
      directory.setPromptText(chosen match
        case "webdav" => "remote.php/dav/files/user"
        case "smb"    => "Public/Photos"
        case "s3"     => "bucket/folder"
        case _        => "/home/user"
      )
      Option(pane.getScene).flatMap(scene => Option(scene.getWindow)).foreach(_.sizeToScene())
    // The usual port follows the protocol and HTTPS, unless one of its own was typed.
    def usualPort(protocolId: String, secure: Boolean): Int = RemoteCommands.defaultPort(protocolId, secure)
    def currentPort: Int = Option(port.getValue).map(_.intValue).getOrElse(0)
    protocol.valueProperty().addListener { (_, before, after) =>
      val previous = Option(before).fold("sftp")(_.value)
      if currentPort == usualPort(previous, tls.isSelected) then port.getValueFactory.setValue(usualPort(chosenProtocol, tls.isSelected))
      if chosenProtocol == "s3" && user.getText == systemUser then user.clear()
      layout()
    }
    tls.selectedProperty().addListener { (_, before, after) =>
      if currentPort == usualPort(chosenProtocol, before) then port.getValueFactory.setValue(usualPort(chosenProtocol, after))
    }

    def fill(profile: RemoteProfile): Unit =
      name.setText(profile.id)
      host.setText(profile.host)
      protocol.setValue(protocols.find(_.value == RemoteCommands.protocolOf(profile)).getOrElse(protocols.head))
      tls.setSelected(profile.tls)
      port.getValueFactory.setValue(profile.port)
      user.setText(profile.user)
      auth.setValue(auths.find(_.value == RemoteAuth.fromId(profile.auth).id).orNull)
      keyFile.setText(profile.keyFile)
      directory.setText(profile.directory)
      region.setText(profile.region)
    saved.getSelectionModel.selectedItemProperty().addListener((_, _, chosen) => if chosen != null then fill(chosen))
    if profiles.nonEmpty then saved.getSelectionModel.select(0)
    layout()

    pane.setContent(column(12, text(i18n"Saved servers".resolveNow, "dialog-caption"), saved, grid, remember))
    pane.setPrefWidth(560)
    pane.getButtonTypes.setAll(ok, button(i18n"Cancel", ButtonBar.ButtonData.CANCEL_CLOSE))
    pane.lookupButton(ok).disableProperty().bind(host.textProperty().isEmpty)
    dialog.setOnShown(_ => Platform.runLater(() => (if profiles.isEmpty then host else saved).requestFocus()))
    dialog.setResultConverter { result =>
      if result != ok then null
      else
        val server = host.getText.trim
        val id     = Option(name.getText).map(_.trim).filter(_.nonEmpty).getOrElse(server)
        val chosen = chosenProtocol
        val sftp   = chosen == "sftp"
        RemoteConnectChoice(
          RemoteProfile(
            id = id,
            host = server,
            port = Option(port.getValue).map(_.intValue).getOrElse(usualPort(chosen, tls.isSelected)),
            user = user.getText.trim,
            auth = if sftp then Option(auth.getValue).fold("key")(_.value) else RemoteAuth.Password.id,
            keyFile = if sftp then keyFile.getText.trim else "",
            directory = directory.getText.trim,
            protocol = chosen,
            tls = tls.isSelected,
            region = if chosen == "s3" then region.getText.trim else ""
          ),
          remember.isSelected
        )
    }
    prepare(dialog, i18n"Connect to a server".resolveNow).showAndWait().toScala

/** Position of the mouse pointer for menus opened by key (Shift+F10, §8.3). */
@Singleton
class FxPointerPosition extends PointerPosition:
  override def screenPosition: Option[(Double, Double)] =
    if !Platform.isFxApplicationThread then None
    else
      val point = new javafx.scene.robot.Robot().getMousePosition
      Some(point.getX -> point.getY)
/** Focus and language of the JavaFX windows for the desktop integration (notifications, §5.2). */
@Singleton
class FxDesktopPresence(store: StateStore) extends DesktopPresence:
  override def focused: Boolean =
    def anyFocused = Window.getWindows.asScala.exists(_.isFocused)
    if Platform.isFxApplicationThread then anyFocused
    else
      val task = new java.util.concurrent.FutureTask[Boolean](() => anyFocused)
      Platform.runLater(task)
      // Without an answer from the FX thread the window counts as focused: no notification then.
      try task.get(2, java.util.concurrent.TimeUnit.SECONDS)
      catch case scala.util.control.NonFatal(_) => true

  override def text(message: Message): String =
    given I18nRuntime = Languages.createRuntime(Some(store.state.settings.get.general.get.locale.get))
    Texts.of(message).resolveNow
