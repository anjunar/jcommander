package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.javafx.fx.FxEnvironment
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, RuntimeMessage, i18n}
import javafx.application.Platform
import javafx.beans.property.ReadOnlyObjectWrapper
import javafx.event.ActionEvent
import javafx.geometry.{HPos, Pos}
import javafx.scene.control.{
  Button,
  ButtonBar,
  ButtonType,
  CheckBox,
  ChoiceBox,
  Dialog,
  Label,
  TableCell,
  TableColumn,
  TableView,
  TextField,
  Tooltip
}
import javafx.scene.layout.{ColumnConstraints, GridPane, HBox, Priority, Region, VBox}
import javafx.stage.Modality
import javafx.util.StringConverter
import scala.jdk.CollectionConverters.*

import com.anjunar.jcommander.core.{MultiRenameDialog, OperationService, Tasks, Vfs}
import com.anjunar.jcommander.domain.{CaseChange, Item, Location}
import com.anjunar.jcommander.presentation.{MultiRenameModel, RenameLine}
import com.anjunar.jcommander.state.StateStore
import com.anjunar.jcommander.ui.i18n.{Languages, Texts}
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.{resolveNow, text}
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.{Property, computed}
import com.anjunar.scalaee.property.javafx.*

/** Dialog "Mehrfach-Umbenennen": a name pattern with placeholders, search and replace (also with a
  * regular expression), the case and a counter, and the preview of every new name before anything is
  * renamed.
  */
