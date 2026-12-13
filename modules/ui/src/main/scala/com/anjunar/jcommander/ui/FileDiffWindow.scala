package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.javafx.fx.FxEnvironment
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, RuntimeMessage, i18n}
import javafx.application.Platform
import javafx.collections.FXCollections
import javafx.css.PseudoClass
import javafx.geometry.Pos
import javafx.scene.control.{Button, ButtonBar, ButtonType, CheckBox, Dialog, Label, ListCell, ListView, Tooltip}
import javafx.scene.input.{KeyCode, KeyEvent}
import javafx.scene.layout.{HBox, Priority, Region, VBox}
import javafx.scene.shape.Rectangle
import javafx.stage.Modality

import com.anjunar.jcommander.core.{ContentService, FileDiffLauncher, Tasks}
import com.anjunar.jcommander.domain.{DiffKind, DiffRow, Location, TextDiff}
import com.anjunar.jcommander.presentation.{DiffTexts, FileDiffModel}
import com.anjunar.jcommander.state.StateStore
import com.anjunar.jcommander.ui.i18n.{Languages, Texts}
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.{resolveNow, text}
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.Property
import com.anjunar.scalaee.property.javafx.*

/** Window "Dateien vergleichen": both texts side by side, line by line, with removed, added and
  * changed lines marked and the changed part of a line highlighted. F7 and Shift+F7 jump from
  * difference to difference. Not modal; every comparison opens its own window.
  */
@Singleton
class FxFileDiff(content: ContentService, tasks: Tasks, store: StateStore) extends FileDiffLauncher:

  override def compare(left: Location, right: Location): Unit =
    given I18nRuntime = Languages.createRuntime(Some(store.state.settings.get.general.get.locale.get))
    val scope = FxScope.manual(error => FxEnvironment.defaultErrors.handle(error, "file comparison"))
    given FxScope = scope
    val limit = math.max(1, store.state.settings.get.viewer.get.editorLimitMb.get).toLong << 20
    val model = new FileDiffModel(left, right, content, tasks, limit)

    def check(title: RuntimeMessage, value: Property[Boolean]): CheckBox =
      val box = new CheckBox
      box.textProperty().bind(title.text)
      box.selectedProperty().bindBidirectional(value.asFxBooleanProperty)
      box.setFocusTraversable(false)
      box.setMinWidth(Region.USE_PREF_SIZE)
      box

    val list = new ListView[DiffRow]
    list.getStyleClass.add("diff-list")
    list.setFixedCellSize(FxFileDiff.RowHeight)
    list.setCellFactory(_ => new DiffCell(() => model.texts.get))
    VBox.setVgrow(list, Priority.ALWAYS)
    model.rows.asObservable.subscribe(rows => list.setItems(FXCollections.observableArrayList(rows*)))

    def jump(delta: Int): Unit = model.step(delta).foreach { row =>
      list.getSelectionModel.select(row)
      list.scrollTo(math.max(0, row - 3))
    }
    def stepButton(title: RuntimeMessage, glyph: CommanderIcons.Glyph, key: String, delta: Int): Button =
      val button = new Button
      button.getStyleClass.add("step-button")
      button.setGraphic(CommanderIcons.fxNode(glyph))
      button.setFocusTraversable(false)
      val tip = new Tooltip
      tip.textProperty().bind(title.text.map[String](text => s"$text (${Texts.keyLabel(key)})"))
      button.setTooltip(tip)
      button.disableProperty().bind(model.blocks.asObservable.map[java.lang.Boolean](_.isEmpty))
      button.setOnAction(_ => jump(delta))
      button

    val status = new Label
    status.getStyleClass.add("diff-status")
    status.textProperty().bind(model.status.asObservable.flatMap(message => Texts.of(message).text))
    val gap = new Region
    HBox.setHgrow(gap, Priority.ALWAYS)
    val toolbar = new HBox(
      6,
      stepButton(i18n"Previous difference", CommanderIcons.up, "Shift+F7", -1),
      stepButton(i18n"Next difference", CommanderIcons.down, "F7", 1),
      status,
      gap,
      check(i18n"Ignore whitespace", model.ignoreWhitespace),
      check(i18n"Ignore case", model.ignoreCase)
    )
    toolbar.getStyleClass.add("viewer-toolbar")
    toolbar.setAlignment(Pos.CENTER_LEFT)

    def path(location: Location): Label =
      val label = new Label(location.displayString)
      label.getStyleClass.addAll("mono", "diff-path")
      label.setMinWidth(0)
      label.setPrefWidth(0)
      label.setMaxWidth(Double.MaxValue)
      HBox.setHgrow(label, Priority.ALWAYS)
      label
    val paths = new HBox(path(left), path(right))
    paths.getStyleClass.add("diff-paths")

    val body = new VBox(8, toolbar, paths, list)
    body.getStyleClass.add("diff-content")

    val dialog = new Dialog[ButtonType]
    val pane = dialog.getDialogPane
    pane.getStyleClass.add("diff-dialog")
    pane.setContent(body)
    pane.setPrefSize(1100, 720)
    val close = new ButtonType(i18n"Close".resolveNow, ButtonBar.ButtonData.CANCEL_CLOSE)
    pane.getButtonTypes.setAll(close)
    pane.lookupButton(close).getStyleClass.add("close-button")
    pane.addEventFilter(
      KeyEvent.KEY_PRESSED,
      (event: KeyEvent) =>
        val next = event.getCode == KeyCode.F7 || (event.isAltDown && event.getCode == KeyCode.DOWN)
        val back = event.getCode == KeyCode.F7 && event.isShiftDown || (event.isAltDown && event.getCode == KeyCode.UP)
        if back then { jump(-1); event.consume() }
        else if next then { jump(1); event.consume() }
    )

    DialogChrome.prepare(dialog, s"${left.name}  ↔  ${right.name}")
    dialog.initModality(Modality.NONE)
    dialog.setResizable(true)
    dialog.setOnShown(_ => Platform.runLater(() => list.requestFocus()))
    dialog.setOnHidden { _ =>
      model.close()
      scope.close()
    }
    dialog.show()

