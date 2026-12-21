package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.javafx.fx.FxEnvironment
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, RuntimeMessage, i18n}
import javafx.application.Platform
import javafx.beans.property.ReadOnlyObjectWrapper
import javafx.beans.value.ObservableValue
import javafx.event.ActionEvent
import javafx.geometry.{HPos, Pos}
import javafx.scene.Node
import javafx.scene.control.{
  Button,
  ButtonBar,
  ButtonBase,
  ButtonType,
  CheckBox,
  ChoiceBox,
  Dialog,
  DialogPane,
  Label,
  ProgressIndicator,
  TableCell,
  TableColumn,
  TableRow,
  TableView,
  TextField,
  ToggleButton
}
import javafx.scene.input.{KeyCode, KeyEvent, MouseButton}
import javafx.scene.layout.{ColumnConstraints, GridPane, HBox, Priority, Region, VBox}
import javafx.stage.{Modality, Stage}
import javafx.util.StringConverter
import scala.jdk.CollectionConverters.*

import com.anjunar.jcommander.core.{Keymap, PanelHandle, SearchDialog, SearchService}
import com.anjunar.jcommander.domain.{Location, Message, PatternSyntax}
import com.anjunar.jcommander.presentation.{ModifiedRange, SearchModel, SearchRow, SizeUnit}
import com.anjunar.jcommander.state.StateStore
import com.anjunar.jcommander.ui.i18n.{Languages, Texts}
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.{resolveNow, text}
import com.anjunar.scalaee.ui.javafx.control.button.SegmentedBar
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty, computed}
import com.anjunar.scalaee.property.javafx.*

/** Search dialog after the design canvas "Dateien suchen" (§11): a form, the hits streaming in while
  * the search runs, and the way into the panel – as a list tab on `search:<id>` or to one file. The
  * dialog is not modal, so the panels stay usable; one search dialog is open at a time.
  */
