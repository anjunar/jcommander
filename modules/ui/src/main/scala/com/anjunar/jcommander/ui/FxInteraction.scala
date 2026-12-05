package com.anjunar.jcommander.ui

import java.time.ZoneId
import java.time.format.{DateTimeFormatter, FormatStyle}
import java.util.Locale
import javafx.application.Platform
import javafx.geometry.{Insets, Pos}
import javafx.scene.Node
import javafx.scene.control.{
  Alert,
  Button,
  ButtonBar,
  ButtonType,
  CheckBox,
  ChoiceBox,
  Dialog,
  Label,
  ListCell,
  ListView,
  ProgressBar,
  RadioButton,
  TextField,
  TextInputDialog,
  ToggleGroup
}
import javafx.scene.input.{KeyCode, MouseButton}
import javafx.scene.layout.{GridPane, HBox, Priority, Region, VBox}
import javafx.stage.Window
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.presentation.RowFormatting
import com.anjunar.jcommander.spi.{FavoriteChoice, Interaction, SettingsEdit, VolumeInfo}
import com.anjunar.jcommander.state.StateStore
import com.anjunar.jcommander.ui.i18n.Catalog
import com.anjunar.scala.jfx.control.dialog.DialogHeader
import com.anjunar.scala.jfx.core.i18n.I18nRuntime
import com.anjunar.scala.jfx.core.stage.{PopoverPlacement, PopoverWindow}
import com.anjunar.scalaee.cdi.inject.Singleton

/** JavaFX implementation of the dialog port, laid out after the design canvas (§6.4). Dialogs carry
  * the shared window header (title, system close button) instead of the native title bar.
  */
