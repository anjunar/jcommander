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
  ContextMenu,
  Dialog,
  DialogPane,
  Label,
  MenuItem,
  ProgressIndicator,
  SelectionMode,
  SeparatorMenuItem,
  TableCell,
  TableColumn,
  TableRow,
  TableView,
  TextField,
  ToggleButton,
  Tooltip
}
import javafx.scene.input.{KeyCode, KeyEvent, MouseButton}
import javafx.scene.layout.{ColumnConstraints, GridPane, HBox, Priority, Region, VBox}
import javafx.stage.{Modality, Stage}
import scala.jdk.CollectionConverters.*

import com.anjunar.jcommander.core.{CompareDialog, DirectoryComparer, JobManager, Keymap, OperationService, Tasks}
import com.anjunar.jcommander.domain.{CompareStatus, Location, Message, SyncAction, SyncDirection}
import com.anjunar.jcommander.presentation.{CompareLine, CompareModel}
import com.anjunar.jcommander.spi.Interaction
import com.anjunar.jcommander.state.StateStore
import com.anjunar.jcommander.ui.i18n.{Languages, Texts}
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.{noText, resolveNow, text}
import com.anjunar.scalaee.ui.javafx.control.button.SegmentedBar
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty, computed}
import com.anjunar.scalaee.property.javafx.*

/** Dialog "Verzeichnisse vergleichen und synchronisieren": two folders, the options of the
  * comparison, the differing rows with what synchronizing does to each of them, and one button that
  * runs it all as a job. Not modal, so the panels stay usable; one compare dialog is open at a time.
  */