private object FxFileDiff:
  final val RowHeight = 20.0

/** A row of the comparison: line number and text of each side, half the width each. */
private final class DiffCell(texts: () => Option[DiffTexts]) extends ListCell[DiffRow]:
  getStyleClass.add("diff-cell")

  override def updateItem(row: DiffRow, empty: Boolean): Unit =
    super.updateItem(row, empty)
    setText(null)
    if empty || row == null then setGraphic(null)
    else
      texts() match
        case None => setGraphic(null)
        case Some(loaded) =>
          def line(side: Vector[String], at: Option[Int]): Option[String] = at.filter(side.indices.contains).map(side)
          val leftText  = line(loaded.left, row.left)
          val rightText = line(loaded.right, row.right)
          val ranges = (leftText, rightText) match
            case (Some(l), Some(r)) if row.kind == DiffKind.Changed =>
              val (onLeft, onRight) = TextDiff.inline(l, r)
              (Some(onLeft), Some(onRight))
            case _ => (None, None)
          val leftSide  = DiffCell.side(row.left, leftText, ranges._1, DiffCell.state(row.kind, left = true))
          val rightSide = DiffCell.side(row.right, rightText, ranges._2, DiffCell.state(row.kind, left = false))
          setGraphic(new HBox(leftSide, rightSide))

private object DiffCell:
  private val Removed = PseudoClass.getPseudoClass("removed")
  private val Added   = PseudoClass.getPseudoClass("added")
  private val Changed = PseudoClass.getPseudoClass("changed")
  private val Missing = PseudoClass.getPseudoClass("missing")

  def state(kind: DiffKind, left: Boolean): Option[PseudoClass] = kind match
    case DiffKind.Same     => None
    case DiffKind.Changed  => Some(Changed)
    case DiffKind.Deleted  => Some(if left then Removed else Missing)
    case DiffKind.Inserted => Some(if left then Missing else Added)

  /** One half: the line number, then the text; a changed part of the line is set off. Lines wider
    * than the half are cut at its edge.
    */
  def side(number: Option[Int], text: Option[String], changed: Option[(Int, Int)], state: Option[PseudoClass]): HBox =
    val numberLabel = new Label(number.fold("")(n => (n + 1).toString))
    numberLabel.getStyleClass.addAll("mono", "diff-number")
    numberLabel.setMinWidth(Region.USE_PREF_SIZE)
    val parts = text.toSeq.flatMap { value =>
      val (start, end) = changed.getOrElse((value.length, value.length))
      Seq(value.substring(0, start) -> false, value.substring(start, end) -> true, value.substring(end) -> false)
        .filter(_._1.nonEmpty)
    }
    val labels = parts.map { (part, highlighted) =>
      val label = new Label(part.replace("\t", "    "))
      label.getStyleClass.addAll("mono", if highlighted then "diff-inline" else "diff-text")
      label.setMinWidth(Region.USE_PREF_SIZE)
      label
    }
    val half = new HBox((numberLabel +: labels)*)
    half.getStyleClass.add("diff-side")
    half.setAlignment(Pos.CENTER_LEFT)
    half.setMinWidth(0)
    half.setPrefWidth(0)
    half.setMaxWidth(Double.MaxValue)
    HBox.setHgrow(half, Priority.ALWAYS)
    val clip = new Rectangle
    clip.widthProperty().bind(half.widthProperty())
    clip.heightProperty().bind(half.heightProperty())
    half.setClip(clip)
    state.foreach(half.pseudoClassStateChanged(_, true))
    half