@Singleton
class FxInteraction(store: StateStore, anchors: PanelAnchors) extends Interaction:
  private def language: I18nRuntime =
    Catalog.createRuntime(Some(store.state.settings.get.general.get.locale.get))

  private def javaLocale(using rt: I18nRuntime): Locale =
    if rt.locale.getValue.code.equalsIgnoreCase("de") then Locale.GERMAN else Locale.ENGLISH

  private def prepare[A](dialog: Dialog[A], title: String): Dialog[A] =
    dialog.setTitle(title)
    dialog.setHeaderText(null)
    dialog.setGraphic(null)
    dialog.getDialogPane.getStyleClass.add("jc-dialog")
    DialogHeader.install(dialog)
    Window.getWindows.asScala.find(_.isFocused).foreach { owner =>
      dialog.initOwner(owner)
      dialog.getDialogPane.getStylesheets.setAll(owner.getScene.getStylesheets)
      // The system close button picks its colours from the scene fill.
      Option(dialog.getDialogPane.getScene).foreach(_.setFill(CommanderTheme.canvas(CommanderTheme.isLight(owner.getScene))))
    }
    dialog

  private def button(key: String, data: ButtonBar.ButtonData)(using I18nRuntime): ButtonType =
    new ButtonType(Catalog.textNow(key), data)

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
    case RootRef.Local                  => Catalog.textNow("route.local")
    case RootRef.Remote(scheme, profile) => s"${scheme.toUpperCase(Locale.ROOT)} · $profile"
    case RootRef.Archive(_)             => Catalog.textNow("route.archive")
    case RootRef.Virtual(kind, _)       => kind

  // --- simple messages -------------------------------------------------------------------------

  private def alert(kind: Alert.AlertType, title: Message, detail: Message): Boolean =
    given I18nRuntime = language
    val ok = button("dialog.ok", ButtonBar.ButtonData.OK_DONE)
    val dialog = new Alert(kind, Catalog.textNow(detail), ok)
    if kind == Alert.AlertType.CONFIRMATION then
      dialog.getButtonTypes.add(button("dialog.cancel", ButtonBar.ButtonData.CANCEL_CLOSE))
    val shown = prepare(dialog, Catalog.textNow(title))
    shown.getDialogPane.setContent(column(10, wrapping(Catalog.textNow(detail), "dialog-text")))
    shown.getDialogPane.setPrefWidth(440)
    shown.showAndWait().toScala.contains(ok)

  override def showError(title: Message, detail: Message): Unit =
    alert(Alert.AlertType.ERROR, title, detail)

  override def showInfo(title: Message, detail: Message): Unit =
    alert(Alert.AlertType.INFORMATION, title, detail)

  override def confirm(title: Message, prompt: Message): Boolean =
    alert(Alert.AlertType.CONFIRMATION, title, prompt)

  override def askText(title: Message, prompt: Message, initial: String): Option[String] =
    given I18nRuntime = language
    val dialog = new TextInputDialog(initial)
    dialog.setContentText(Catalog.textNow(prompt))
    prepare(dialog, Catalog.textNow(title)).showAndWait().toScala

  // --- F5 / F6 destination ---------------------------------------------------------------------

  override def chooseDestination(title: Message, sources: Seq[Location], initial: Location): Option[String] =
    given I18nRuntime = language
    val name = Catalog.textNow(title)
    val origin = sources.headOption.flatMap(_.parent)
    val listed = sources.take(4).map(source => text(source.name, "mono", "source-name"))
    val more = Option.when(sources.size > 4)(text(Catalog.textNow("dialog.destination.more", "count" -> (sources.size - 4)), "muted"))
    val from = card(
      (Seq(
        text(Catalog.textNow("dialog.destination.from"), "dialog-caption"),
        text(Catalog.textNow("dialog.destination.count", "count" -> sources.size), "dialog-strong")
      ) ++ listed ++ more.toSeq ++ origin.map(parent => text(parent.displayString, "mono", "muted")).toSeq)*
    )

    val field = styled(new TextField(initial.displayString), "mono", "destination-field")
    field.setPrefColumnCount(36)
    val route = styled(new Label, "route-line")
    val target = column(6, text(Catalog.textNow("dialog.destination.to"), "dialog-caption"), field, route)

    val dialog = new Dialog[String]
    val pane = dialog.getDialogPane
    pane.setContent(column(14, from, target))
    pane.setPrefWidth(540)
    pane.getButtonTypes.setAll(ButtonType.OK, ButtonType.CANCEL)
    val ok = pane.lookupButton(ButtonType.OK).asInstanceOf[Button]
    ok.setText(name)
    pane.lookupButton(ButtonType.CANCEL).asInstanceOf[Button].setText(Catalog.textNow("dialog.cancel"))

    def update(raw: String): Unit =
      Location.resolveUserInput(raw, Some(initial)) match
        case Right(directory) =>
          val start = sources.headOption.fold(RootRef.Local)(_.root)
          route.setText(Catalog.textNow("dialog.destination.route", "from" -> routeName(start), "to" -> routeName(directory.root)))
          route.getStyleClass.remove("invalid")
          ok.setDisable(false)
        case Left(_) =>
          route.setText(Catalog.textNow("dialog.destination.invalid"))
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
      new Choice(Catalog.textNow(s"operation.action.$action"), action)
    }
    val preferred =
      if question.actions.contains(OperationAction.Merge) then OperationAction.Merge
      else if question.actions.contains(OperationAction.Retry) then OperationAction.Retry
      else OperationAction.Skip
    val (actionBox, actionGroup) = radios(choices, preferred)
    val scopes = DecisionScope.values.toVector.map(scope => new Choice(Catalog.textNow(s"operation.scope.$scope"), scope))
    val (scopeBox, scopeGroup) = radios(scopes, DecisionScope.Entry)

    val (title, summary, name) = question match
      case OperationQuestion.Conflict(source, destination, incoming, existing, _) =>
        val newer = (incoming.modified, existing.modified) match
          case (Some(a), Some(b)) if a.isAfter(b) => Some(true)
          case (Some(a), Some(b)) if b.isAfter(a) => Some(false)
          case _                                  => None
        val cards = new HBox(
          10,
          entryCard("dialog.conflict.source", source, incoming, newer.contains(true)),
          entryCard("dialog.conflict.target", destination, existing, newer.contains(false))
        )
        cards.getChildren.asScala.foreach(node => HBox.setHgrow(node, Priority.ALWAYS))
        ("operation.conflict", column(12, wrapping(destination.displayString, "dialog-subtitle"), cards), destination.name)
      case OperationQuestion.Failure(location, error) =>
        val problem = styled(
          card(
            text(Catalog.textNow("dialog.failure.where"), "dialog-caption"),
            wrapping(location.displayString, "mono"),
            wrapping(Catalog.textNow(error.toMessage), "error-text")
          ),
          "error-card"
        )
        ("operation.failure", column(12, problem), "")

    val renamed = styled(new TextField(name), "mono")
    renamed.setPromptText(Catalog.textNow("operation.name"))
    def chosen: OperationAction = selectedValue(actionGroup, preferred)
    def refresh(): Unit =
      val action = chosen
      renamed.setDisable(action != OperationAction.Rename)
      scopeBox.setDisable(action == OperationAction.Rename || action == OperationAction.Retry)

    val decisions = new GridPane
    decisions.getStyleClass.add("decision-grid")
    decisions.setHgap(28)
    decisions.setVgap(6)
    decisions.addRow(0, text(Catalog.textNow("operation.action"), "dialog-caption"), text(Catalog.textNow("operation.scope"), "dialog-caption"))
    decisions.addRow(1, actionBox, scopeBox)
    val content = column(14, summary, decisions)
    if question.actions.contains(OperationAction.Rename) then
      content.getChildren.add(column(6, text(Catalog.textNow("operation.name"), "dialog-caption"), renamed))

    val dialog = new Dialog[OperationDecision]
    val ok = button("dialog.apply", ButtonBar.ButtonData.OK_DONE)
    val abort = button("dialog.abortJob", ButtonBar.ButtonData.CANCEL_CLOSE)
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
    prepare(dialog, Catalog.textNow(title)).showAndWait().toScala.getOrElse(OperationDecision(OperationAction.Abort))

  private def entryCard(captionKey: String, location: Location, entry: Entry, newer: Boolean)(using I18nRuntime): VBox =
    val caption = new HBox(6, text(Catalog.textNow(captionKey), "dialog-caption"))
    caption.setAlignment(Pos.CENTER_LEFT)
    if newer then caption.getChildren.add(text(Catalog.textNow("dialog.conflict.newer"), "newer-chip"))
    val size =
      if entry.isDirectory then Catalog.textNow("dialog.conflict.folder")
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
    val placeholder = text(Catalog.textNow("dialog.favorites.empty"), "muted")
    list.setPlaceholder(placeholder)

    val dialog = new Dialog[A]
    val ok = button("dialog.choose", ButtonBar.ButtonData.OK_DONE)
    val pane = dialog.getDialogPane
    pane.setContent(column(10, list, text(hint, "muted", "dialog-hint")))
    pane.setPrefWidth(500)
    pane.getButtonTypes.setAll((Seq(ok, button("dialog.cancel", ButtonBar.ButtonData.CANCEL_CLOSE)) ++ extra.map(_._1).toSeq)*)
    pane.lookupButton(ok).disableProperty().bind(list.getSelectionModel.selectedItemProperty().isNull)
    def accept(): Unit =
      if list.getSelectionModel.getSelectedItem != null then pane.lookupButton(ok).asInstanceOf[Button].fire()
    list.setOnMouseClicked(event => if event.getButton == MouseButton.PRIMARY && event.getClickCount == 2 then accept())
    list.setOnKeyPressed(event => if event.getCode == KeyCode.ENTER then { accept(); event.consume() })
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
      val name = new HBox(8, CommanderIcons.drive, text(volume.label, "dialog-strong"), text(Catalog.textNow(s"volume.${volume.kind}"), "muted"))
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
          Catalog.textNow("dialog.roots.capacity", "free" -> RowFormatting.formatBytes(free, locale), "total" -> RowFormatting.formatBytes(total, locale)),
          "muted",
          "mono"
        )
        capacity.setMinWidth(210)
        capacity.setAlignment(Pos.CENTER_RIGHT)
        val line = new HBox(10, bar, capacity)
        line.setAlignment(Pos.CENTER_LEFT)
        row.getChildren.add(line)
      row
    pick(Catalog.textNow(title), Catalog.textNow("dialog.roots.hint"), volumes, render).map(_.location)

  // --- root picker: popover below the panel's drive button (design "Helles Theme") ------------

  override def chooseRoot(panelId: String, current: Option[Location], volumes: Seq[VolumeInfo]): Option[Location] =
    anchors.driveButton(panelId) match
      case None => chooseVolume(Message.of("dialog.roots.title"), volumes)
      case Some(anchor) =>
        given I18nRuntime = language
        val locale = javaLocale
        var chosen = Option.empty[Location]
        val popover = new PopoverWindow(PopoverPlacement.BelowStart)
        popover.surface.getStyleClass.add("root-picker")
        val rows = volumes.map { volume =>
          val row = rootRow(volume, isCurrentRoot(current, volume), locale)
          row.setOnAction { _ =>
            chosen = Some(volume.location)
            popover.hide()
          }
          row
        }
        val list = styled(column(0, (text(Catalog.textNow("dialog.roots.drives"), "root-section-title") +: rows)*), "root-list")
        list.setAccessibleText(Catalog.textNow("dialog.roots.title"))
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
    val kindName = Catalog.textNow(s"volume.${volume.kind}")
    val letter = text(if volume.kind == VolumeKind.Home then "~" else FileListRenderer.rootLabel(volume.location), "root-letter")
    val space = for
      free <- volume.freeBytes
      total <- volume.totalBytes if total > 0
    yield (free, total)
    val capacity = space.map { (free, total) =>
      Catalog.textNow("dialog.roots.capacity", "free" -> RowFormatting.formatBytes(free, locale), "total" -> RowFormatting.formatBytes(total, locale))
    }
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

  override def chooseFavorite(favorites: Seq[(String, Location)]): Option[FavoriteChoice] =
    given I18nRuntime = language
    val toggle = button("command.favorites.toggle", ButtonBar.ButtonData.LEFT)
    def render(choice: FavoriteChoice): Node = choice match
      case FavoriteChoice.NavigateTo(location) =>
        val name = favorites.collectFirst { case (label, place) if place == location => label }.getOrElse(location.name)
        column(1, text(name, "dialog-strong"), text(location.displayString, "mono", "muted"))
      case FavoriteChoice.ToggleCurrent => text(Catalog.textNow("command.favorites.toggle"))
    val items: Seq[FavoriteChoice] = favorites.map((_, location) => FavoriteChoice.NavigateTo(location))
    pick(
      Catalog.textNow("command.favorites.show"),
      Catalog.textNow("dialog.favorites.hint"),
      items,
      render,
      Some(toggle -> FavoriteChoice.ToggleCurrent)
    )

  // --- settings ---------------------------------------------------------------------------------

  override def editSettings(current: SettingsEdit, supportedLocales: Seq[String]): Option[SettingsEdit] =
    given I18nRuntime = language
    val languages = supportedLocales.map { code =>
      new Choice(if code == "de" then "Deutsch" else "English", code)
    }
    val themes = Seq("system", "light", "dark").map { id =>
      new Choice(Catalog.textNow(s"dialog.settings.theme.$id"), id)
    }
    def field(values: Seq[Choice[String]], selected: String): ChoiceBox[Choice[String]] =
      val control = new ChoiceBox[Choice[String]]
      control.getItems.setAll(values.asJava)
      control.setValue(values.find(_.value == selected).orElse(values.headOption).orNull)
      control.setMaxWidth(Double.MaxValue)
      control

    def check(key: String, selected: Boolean): CheckBox =
      val control = new CheckBox(Catalog.textNow(key))
      control.setSelected(selected)
      control

    def section(key: String, rows: Node*): VBox =
      column(8, (text(Catalog.textNow(key), "section-title") +: rows)*)

    def labelled(key: String, control: Node): GridPane =
      val grid = new GridPane
      grid.setHgap(14)
      val caption = text(Catalog.textNow(key))
      caption.setMinWidth(150)
      grid.addRow(0, caption, control)
      GridPane.setHgrow(control, Priority.ALWAYS)
      grid

    val locale = field(languages, current.locale)
    val theme = field(themes, current.theme)
    val hidden = check("dialog.settings.showHidden", current.showHidden)
    val folders = check("dialog.settings.foldersFirst", current.foldersFirst)
    val restore = check("dialog.settings.restoreSession", current.restoreSession)
    val mode = store.effectivePlatformMode
    val configPath = styled(new TextField(store.configPath.toString), "mono")
    configPath.setEditable(false)

    val content = column(
      18,
      section("dialog.settings.general", labelled("dialog.settings.language", locale), labelled("dialog.settings.theme", theme), restore),
      section("dialog.settings.panels", hidden, folders),
      section(
        "dialog.settings.platform",
        labelled("dialog.settings.mode", text(Catalog.textNow(s"dialog.settings.mode.${mode.id}"), "dialog-strong")),
        text(Catalog.textNow("dialog.settings.modeHint"), "muted", "dialog-hint"),
        labelled("dialog.settings.config", configPath)
      )
    )
    content.setPadding(new Insets(0, 0, 4, 0))

    val dialog = new Dialog[SettingsEdit]
    val ok = button("dialog.ok", ButtonBar.ButtonData.OK_DONE)
    dialog.getDialogPane.setContent(content)
    dialog.getDialogPane.setPrefWidth(560)
    dialog.getDialogPane.getButtonTypes.setAll(ok, button("dialog.cancel", ButtonBar.ButtonData.CANCEL_CLOSE))
    dialog.setResultConverter { result =>
      if result == ok then
        SettingsEdit(
          Option(locale.getValue).fold(current.locale)(_.value),
          theme.getValue.value,
          hidden.isSelected,
          folders.isSelected,
          restore.isSelected
        )
      else null
    }
    prepare(dialog, Catalog.textNow("command.app.settings")).showAndWait().toScala