@Singleton
class FxMultiRenameDialog(vfs: Vfs, operations: OperationService, tasks: Tasks, store: StateStore)
    extends MultiRenameDialog:

  override def open(folder: Location, items: Vector[Item], renamed: String => Unit): Unit =
    given I18nRuntime = Languages.createRuntime(Some(store.state.settings.get.general.get.locale.get))
    val scope = FxScope.manual(error => FxEnvironment.defaultErrors.handle(error, "multi-rename dialog"))
    given FxScope = scope
    val model = new MultiRenameModel(folder, items, vfs, operations, tasks)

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

    def check(title: RuntimeMessage, value: Property[Boolean]): CheckBox =
      val box = new CheckBox
      box.textProperty().bind(title.text)
      box.selectedProperty().bindBidirectional(value.asFxBooleanProperty)
      box

    // --- form -----------------------------------------------------------------------------------
    val name = field(model.namePattern, "mono", "rename-pattern")
    HBox.setHgrow(name, Priority.ALWAYS)
    def insertButton(placeholder: String, tip: RuntimeMessage): Button =
      val button = new Button(placeholder)
      button.getStyleClass.addAll("mono", "rename-insert")
      button.setFocusTraversable(false)
      button.setMinWidth(Region.USE_PREF_SIZE)
      val tooltip = new Tooltip
      tooltip.textProperty().bind(tip.text)
      button.setTooltip(tooltip)
      button.setOnAction { _ =>
        val caret = model.insert(placeholder, name.getCaretPosition)
        name.requestFocus()
        name.positionCaret(caret)
      }
      button
    val inserts = new HBox(
      4,
      insertButton("[N]", i18n"Name without extension – [N2-5] takes characters 2 to 5"),
      insertButton("[E]", i18n"Extension"),
      insertButton("[C]", i18n"Counter"),
      insertButton("[P]", i18n"Name of the folder"),
      insertButton("[Y]-[M]-[D]", i18n"Date modified"),
      insertButton("[h]-[m]-[s]", i18n"Time modified")
    )
    inserts.setAlignment(Pos.CENTER_LEFT)
    val nameRow = new HBox(8, name, inserts)
    nameRow.setAlignment(Pos.CENTER_LEFT)

    val extension = field(model.extensionPattern, "mono", "rename-extension")
    extension.setPrefColumnCount(10)
    val caseChoice = new ChoiceBox[CaseChange]
    caseChoice.getItems.setAll(CaseChange.values.toSeq.asJava)
    val caseNames = CaseChange.values.map(change => change -> Texts.caseChange(change).resolveNow).toMap
    caseChoice.setConverter(new StringConverter[CaseChange]:
      override def toString(value: CaseChange): String = Option(value).flatMap(caseNames.get).getOrElse("")
      override def fromString(text: String): CaseChange =
        caseNames.collectFirst { case (change, shown) if shown == text => change }.getOrElse(CaseChange.Keep)
    )
    caseChoice.valueProperty().bindBidirectional(model.caseChange.asFxProperty)
    val extensionRow = new HBox(8, extension, caption(i18n"Case"), caseChoice)
    extensionRow.setAlignment(Pos.CENTER_LEFT)

    val search  = field(model.search, "mono", "rename-search")
    val replace = field(model.replace, "mono", "rename-replace")
    HBox.setHgrow(search, Priority.ALWAYS)
    HBox.setHgrow(replace, Priority.ALWAYS)
    val searchRow = new HBox(8, search, caption(i18n"Replace with"), replace)
    searchRow.setAlignment(Pos.CENTER_LEFT)
    val searchOptions = new HBox(20, check(i18n"Regular expression", model.regex), check(i18n"Match case", model.matchCase))
    searchOptions.setAlignment(Pos.CENTER_LEFT)

    def number(value: Property[String]): TextField =
      val input = field(value, "mono", "rename-number")
      input.setPrefColumnCount(4)
      input
    val reset = new Button
    reset.textProperty().bind(i18n"Reset".text)
    reset.setOnAction(_ => model.reset())
    val counterSpacer = new Region
    HBox.setHgrow(counterSpacer, Priority.ALWAYS)
    val counterRow = new HBox(
      8,
      caption(i18n"Start"),
      number(model.counterStart),
      caption(i18n"Step"),
      number(model.counterStep),
      caption(i18n"Digits"),
      number(model.counterDigits),
      counterSpacer,
      reset
    )
    counterRow.setAlignment(Pos.CENTER_LEFT)

    val form = new GridPane
    form.getStyleClass.addAll("search-form", "rename-form")
    form.setHgap(10)
    form.setVgap(8)
    val labels = new ColumnConstraints(110)
    labels.setHalignment(HPos.LEFT)
    val inputs = new ColumnConstraints
    inputs.setHgrow(Priority.ALWAYS)
    inputs.setFillWidth(true)
    form.getColumnConstraints.setAll(labels, inputs)
    form.addRow(0, caption(i18n"Name pattern"), nameRow)
    form.addRow(1, caption(i18n"Extension"), extensionRow)
    form.addRow(2, caption(i18n"Search for"), searchRow)
    form.add(searchOptions, 1, 3)
    form.addRow(4, caption(i18n"Counter"), counterRow)

    val status = new Label
    status.getStyleClass.add("rename-status")
    status.textProperty().bind(model.status.asObservable.flatMap(message => Texts.of(message).text))
    val problem = computed { model.preview().isLeft || model.preview().exists(_.exists(_.problem.isDefined)) }
    status.pseudoClassStateChanged(FxMultiRenameDialog.Problem, problem.get)
    problem.asObservable.addListener((_, _, now) => status.pseudoClassStateChanged(FxMultiRenameDialog.Problem, now))

    // --- preview --------------------------------------------------------------------------------
    val table = new TableView[RenameLine](model.lines.asObservableList)
    table.getStyleClass.addAll("search-results", "rename-preview")
    table.setFixedCellSize(24)
    table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_ALL_COLUMNS)
    table.setFocusTraversable(false)

    val problemNames = FxMultiRenameDialog.problems.map(p => p -> Texts.renameProblem(p).resolveNow).toMap
    val oldColumn = new TableColumn[RenameLine, RenameLine]
    oldColumn.textProperty().bind(i18n"Old name".text)
    oldColumn.setCellValueFactory(cell => new ReadOnlyObjectWrapper(cell.getValue))
    oldColumn.setCellFactory(_ =>
      new TableCell[RenameLine, RenameLine]:
        override def updateItem(line: RenameLine, empty: Boolean): Unit =
          super.updateItem(line, empty)
          if empty || line == null then
            setText(null)
            setGraphic(null)
          else
            setText(line.oldName)
            setGraphic(CommanderIcons.fxNode(CommanderIcons.forKey(line.iconKey)))
    )
    oldColumn.getStyleClass.add("name-column")
    val newColumn = new TableColumn[RenameLine, RenameLine]
    newColumn.textProperty().bind(i18n"New name".text)
    newColumn.setCellValueFactory(cell => new ReadOnlyObjectWrapper(cell.getValue))
    newColumn.setCellFactory(_ =>
      new TableCell[RenameLine, RenameLine]:
        override def updateItem(line: RenameLine, empty: Boolean): Unit =
          super.updateItem(line, empty)
          getStyleClass.removeAll("rename-changed", "rename-problem")
          if empty || line == null then setText(null)
          else
            setText(line.newName)
            if line.problem.isDefined then getStyleClass.add("rename-problem")
            else if line.preview.changed then getStyleClass.add("rename-changed")
    )
    newColumn.getStyleClass.add("name-column")
    val noteColumn = new TableColumn[RenameLine, String]
    noteColumn.textProperty().bind(i18n"Note".text)
    noteColumn.setCellValueFactory(cell => new ReadOnlyObjectWrapper(cell.getValue.problem.fold("")(problemNames)))
    noteColumn.getStyleClass.add("rename-note")
    noteColumn.setMinWidth(130)
    noteColumn.setMaxWidth(160)
    Seq(oldColumn, newColumn, noteColumn).foreach { column =>
      column.setSortable(false)
      column.setReorderable(false)
    }
    table.getColumns.setAll(oldColumn, newColumn, noteColumn)
    VBox.setVgrow(table, Priority.ALWAYS)

    val content = new VBox(12, form, status, table)
    content.getStyleClass.addAll("search-content", "rename-content")

    // --- dialog ---------------------------------------------------------------------------------
    val dialog = new Dialog[ButtonType]
    val pane = dialog.getDialogPane
    pane.getStyleClass.addAll("search-dialog", "rename-dialog")
    pane.setContent(content)
    pane.setPrefSize(860, 600)
    val run    = new ButtonType(i18n"Rename".resolveNow, ButtonBar.ButtonData.OK_DONE)
    val cancel = new ButtonType(i18n"Cancel".resolveNow, ButtonBar.ButtonData.CANCEL_CLOSE)
    pane.getButtonTypes.setAll(run, cancel)
    val runButton = pane.lookupButton(run).asInstanceOf[Button]
    runButton.getStyleClass.add("primary")
    runButton.disableProperty().bind(computed { !model.canRename() }.asObservableBoolean)
    runButton.addEventFilter(ActionEvent.ACTION, (event: ActionEvent) => if !model.rename(renamed) then event.consume())

    DialogChrome.prepare(dialog, Texts.command("file.multiRename").resolveNow)
    dialog.initModality(Modality.APPLICATION_MODAL)
    dialog.setResizable(true)
    dialog.setOnShown(_ => Platform.runLater(() => { name.requestFocus(); name.selectAll() }))
    dialog.setOnHidden { _ =>
      model.close()
      scope.close()
    }
    dialog.show()

private object FxMultiRenameDialog:
  val Problem: javafx.css.PseudoClass = javafx.css.PseudoClass.getPseudoClass("problem")
  val problems: Seq[com.anjunar.jcommander.domain.RenameProblem] = com.anjunar.jcommander.domain.RenameProblem.values.toSeq