@Singleton
class FxSearchDialog(searches: SearchService, store: StateStore, keymap: Keymap) extends SearchDialog:
  private var current = Option.empty[Dialog[ButtonType]]

  override def open(start: Location, panel: PanelHandle): Unit =
    current.filter(_.isShowing) match
      case Some(dialog) =>
        Option(dialog.getDialogPane.getScene).map(_.getWindow).foreach {
          case stage: Stage => stage.toFront(); stage.requestFocus()
          case other        => other.requestFocus()
        }
      case None => current = Some(show(start, panel))

  private def show(start: Location, panel: PanelHandle): Dialog[ButtonType] =
    given I18nRuntime = Languages.createRuntime(Some(store.state.settings.get.general.get.locale.get))
    val scope = FxScope.manual(error => FxEnvironment.defaultErrors.handle(error, "search dialog"))
    given FxScope = scope
    val model = new SearchModel(start, panel, searches, store)

    def message(value: ReadOnlyProperty[Message]): ObservableValue[String] =
      value.asObservable.flatMap(msg => Texts.of(msg).text)

    def caption(title: RuntimeMessage): Label =
      val label = new Label
      label.textProperty().bind(title.text)
      label.getStyleClass.add("form-label")
      label.setMinWidth(Region.USE_PREF_SIZE)
      label

    def field(value: Property[String], classes: String*): TextField =
      val input = new TextField
      input.getStyleClass.addAll(classes*)
      input.textProperty().bindBidirectional(value.asFxProperty)
      input

    // --- form -----------------------------------------------------------------------------------
    val folder   = field(model.folder, "mono", "search-folder")
    val pattern  = field(model.pattern, "mono", "search-pattern")
    val excludes = field(model.excludes, "mono", "search-excludes")
    excludes.promptTextProperty().bind(i18n"e.g. target, .git, .idea".text)
    HBox.setHgrow(pattern, Priority.ALWAYS)

    val syntax = new SegmentedBar[PatternSyntax]
    syntax.add(PatternSyntax.Glob, i18n"Glob".resolveNow)
    syntax.add(PatternSyntax.Regex, i18n"Regex".resolveNow)
    syntax.value.bindBidirectional(model.syntax.asFxProperty)
    syntax.setAccessibleText(i18n"Pattern type".resolveNow)
    syntax.setMinWidth(Region.USE_PREF_SIZE)

    val subfolders = new CheckBox
    subfolders.textProperty().bind(i18n"Search subfolders".text)
    subfolders.selectedProperty().bindBidirectional(model.recursive.asFxBooleanProperty)

    val depth = new ChoiceBox[Option[Int]]
    depth.getItems.setAll(SearchModel.depthChoices.asJava)
    val unlimited = i18n"unlimited".resolveNow
    depth.setConverter(new StringConverter[Option[Int]]:
      override def toString(value: Option[Int]): String = Option(value).flatten.fold(unlimited)(_.toString)
      override def fromString(text: String): Option[Int] = text.toIntOption
    )
    depth.valueProperty().bindBidirectional(model.depth.asFxProperty)
    depth.disableProperty().bind(subfolders.selectedProperty().not())
    val depthLabel = caption(i18n"Depth")
    depthLabel.disableProperty().bind(depth.disabledProperty())
    val depthBox = new HBox(8, depthLabel, depth)
    depthBox.setAlignment(Pos.CENTER_LEFT)

    val caseSensitive = new CheckBox
    caseSensitive.textProperty().bind(i18n"Match case".text)
    caseSensitive.selectedProperty().bindBidirectional(model.caseSensitive.asFxBooleanProperty)

    val options = new HBox(20, subfolders, depthBox, caseSensitive)
    options.getStyleClass.add("search-options")
    options.setAlignment(Pos.CENTER_LEFT)

    val nameRow = new HBox(8, pattern, syntax)
    nameRow.setAlignment(Pos.CENTER_LEFT)

    // Label column and input column; the folded filters use the same grid so their fields align.
    def grid(classes: String*): GridPane =
      val pane = new GridPane
      pane.getStyleClass.addAll(classes*)
      pane.setHgap(10)
      pane.setVgap(8)
      val labels = new ColumnConstraints(96)
      labels.setHalignment(HPos.LEFT)
      val inputs = new ColumnConstraints
      inputs.setHgrow(Priority.ALWAYS)
      inputs.setFillWidth(true)
      pane.getColumnConstraints.setAll(labels, inputs)
      pane

    val form = grid("search-form")
    form.addRow(0, caption(i18n"Search in"), folder)
    form.addRow(1, caption(i18n"Name"), nameRow)
    form.addRow(2, caption(i18n"Exclude"), excludes)
    form.add(options, 1, 3)

    // --- further filters, folded away until needed ------------------------------------------------
    val contentText = field(model.content, "search-content-text")
    contentText.promptTextProperty().bind(i18n"Text inside the files – reads every candidate".text)

    def sizeField(value: Property[String], prompt: RuntimeMessage): TextField =
      val input = field(value, "mono", "search-size")
      input.setPrefColumnCount(6)
      input.promptTextProperty().bind(prompt.text)
      input
    val dash = new Label("–")
    dash.getStyleClass.add("muted")
    val sizeUnit = new SegmentedBar[SizeUnit]
    SizeUnit.values.foreach(unit => sizeUnit.add(unit, unit.toString))
    sizeUnit.value.bindBidirectional(model.sizeUnit.asFxProperty)
    sizeUnit.setAccessibleText(i18n"Size unit".resolveNow)
    sizeUnit.setMinWidth(Region.USE_PREF_SIZE)
    val sizeRow = new HBox(8, sizeField(model.sizeMin, i18n"from"), dash, sizeField(model.sizeMax, i18n"to"), sizeUnit)
    sizeRow.setAlignment(Pos.CENTER_LEFT)

    val modified = new ChoiceBox[ModifiedRange]
    modified.getItems.setAll(ModifiedRange.values.toSeq.asJava)
    val rangeNames = ModifiedRange.values.map(range => range -> Texts.modifiedRange(range).resolveNow).toMap
    modified.setConverter(new StringConverter[ModifiedRange]:
      override def toString(value: ModifiedRange): String = Option(value).flatMap(rangeNames.get).getOrElse("")
      override def fromString(text: String): ModifiedRange =
        rangeNames.collectFirst { case (range, name) if name == text => range }.getOrElse(ModifiedRange.Anytime)
    )
    modified.valueProperty().bindBidirectional(model.modified.asFxProperty)

    val filters = grid("search-form", "search-filters")
    filters.addRow(0, caption(i18n"Containing"), contentText)
    filters.addRow(1, caption(i18n"Size"), sizeRow)
    filters.addRow(2, caption(i18n"Modified"), modified)

    val more = new ToggleButton
    more.getStyleClass.add("search-more")
    more.setFocusTraversable(false)
    val chevron = CommanderIcons.fxNode(CommanderIcons.chevronDown)
    chevron.getStyleClass.add("chevron")
    more.setGraphic(chevron)
    // Folded away, the toggle tells how many filters still apply.
    val shown = Property(model.activeFilters.get > 0)
    more.selectedProperty().bindBidirectional(shown.asFxBooleanProperty)
    more.textProperty().bind(computed { (shown(), model.activeFilters()) }.asObservable.flatMap { (open, count) =>
      (if open || count == 0 then i18n"More filters" else i18n"More filters ($count set)").text
    })
    filters.visibleProperty().bind(more.selectedProperty())
    filters.managedProperty().bind(more.selectedProperty())
    val moreRow = new HBox(more)
    moreRow.getStyleClass.add("search-more-row")
    moreRow.setPadding(new javafx.geometry.Insets(0, 0, 0, 106))

    // --- status ---------------------------------------------------------------------------------
    val spinner = new ProgressIndicator(ProgressIndicator.INDETERMINATE_PROGRESS)
    spinner.getStyleClass.add("search-spinner")
    spinner.visibleProperty().bind(model.running.asObservableBoolean)
    spinner.managedProperty().bind(spinner.visibleProperty())

    val headline = new Label
    headline.getStyleClass.add("search-count")
    headline.textProperty().bind(message(model.headline))
    headline.setMinWidth(Region.USE_PREF_SIZE)

    val detail = new Label
    detail.getStyleClass.add("search-detail")
    detail.textProperty().bind(message(model.detail))
    detail.setMinWidth(0)

    val spacer = new Region
    HBox.setHgrow(spacer, Priority.ALWAYS)

    val run = new Button
    run.getStyleClass.add("search-run")
    run.textProperty().bind(model.running.asObservable.flatMap(active => (if active then i18n"Stop" else i18n"Search").text))
    run.disableProperty().bind(computed { !model.running() && !model.canStart() }.asObservableBoolean)
    run.setMinWidth(Region.USE_PREF_SIZE)

    val status = new HBox(10, spinner, headline, detail, spacer, run)
    status.getStyleClass.add("search-status")
    status.setAlignment(Pos.CENTER_LEFT)

    // --- results --------------------------------------------------------------------------------
    val table = new TableView[SearchRow](model.rows.asObservableList)
    table.getStyleClass.add("search-results")
    table.setFixedCellSize(24)
    val placeholder = new Label
    placeholder.textProperty().bind(i18n"No hits yet".text)
    placeholder.getStyleClass.add("muted")
    table.setPlaceholder(placeholder)
    table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_ALL_COLUMNS)

    def column(id: String, classes: String*)(read: SearchRow => String): TableColumn[SearchRow, String] =
      val col = new TableColumn[SearchRow, String]
      col.textProperty().bind(Texts.column(id).text)
      col.getStyleClass.addAll(classes*)
      col.setCellValueFactory(cell => new ReadOnlyObjectWrapper(read(cell.getValue)))
      col.setSortable(false)
      col.setReorderable(false)
      col

    def fixed(col: TableColumn[SearchRow, String], width: Double): Unit =
      col.setMinWidth(width)
      col.setPrefWidth(width)
      col.setMaxWidth(width)

    val nameColumn = new TableColumn[SearchRow, SearchRow]
    nameColumn.textProperty().bind(Texts.column("name").text)
    nameColumn.setCellValueFactory(cell => new ReadOnlyObjectWrapper(cell.getValue))
    nameColumn.setCellFactory(_ =>
      new TableCell[SearchRow, SearchRow]:
        override def updateItem(row: SearchRow, empty: Boolean): Unit =
          super.updateItem(row, empty)
          if empty || row == null then
            setText(null)
            setGraphic(null)
          else
            setText(row.name)
            setGraphic(CommanderIcons.fxNode(CommanderIcons.forKey(row.iconKey)))
    )
    nameColumn.getStyleClass.add("name-column")
    nameColumn.setSortable(false)
    nameColumn.setReorderable(false)
    nameColumn.setPrefWidth(230)
    val placeColumn = column("location", "mono-column")(_.place)
    placeColumn.setPrefWidth(300)
    val sizeColumn = column("size", "mono-column", "numeric-column")(_.sizeText)
    fixed(sizeColumn, 84)
    val dateColumn = column("date", "mono-column")(_.dateText)
    fixed(dateColumn, 136)
    table.getColumns.setAll(nameColumn, placeColumn, sizeColumn, dateColumn)
    table.getSelectionModel.selectedIndexProperty().addListener((_, _, index) => model.selected.set(index.intValue))
    VBox.setVgrow(table, Priority.ALWAYS)

    val head = new VBox(8, form, moreRow, filters)
    val content = new VBox(12, head, status, table)
    content.getStyleClass.add("search-content")

    // --- dialog ---------------------------------------------------------------------------------
    val dialog = new Dialog[ButtonType]
    val pane = new SearchPane
    dialog.setDialogPane(pane)
    pane.getStyleClass.add("search-dialog")
    pane.setContent(content)
    pane.setPrefSize(820, 620)
    val openTab = new ButtonType(i18n"Open as tab".resolveNow, ButtonBar.ButtonData.OK_DONE)
    val goTo    = new ButtonType(i18n"Go to file".resolveNow, ButtonBar.ButtonData.OTHER)
    val close   = new ButtonType(i18n"Close".resolveNow, ButtonBar.ButtonData.CANCEL_CLOSE)
    pane.getButtonTypes.setAll(openTab, goTo, close)

    val openTabButton = pane.lookupButton(openTab).asInstanceOf[Button]
    openTabButton.getStyleClass.add("primary")
    // The main action of the row, but Enter keeps its own meaning (search, go to the hit) below.
    openTabButton.setDefaultButton(false)
    openTabButton.disableProperty().bind(computed { model.job().isEmpty }.asObservableBoolean)
    openTabButton.addEventFilter(ActionEvent.ACTION, (event: ActionEvent) => if !model.openAsTab() then event.consume())
    val goToButton = pane.lookupButton(goTo).asInstanceOf[Button]
    goToButton.disableProperty().bind(computed { !model.hasSelection() }.asObservableBoolean)
    goToButton.addEventFilter(ActionEvent.ACTION, (event: ActionEvent) => if !model.goToFile() then event.consume())
    pane.lookupButton(close).asInstanceOf[Button].getStyleClass.add("close-button")

    Option(pane.lookup(".search-location")).collect { case label: Label => label }.foreach { location =>
      location.textProperty().bind(computed { model.job().fold("")(_.location.toUri) }.asObservable)
    }

    def startSearch(): Unit =
      if model.start() then table.getSelectionModel.clearSelection()

    run.setOnAction(_ => if model.running.get then model.stop() else startSearch())
    table.setRowFactory(_ =>
      val row = new TableRow[SearchRow]
      row.setOnMouseClicked { event =>
        if event.getButton == MouseButton.PRIMARY && event.getClickCount == 2 && !row.isEmpty then goToButton.fire()
      }
      row
    )
    // Enter searches from the form and goes to the file from the hit list; buttons keep their own Enter.
    pane.addEventFilter(
      KeyEvent.KEY_PRESSED,
      (event: KeyEvent) =>
        if event.getCode == KeyCode.ENTER then
          Option(pane.getScene).flatMap(scene => Option(scene.getFocusOwner)) match
            case Some(_: ButtonBase) => ()
            case Some(focus) if isWithin(focus, table) =>
              goToButton.fire()
              event.consume()
            case _ =>
              startSearch()
              event.consume()
    )

    val header = DialogChrome.prepare(dialog, Texts.command("search.open").resolveNow)
    keymap.primaryShortcut("search.open").get.foreach { shortcut =>
      Seq(header.start, header.center)
        .find(_.getChildren.asScala.exists(_.getStyleClass.contains("window-title")))
        .foreach(_.getChildren.add(CommanderIcons.fxKeycap(Texts.keyLabel(shortcut))))
    }
    dialog.initModality(Modality.NONE)
    dialog.setResizable(true)
    dialog.setOnShown(_ => Platform.runLater(() => { pattern.requestFocus(); pattern.selectAll() }))
    dialog.setOnHidden { _ =>
      model.close()
      scope.close()
      current = current.filterNot(_ eq dialog)
    }
    dialog.show()
    dialog

  private def isWithin(node: Node, ancestor: Node): Boolean =
    Iterator.iterate(node)(_.getParent).takeWhile(_ != null).exists(_ eq ancestor)

/** Dialog pane whose button row starts with the virtual location of the results (`search:42`); the
  * buttons follow the desktop's order like in every other dialog (DialogChrome).
  */
private final class SearchPane extends DialogPane:
  override protected def createButtonBar(): Node =
    val buttons = super.createButtonBar()
    buttons match
      case bar: ButtonBar =>
        bar.setButtonMinWidth(88)
      case _ => ()
    val location = new Label
    location.getStyleClass.addAll("mono", "search-location")
    HBox.setHgrow(buttons, Priority.ALWAYS)
    val row = new HBox(8, location, buttons)
    row.getStyleClass.add("search-footer")
    row.setAlignment(Pos.CENTER_LEFT)
    row