@Singleton
class FxCompareDialog(
    comparer: DirectoryComparer,
    operations: OperationService,
    jobs: JobManager,
    interaction: Interaction,
    tasks: Tasks,
    store: StateStore,
    keymap: Keymap
) extends CompareDialog:
  private var current = Option.empty[(Dialog[ButtonType], CompareModel)]

  override def open(left: Location, right: Location): Unit =
    current.filter(_._1.isShowing) match
      case Some((dialog, model)) =>
        Option(dialog.getDialogPane.getScene).map(_.getWindow).foreach {
          case stage: Stage => stage.toFront(); stage.requestFocus()
          case other        => other.requestFocus()
        }
        if !model.running.get && !model.syncing.get then
          Property.batch {
            model.leftFolder.set(left.displayString)
            model.rightFolder.set(right.displayString)
          }
          model.compare()
      case None => current = Some(show(left, right))

  private def show(left: Location, right: Location): (Dialog[ButtonType], CompareModel) =
    given I18nRuntime = Languages.createRuntime(Some(store.state.settings.get.general.get.locale.get))
    val scope = FxScope.manual(error => FxEnvironment.defaultErrors.handle(error, "compare dialog"))
    given FxScope = scope
    val model = new CompareModel(left, right, comparer, operations, jobs, interaction, tasks, store)

    def message(value: ReadOnlyProperty[Message]): ObservableValue[String] =
      value.asObservable.flatMap(msg => Texts.of(msg).text)

    def caption(title: RuntimeMessage): Label =
      val label = new Label
      label.textProperty().bind(title.text)
      label.getStyleClass.add("form-label")
      label.setMinWidth(Region.USE_PREF_SIZE)
      label

    def field(value: Property[String]): TextField =
      val input = new TextField
      input.getStyleClass.addAll("mono", "compare-folder")
      input.textProperty().bindBidirectional(value.asFxProperty)
      input

    def check(title: RuntimeMessage, value: Property[Boolean]): CheckBox =
      val box = new CheckBox
      box.textProperty().bind(title.text)
      box.selectedProperty().bindBidirectional(value.asFxBooleanProperty)
      box

    // --- folders and options --------------------------------------------------------------------
    val leftField  = field(model.leftFolder)
    val rightField = field(model.rightFolder)
    val swap = new Button
    swap.textProperty().bind(i18n"Swap".text)
    swap.getStyleClass.add("compare-swap")
    swap.setMinWidth(Region.USE_PREF_SIZE)
    swap.disableProperty().bind(computed { model.running() || model.syncing() }.asObservableBoolean)
    swap.setOnAction(_ => model.swap())
    val rightRow = new HBox(8, rightField, swap)
    rightRow.setAlignment(Pos.CENTER_LEFT)
    HBox.setHgrow(rightField, Priority.ALWAYS)

    val subfolders = check(i18n"Include subfolders", model.recursive)
    val byContent  = check(i18n"Compare content", model.byContent)
    val noDate     = check(i18n"Ignore date", model.ignoreDate)
    val options = new HBox(20, subfolders, byContent, noDate)
    options.setAlignment(Pos.CENTER_LEFT)

    val direction = new SegmentedBar[SyncDirection]
    SyncDirection.values.foreach(way => direction.add(way, Texts.syncDirection(way).resolveNow))
    direction.value.bindBidirectional(model.direction.asFxProperty)
    direction.setAccessibleText(i18n"Direction".resolveNow)
    direction.setMinWidth(Region.USE_PREF_SIZE)
    val mirror = check(i18n"Mirror: also overwrite newer files and delete extra ones on the target", model.mirror)
    mirror.disableProperty().bind(computed { model.direction() == SyncDirection.Both }.asObservableBoolean)
    val wayRow = new HBox(16, direction, mirror)
    wayRow.setAlignment(Pos.CENTER_LEFT)

    val form = new GridPane
    form.getStyleClass.add("compare-form")
    form.setHgap(10)
    form.setVgap(8)
    val labels = new ColumnConstraints(96)
    labels.setHalignment(HPos.LEFT)
    val inputs = new ColumnConstraints
    inputs.setHgrow(Priority.ALWAYS)
    inputs.setFillWidth(true)
    form.getColumnConstraints.setAll(labels, inputs)
    form.addRow(0, caption(i18n"Left"), leftField)
    form.addRow(1, caption(i18n"Right"), rightRow)
    form.addRow(2, caption(i18n"Compare"), options)
    form.addRow(3, caption(i18n"Direction"), wayRow)

    // --- status ---------------------------------------------------------------------------------
    val spinner = new ProgressIndicator(ProgressIndicator.INDETERMINATE_PROGRESS)
    spinner.getStyleClass.add("search-spinner")
    spinner.visibleProperty().bind(computed { model.running() || model.syncing() }.asObservableBoolean)
    spinner.managedProperty().bind(spinner.visibleProperty())

    val statusText = new Label
    statusText.getStyleClass.add("compare-status")
    statusText.textProperty().bind(message(model.status))
    statusText.setMinWidth(0)

    val spacer = new Region
    HBox.setHgrow(spacer, Priority.ALWAYS)

    val run = new Button
    run.getStyleClass.add("search-run")
    run.textProperty().bind(model.running.asObservable.flatMap(active => (if active then i18n"Stop" else i18n"Compare").text))
    run.disableProperty().bind(model.syncing.asObservableBoolean)
    run.setMinWidth(Region.USE_PREF_SIZE)

    val status = new HBox(10, spinner, statusText, spacer, run)
    status.getStyleClass.add("search-status")
    status.setAlignment(Pos.CENTER_LEFT)

    // --- filters and actions --------------------------------------------------------------------
    def filter(value: Property[Boolean], styleClass: String)(title: Int => RuntimeMessage, count: ReadOnlyProperty[Int]): ToggleButton =
      val toggle = new ToggleButton
      toggle.getStyleClass.addAll("compare-filter", styleClass)
      toggle.setFocusTraversable(false)
      toggle.selectedProperty().bindBidirectional(value.asFxBooleanProperty)
      toggle.textProperty().bind(count.asObservable.flatMap(n => title(n).text))
      toggle

    val counts = model.counts
    val filters = new HBox(
      6,
      filter(model.showDifferent, "filter-different")(count => i18n"Different ($count)", computed(counts().different)),
      filter(model.showLeftOnly, "filter-left-only")(count => i18n"Only left ($count)", computed(counts().leftOnly)),
      filter(model.showRightOnly, "filter-right-only")(count => i18n"Only right ($count)", computed(counts().rightOnly)),
      filter(model.showEqual, "filter-equal")(count => i18n"Equal ($count)", computed(counts().equal))
    )
    filters.setAlignment(Pos.CENTER_LEFT)

    val table = new TableView[CompareLine](model.lines.asObservableList)
    table.getStyleClass.addAll("search-results", "compare-results")
    table.setFixedCellSize(24)
    table.getSelectionModel.setSelectionMode(SelectionMode.MULTIPLE)
    table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_ALL_COLUMNS)
    val placeholder = new Label
    placeholder.textProperty().bind(
      computed { model.compared().isDefined }.asObservable.flatMap(done =>
        (if done then i18n"No rows for these filters" else i18n"Nothing compared yet").text
      )
    )
    placeholder.getStyleClass.add("muted")
    table.setPlaceholder(placeholder)

    /** Gives the selected lines an action and selects the same rows again in the rebuilt table. */
    def act(change: Seq[CompareLine] => Unit, advance: Boolean = false): Unit =
      val selection = table.getSelectionModel
      val chosen    = selection.getSelectedItems.asScala.toVector
      if chosen.nonEmpty then
        val focused = Option(table.getFocusModel.getFocusedItem).map(_.row)
        val rows    = chosen.map(_.row).toSet
        change(chosen)
        val items   = table.getItems.asScala.toVector
        val indices = items.indices.filter(i => rows.contains(items(i).row))
        selection.clearSelection()
        if advance && indices.size == 1 && indices.head + 1 < items.size then
          selection.select(indices.head + 1)
          table.scrollTo(math.max(0, indices.head - 4))
        else if indices.nonEmpty then
          selection.selectIndices(indices.head, indices.tail*)
          focused.flatMap(row => indices.find(i => items(i).row == row)).foreach(i => table.getFocusModel.focus(i))

    def actionButton(symbol: String, tip: RuntimeMessage, classes: String*)(change: Seq[CompareLine] => Unit): Button =
      val button = new Button(symbol)
      button.getStyleClass.addAll(("compare-action-button" +: classes)*)
      button.setFocusTraversable(false)
      val tooltip = new Tooltip
      tooltip.textProperty().bind(tip.text)
      button.setTooltip(tooltip)
      button.disableProperty().bind(table.getSelectionModel.selectedItemProperty().isNull)
      button.setOnAction(_ => act(change))
      button

    val toRight = actionButton("→", i18n"Copy to the right (→)")(model.setAction(_, SyncAction.CopyRight))
    val toLeft  = actionButton("←", i18n"Copy to the left (←)")(model.setAction(_, SyncAction.CopyLeft))
    val remove  = actionButton("×", i18n"Delete where only one side has it (Del)", "danger")(model.delete)
    val skip    = actionButton("–", i18n"Leave alone (Space)")(model.setAction(_, SyncAction.Skip))
    val toolSpacer = new Region
    HBox.setHgrow(toolSpacer, Priority.ALWAYS)
    val toolbar = new HBox(6, filters, toolSpacer, toRight, toLeft, remove, skip)
    toolbar.getStyleClass.add("compare-toolbar")
    toolbar.setAlignment(Pos.CENTER_LEFT)

    // --- table ----------------------------------------------------------------------------------
    def column(id: RuntimeMessage, classes: String*)(read: CompareLine => String): TableColumn[CompareLine, String] =
      val col = new TableColumn[CompareLine, String]
      col.textProperty().bind(id.text)
      col.getStyleClass.addAll(classes*)
      col.setCellValueFactory(cell => new ReadOnlyObjectWrapper(read(cell.getValue)))
      col.setSortable(false)
      col.setReorderable(false)
      col

    def fixed(col: TableColumn[CompareLine, ?], width: Double): Unit =
      col.setMinWidth(width)
      col.setPrefWidth(width)
      col.setMaxWidth(width)

    val nameColumn = new TableColumn[CompareLine, CompareLine]
    nameColumn.textProperty().bind(Texts.column("name").text)
    nameColumn.setCellValueFactory(cell => new ReadOnlyObjectWrapper(cell.getValue))
    nameColumn.setCellFactory(_ =>
      new TableCell[CompareLine, CompareLine]:
        override def updateItem(line: CompareLine, empty: Boolean): Unit =
          super.updateItem(line, empty)
          setText(null)
          if empty || line == null then setGraphic(null)
          else
            val icon = CommanderIcons.fxNode(CommanderIcons.forKey(line.iconKey))
            val name = new Label(line.name)
            val box =
              if line.folderText.isEmpty then new HBox(6, icon, name)
              else
                val folder = new Label(line.folderText + "/")
                folder.getStyleClass.add("compare-folder-prefix")
                folder.setMinWidth(Region.USE_PREF_SIZE)
                new HBox(6, icon, new HBox(0, folder, name))
            box.setAlignment(Pos.CENTER_LEFT)
            setGraphic(box)
    )
    nameColumn.getStyleClass.add("name-column")
    nameColumn.setSortable(false)
    nameColumn.setReorderable(false)
    nameColumn.setPrefWidth(280)

    val leftSize  = column(i18n"Left size", "mono-column", "numeric-column")(_.leftSize)
    val leftDate  = column(i18n"Left date", "mono-column")(_.leftDate)
    val rightDate = column(i18n"Right date", "mono-column")(_.rightDate)
    val rightSize = column(i18n"Right size", "mono-column", "numeric-column")(_.rightSize)
    fixed(leftSize, 84)
    fixed(rightSize, 84)
    fixed(leftDate, 136)
    fixed(rightDate, 136)

    val statusNames = CompareStatus.values.map(state => state -> Texts.compareStatus(state).resolveNow).toMap
    val statusColumn = column(i18n"Status", "compare-status-column")(line => statusNames(line.status))
    fixed(statusColumn, 104)

    val actionNames = SyncAction.values.map(action => action -> Texts.syncAction(action).resolveNow).toMap
    val actionColumn = new TableColumn[CompareLine, CompareLine]
    actionColumn.textProperty().bind(i18n"Action".text)
    actionColumn.getStyleClass.add("compare-action-column")
    actionColumn.setCellValueFactory(cell => new ReadOnlyObjectWrapper(cell.getValue))
    actionColumn.setSortable(false)
    actionColumn.setReorderable(false)
    actionColumn.setCellFactory(_ =>
      new TableCell[CompareLine, CompareLine]:
        private val tip = new Tooltip
        setOnMouseClicked { event =>
          if event.getButton == MouseButton.PRIMARY && event.getClickCount == 1 && !isEmpty && getItem != null then
            act(_ => model.cycle(getItem))
            event.consume()
        }
        override def updateItem(line: CompareLine, empty: Boolean): Unit =
          super.updateItem(line, empty)
          getStyleClass.removeAll(FxCompareDialog.actionClasses*)
          if empty || line == null then
            setText(null)
            setTooltip(null)
          else
            setText(FxCompareDialog.symbol(line.action))
            getStyleClass.add(FxCompareDialog.actionClass(line.action))
            tip.setText(actionNames(line.action))
            setTooltip(tip)
    )
    fixed(actionColumn, 64)

    table.getColumns.setAll(nameColumn, leftSize, leftDate, statusColumn, actionColumn, rightDate, rightSize)
    table.setRowFactory(_ =>
      new TableRow[CompareLine]:
        override def updateItem(line: CompareLine, empty: Boolean): Unit =
          super.updateItem(line, empty)
          getStyleClass.removeAll(FxCompareDialog.statusClasses*)
          if !empty && line != null then getStyleClass.add(FxCompareDialog.statusClass(line.status))
    )
    VBox.setVgrow(table, Priority.ALWAYS)

    def menuItem(title: RuntimeMessage, symbol: String)(change: Seq[CompareLine] => Unit): MenuItem =
      val item = new MenuItem
      item.textProperty().bind(title.text)
      val graphic = new Label(symbol)
      graphic.getStyleClass.add("compare-menu-symbol")
      item.setGraphic(graphic)
      item.setOnAction(_ => act(change))
      item
    table.setContextMenu(
      new ContextMenu(
        menuItem(Texts.syncAction(SyncAction.CopyRight), "→")(model.setAction(_, SyncAction.CopyRight)),
        menuItem(Texts.syncAction(SyncAction.CopyLeft), "←")(model.setAction(_, SyncAction.CopyLeft)),
        menuItem(i18n"Delete where only one side has it", "×")(model.delete),
        new SeparatorMenuItem,
        menuItem(Texts.syncAction(SyncAction.Skip), "–")(model.setAction(_, SyncAction.Skip))
      )
    )
    // The arrow keys choose the direction of the selected rows and move on, like a list of decisions.
    table.addEventFilter(
      KeyEvent.KEY_PRESSED,
      (event: KeyEvent) =>
        if !event.isControlDown && !event.isAltDown && !event.isShiftDown && !event.isMetaDown then
          val change: Option[Seq[CompareLine] => Unit] = event.getCode match
            case KeyCode.RIGHT                     => Some(model.setAction(_, SyncAction.CopyRight))
            case KeyCode.LEFT                      => Some(model.setAction(_, SyncAction.CopyLeft))
            case KeyCode.DELETE                    => Some(model.delete)
            case KeyCode.SPACE                     => Some(model.setAction(_, SyncAction.Skip))
            case _                                 => None
          change.foreach { apply =>
            act(apply, advance = true)
            event.consume()
          }
    )

    val content = new VBox(12, form, status, toolbar, table)
    content.getStyleClass.addAll("search-content", "compare-content")

    // --- dialog ---------------------------------------------------------------------------------
    val dialog = new Dialog[ButtonType]
    val pane = new ComparePane
    dialog.setDialogPane(pane)
    pane.getStyleClass.addAll("search-dialog", "compare-dialog")
    pane.setContent(content)
    pane.setPrefSize(980, 660)
    val synchronize = new ButtonType(i18n"Synchronize".resolveNow, ButtonBar.ButtonData.OK_DONE)
    val close       = new ButtonType(i18n"Close".resolveNow, ButtonBar.ButtonData.CANCEL_CLOSE)
    pane.getButtonTypes.setAll(synchronize, close)

    val syncButton = pane.lookupButton(synchronize).asInstanceOf[Button]
    syncButton.getStyleClass.add("primary")
    // The main action of the row, but never on Enter: synchronizing can delete files.
    syncButton.setDefaultButton(false)
    syncButton.disableProperty().bind(computed { !model.canSynchronize() }.asObservableBoolean)
    // Synchronizing keeps the dialog open: it compares again once the job ended.
    syncButton.addEventFilter(ActionEvent.ACTION, (event: ActionEvent) => { model.synchronize(); event.consume() })
    pane.lookupButton(close).asInstanceOf[Button].getStyleClass.add("close-button")

    Option(pane.lookup(".compare-summary")).collect { case label: Label => label }.foreach { summary =>
      summary.textProperty().bind(
        computed { (model.compared().isDefined, model.summary()) }.asObservable.flatMap { (done, text) =>
          if done then Texts.of(text).text else noText
        }
      )
    }

    def startCompare(): Unit =
      if model.compare() then table.getSelectionModel.clearSelection()

    run.setOnAction(_ => if model.running.get then model.stop() else startCompare())
    // Enter compares from the form; buttons and the table keep their own Enter.
    pane.addEventFilter(
      KeyEvent.KEY_PRESSED,
      (event: KeyEvent) =>
        if event.getCode == KeyCode.ENTER then
          Option(pane.getScene).flatMap(scene => Option(scene.getFocusOwner)) match
            case Some(_: ButtonBase)                      => ()
            case Some(focus) if isWithin(focus, table)    => ()
            case _ if model.running.get || model.syncing.get => event.consume()
            case _ =>
              startCompare()
              event.consume()
    )

    val header = DialogChrome.prepare(dialog, Texts.command("compare.sync").resolveNow)
    keymap.primaryShortcut("compare.sync").get.foreach { shortcut =>
      Seq(header.start, header.center)
        .find(_.getChildren.asScala.exists(_.getStyleClass.contains("window-title")))
        .foreach(_.getChildren.add(CommanderIcons.fxKeycap(Texts.keyLabel(shortcut))))
    }
    dialog.initModality(Modality.NONE)
    dialog.setResizable(true)
    dialog.setOnShown(_ => Platform.runLater(() => { startCompare(); table.requestFocus() }))
    dialog.setOnHidden { _ =>
      model.close()
      scope.close()
      current = current.filterNot(_._1 eq dialog)
    }
    dialog.show()
    (dialog, model)

  private def isWithin(node: Node, ancestor: Node): Boolean =
    Iterator.iterate(node)(_.getParent).takeWhile(_ != null).exists(_ eq ancestor)

