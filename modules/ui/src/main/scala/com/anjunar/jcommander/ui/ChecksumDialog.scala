package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.javafx.fx.FxEnvironment
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, RuntimeMessage, i18n}
import javafx.beans.property.ReadOnlyObjectWrapper
import javafx.event.ActionEvent
import javafx.geometry.Pos
import javafx.scene.control.{
  Button,
  ButtonBar,
  ButtonType,
  Dialog,
  Label,
  ProgressBar,
  SelectionMode,
  TableCell,
  TableColumn,
  TableRow,
  TableView,
  TextField
}
import javafx.scene.input.{Clipboard, ClipboardContent, KeyCode, KeyEvent}
import javafx.scene.layout.{HBox, Priority, Region, VBox}
import javafx.stage.Modality
import scala.jdk.CollectionConverters.*

import com.anjunar.jcommander.core.{ChecksumDialog, ChecksumService, ContentService, Tasks}
import com.anjunar.jcommander.domain.{Checksums, HashAlgorithm, Item, Location}
import com.anjunar.jcommander.presentation.{ChecksumModel, ChecksumRow, ChecksumSource, ChecksumState}
import com.anjunar.jcommander.spi.Interaction
import com.anjunar.jcommander.state.StateStore
import com.anjunar.jcommander.ui.i18n.{Languages, Texts}
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.{resolveNow, text}
import com.anjunar.scalaee.ui.javafx.control.button.SegmentedBar
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.computed
import com.anjunar.scalaee.property.javafx.*

/** Dialog "Prüfsummen": hashes the chosen files with MD5, SHA-1, SHA-256 or SHA-512, compares them with
  * a pasted hash (one on the clipboard is taken right away) and saves them as a checksum file; or
  * checks the files a checksum file lists. Not modal; every call opens its own window.
  */