private object FxCompareDialog:
  def symbol(action: SyncAction): String = action match
    case SyncAction.CopyRight                          => "→"
    case SyncAction.CopyLeft                           => "←"
    case SyncAction.DeleteLeft | SyncAction.DeleteRight => "×"
    case SyncAction.Skip                               => ""

  def actionClass(action: SyncAction): String = action match
    case SyncAction.CopyRight   => "action-copy-right"
    case SyncAction.CopyLeft    => "action-copy-left"
    case SyncAction.DeleteLeft  => "action-delete"
    case SyncAction.DeleteRight => "action-delete"
    case SyncAction.Skip        => "action-skip"

  val actionClasses: Seq[String] = SyncAction.values.toSeq.map(actionClass).distinct

  def statusClass(status: CompareStatus): String = status match
    case CompareStatus.Equal      => "compare-equal"
    case CompareStatus.LeftNewer  => "compare-left-newer"
    case CompareStatus.RightNewer => "compare-right-newer"
    case CompareStatus.Different  => "compare-different"
    case CompareStatus.LeftOnly   => "compare-left-only"
    case CompareStatus.RightOnly  => "compare-right-only"
    case CompareStatus.Mismatch   => "compare-mismatch"

  val statusClasses: Seq[String] = CompareStatus.values.toSeq.map(statusClass)

/** Dialog pane whose button row starts with the summary of what synchronizing does; the buttons
  * keep the design's order on every platform.
  */
private final class ComparePane extends DialogPane:
  override protected def createButtonBar(): Node =
    val buttons = super.createButtonBar()
    buttons match
      case bar: ButtonBar =>
        bar.setButtonMinWidth(88)
      case _ => ()
    val summary = new Label
    summary.getStyleClass.add("compare-summary")
    summary.setMinWidth(0)
    HBox.setHgrow(buttons, Priority.ALWAYS)
    val row = new HBox(8, summary, buttons)
    row.getStyleClass.add("search-footer")
    row.setAlignment(Pos.CENTER_LEFT)
    row