@Singleton
class FxChecksumDialog(
    service: ChecksumService,
    content: ContentService,
    tasks: Tasks,
    interaction: Interaction,
    store: StateStore
) extends ChecksumDialog:
  /** The algorithm the last dialog used, for the next one. */
  private var lastAlgorithm = HashAlgorithm.Sha256

  override def calculate(folder: Location, items: Seq[Item]): Unit =
    val title = items match
      case Seq(one) => one.name
      case _        => folder.name
    show(ChecksumSource.Files(folder, items), title)

  override def verify(file: Location): Unit = show(ChecksumSource.Listing(file), file.name)

  private def show(source: ChecksumSource, subject: String): Unit =
    given I18nRuntime = Languages.createRuntime(Some(store.state.settings.get.general.get.locale.get))
    val scope = FxScope.manual(error => FxEnvironment.defaultErrors.handle(error, "checksum dialog"))
    given FxScope = scope
    val model = new ChecksumModel(source, service, content, tasks, interaction, lastAlgorithm)

    def caption(title: RuntimeMessage): Label =
      val label = new Label
      label.textProperty().bind(title.text)
      label.getStyleClass.add("form-label")
      label.setMinWidth(Region.USE_PREF_SIZE)
      label

    // --- what is hashed, and with what -------------------------------------------------------------
    val head: HBox =
      if model.verifying then
        val path = new Label(source match
          case ChecksumSource.Listing(file) => file.displayString
          case _                            => ""
        )
        path.getStyleClass.addAll("mono", "checksum-path")
        path.setMinWidth(0)
        HBox.setHgrow(path, Priority.ALWAYS)
        new HBox(10, caption(i18n"Checksum file"), path)
      else
        val algorithms = new SegmentedBar[HashAlgorithm]
        HashAlgorithm.values.foreach(algorithm => algorithms.add(algorithm, algorithm.title))
        algorithms.value.bindBidirectional(model.algorithm.asFxProperty)
        algorithms.setAccessibleText(i18n"Algorithm".resolveNow)
        algorithms.setMinWidth(Region.USE_PREF_SIZE)
        val compare = new TextField
        compare.getStyleClass.addAll("mono", "checksum-expected")
        compare.textProperty().bindBidirectional(model.expected.asFxProperty)
        compare.promptTextProperty().bind(i18n"Paste a hash to compare with".text)
        HBox.setHgrow(compare, Priority.ALWAYS)
        new HBox(10, caption(i18n"Algorithm"), algorithms, caption(i18n"Compare with"), compare)
    head.setAlignment(Pos.CENTER_LEFT)

    // --- progress and status ----------------------------------------------------------------------
    val bar = new ProgressBar
    bar.getStyleClass.add("checksum-progress")
    bar.progressProperty().bind(model.progress.asObservable.map[java.lang.Number](_.fraction))
    bar.visibleProperty().bind(model.running.asObservableBoolean)
    bar.managedProperty().bind(bar.visibleProperty())
    bar.setPrefWidth(180)

    val status = new Label
    status.getStyleClass.add("checksum-status")
    status.textProperty().bind(model.status.asObservable.flatMap(message => Texts.of(message).text))
    status.setMinWidth(0)
    def mark(state: ChecksumState): Unit =
      status.pseudoClassStateChanged(FxChecksumDialog.Good, state == ChecksumState.Match)
      status.pseudoClassStateChanged(FxChecksumDialog.Bad, state == ChecksumState.Mismatch)
    // The status line turns green when a pasted hash or the whole list matches, red when not.
    computed {
      val key = model.status().key
      if Set("checksum.match", "checksum.allGood")(key) then ChecksumState.Match
      else if Set("checksum.noMatch", "checksum.verified", "checksum.invalidHash")(key) then ChecksumState.Mismatch
      else ChecksumState.Done
    }.asObservable.subscribe(state => mark(state))

    val stop = new Button
    stop.textProperty().bind(i18n"Stop".text)
    stop.getStyleClass.add("search-run")
    stop.visibleProperty().bind(model.running.asObservableBoolean)
    stop.managedProperty().bind(stop.visibleProperty())
    stop.setOnAction(_ => model.stop())
    val gap = new Region
    HBox.setHgrow(gap, Priority.ALWAYS)
    val statusRow = new HBox(10, bar, status, gap, stop)
    statusRow.getStyleClass.add("search-status")
    statusRow.setAlignment(Pos.CENTER_LEFT)

    // --- table ------------------------------------------------------------------------------------
    val table = new TableView[ChecksumRow](model.rows.asObservableList)
    table.getStyleClass.addAll("search-results", "checksum-results")
    table.setFixedCellSize(24)
    table.getSelectionModel.setSelectionMode(SelectionMode.MULTIPLE)
    table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_ALL_COLUMNS)
    val placeholder = new Label
    placeholder.textProperty().bind(
      model.running.asObservable.flatMap(active => (if active then i18n"Reading …" else i18n"No files").text)
    )
    placeholder.getStyleClass.add("muted")
    table.setPlaceholder(placeholder)

    def column(title: RuntimeMessage, classes: String*)(read: ChecksumRow => String): TableColumn[ChecksumRow, String] =
      val col = new TableColumn[ChecksumRow, String]
      col.textProperty().bind(title.text)
      col.getStyleClass.addAll(classes*)
      col.setCellValueFactory(cell => new ReadOnlyObjectWrapper(read(cell.getValue)))
      col.setSortable(false)
      col.setReorderable(false)
      col

    val nameColumn = column(Texts.column("name"))(_.name)
    nameColumn.setPrefWidth(260)
    val hashColumn = column(i18n"Checksum", "mono-column", "checksum-hash-column") { row =>
      row.hex.orElse(row.problem.map(problem => Texts.of(problem).resolveNow)).getOrElse(if row.missing then "" else "…")
    }
    hashColumn.setPrefWidth(470)
    val stateNames = ChecksumState.values.map(state => state -> Texts.checksumState(state).resolveNow).toMap
    val stateColumn = column(i18n"Result", "checksum-state-column")(row => stateNames(model.stateOf(row)))
    stateColumn.setMinWidth(110)
    stateColumn.setMaxWidth(110)
    stateColumn.visibleProperty().bind(
      computed { model.verifying || model.pasted().isDefined }.asObservableBoolean
    )
    table.getColumns.setAll(nameColumn, hashColumn, stateColumn)
    table.setRowFactory(_ =>
      new TableRow[ChecksumRow]:
        override def updateItem(row: ChecksumRow, empty: Boolean): Unit =
          super.updateItem(row, empty)
          getStyleClass.removeAll(FxChecksumDialog.stateClasses*)
          if !empty && row != null then getStyleClass.add(FxChecksumDialog.stateClass(model.stateOf(row)))
    )
    // A pasted hash changes how every row stands.
    model.pasted.asObservable.subscribe(_ => table.refresh())
    VBox.setVgrow(table, Priority.ALWAYS)

    def copy(): Unit =
      model.copyText(table.getSelectionModel.getSelectedItems.asScala.toVector).foreach { value =>
        val clip = new ClipboardContent
        clip.putString(value)
        Clipboard.getSystemClipboard.setContent(clip)
      }
    table.addEventFilter(
      KeyEvent.KEY_PRESSED,
      (event: KeyEvent) =>
        if event.isShortcutDown && event.getCode == KeyCode.C then
          copy()
          event.consume()
    )

    val body = new VBox(10, head, statusRow, table)
    body.getStyleClass.addAll("search-content", "checksum-content")

    // --- dialog -----------------------------------------------------------------------------------
    val dialog = new Dialog[ButtonType]
    val pane = dialog.getDialogPane
    pane.getStyleClass.addAll("search-dialog", "checksum-dialog")
    pane.setContent(body)
    pane.setPrefSize(940, 560)
    val copyType  = new ButtonType(i18n"Copy".resolveNow, ButtonBar.ButtonData.OTHER)
    val saveType  = new ButtonType(i18n"Save as checksum file …".resolveNow, ButtonBar.ButtonData.OTHER)
    val closeType = new ButtonType(i18n"Close".resolveNow, ButtonBar.ButtonData.CANCEL_CLOSE)
    if model.verifying then pane.getButtonTypes.setAll(copyType, closeType)
    else pane.getButtonTypes.setAll(copyType, saveType, closeType)

    val copyButton = pane.lookupButton(copyType).asInstanceOf[Button]
    copyButton.disableProperty().bind(computed { !model.rows().asSeq.exists(_.hex.isDefined) }.asObservableBoolean)
    copyButton.addEventFilter(ActionEvent.ACTION, (event: ActionEvent) => { copy(); event.consume() })
    Option(pane.lookupButton(saveType)).collect { case button: Button => button }.foreach { save =>
      save.getStyleClass.add("primary")
      save.disableProperty().bind(computed { !model.canSave() }.asObservableBoolean)
      save.addEventFilter(ActionEvent.ACTION, (event: ActionEvent) => { model.save(); event.consume() })
    }
    pane.lookupButton(closeType).getStyleClass.add("close-button")

    // A hash on the clipboard is most likely the one to check against (copied from a download page).
    if !model.verifying then
      Option(Clipboard.getSystemClipboard.getString).flatMap(Checksums.parseHash).foreach(model.expected.set)

    val title = if model.verifying then i18n"Verify checksums" else i18n"Checksums"
    DialogChrome.prepare(dialog, s"${title.resolveNow} – $subject")
    dialog.initModality(Modality.NONE)
    dialog.setResizable(true)
    dialog.setOnHidden { _ =>
      if !model.verifying then lastAlgorithm = model.algorithm.get
      model.close()
      scope.close()
    }
    dialog.show()
    model.start()

private object FxChecksumDialog:
  val Good = javafx.css.PseudoClass.getPseudoClass("good")
  val Bad  = javafx.css.PseudoClass.getPseudoClass("bad")

  def stateClass(state: ChecksumState): String = state match
    case ChecksumState.Waiting  => "checksum-waiting"
    case ChecksumState.Done     => "checksum-done"
    case ChecksumState.Match    => "checksum-match"
    case ChecksumState.Mismatch => "checksum-mismatch"
    case ChecksumState.Missing  => "checksum-missing"
    case ChecksumState.Failed   => "checksum-failed"

  val stateClasses: Seq[String] = ChecksumState.values.toSeq.map(stateClass)
