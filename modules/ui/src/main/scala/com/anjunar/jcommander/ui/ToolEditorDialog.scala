package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.javafx.fx.FxEnvironment
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, RuntimeMessage, i18n}
import com.anjunar.scalaee.ui.i18n.I18n.named
import com.anjunar.scalaee.ui.javafx.input.KeyChord
import javafx.geometry.{HPos, Pos}
import javafx.scene.control.{Button, ButtonBar, ButtonType, Dialog, Label, ListCell, ListView, TextField, Tooltip}
import javafx.scene.input.{KeyCode, KeyEvent}
import javafx.scene.layout.{ColumnConstraints, GridPane, HBox, Priority, Region, VBox}
import javafx.stage.FileChooser

import com.anjunar.jcommander.core.{Keymap, ToolEditor, Tools}
import com.anjunar.jcommander.domain.ToolContext
import com.anjunar.jcommander.presentation.ToolsModel
import com.anjunar.jcommander.state.{StateStore, ToolDefinition}
import com.anjunar.jcommander.ui.i18n.{Languages, Texts}
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.{fixedText, noText, resolveNow, text}
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.{Property, computed}
import com.anjunar.scalaee.property.javafx.*

/** Dialog "Eigene Werkzeuge": the user's own programs with name, program, arguments with
  * placeholders, start folder and key; beside them the command line the chosen one would start
  * with right now. OK saves the list.
  */
@Singleton
class FxToolEditor(store: StateStore, keymap: Keymap) extends ToolEditor:

  override def edit(context: ToolContext): Unit =
    given I18nRuntime = Languages.createRuntime(Some(store.state.settings.get.general.get.locale.get))
    val scope = FxScope.manual(error => FxEnvironment.defaultErrors.handle(error, "tool editor"))
    given FxScope = scope
    val model = new ToolsModel(store.state.settings.get.tools.snapshot, context)

    // --- the list of tools ------------------------------------------------------------------------
    val list = new ListView[ToolDefinition](model.tools.asObservableList)
    list.getStyleClass.add("tool-list")
    list.setPrefWidth(220)
    list.setCellFactory(_ =>
      new ListCell[ToolDefinition]:
        override def updateItem(tool: ToolDefinition, empty: Boolean): Unit =
          super.updateItem(tool, empty)
          setText(if empty || tool == null then null else if tool.name.trim.isEmpty then "…" else tool.name)
    )
    val placeholder = new Label
    placeholder.textProperty().bind(i18n"No tools yet".text)
    placeholder.getStyleClass.add("muted")
    list.setPlaceholder(placeholder)
    model.selected.asObservable.subscribe { index =>
      if list.getSelectionModel.getSelectedIndex != index then
        if index >= 0 then list.getSelectionModel.select(index) else list.getSelectionModel.clearSelection()
    }
    list.getSelectionModel.selectedIndexProperty().addListener((_, _, index) =>
      if index.intValue >= 0 && index.intValue != model.selected.get then model.selected.set(index.intValue)
    )
    VBox.setVgrow(list, Priority.ALWAYS)

    def small(glyph: String, tip: RuntimeMessage)(action: => Unit): Button =
      val button = new Button(glyph)
      button.getStyleClass.add("tool-list-button")
      val tooltip = new Tooltip
      tooltip.textProperty().bind(tip.text)
      button.setTooltip(tooltip)
      button.setOnAction(_ => action)
      button
    val nothing = computed { model.selected() < 0 }.asObservableBoolean
    val add    = small("+", i18n"New tool")(model.add(i18n"New tool".resolveNow))
    val remove = small("−", i18n"Remove tool")(model.remove())
    val up     = small("↑", i18n"Move up")(model.move(-1))
    val down   = small("↓", i18n"Move down")(model.move(1))
    Seq(remove, up, down).foreach(_.disableProperty().bind(nothing))
    val listButtons = new HBox(4, add, remove, up, down)
    val left = new VBox(6, list, listButtons)

    // --- the fields of the chosen tool ------------------------------------------------------------
    def caption(title: RuntimeMessage): Label =
      val label = new Label
      label.textProperty().bind(title.text)
      label.getStyleClass.add("form-label")
      label.setMinWidth(Region.USE_PREF_SIZE)
      label

    def field(value: Property[String], mono: Boolean = true): TextField =
      val input = new TextField
      if mono then input.getStyleClass.add("mono")
      input.textProperty().bindBidirectional(value.asFxProperty)
      input.disableProperty().bind(nothing)
      input.setMaxWidth(Double.MaxValue)
      input

    val name      = field(model.name, mono = false)
    val program   = field(model.program)
    val arguments = field(model.arguments)
    val directory = field(model.directory)
    directory.promptTextProperty().bind(i18n"Empty: the folder of the active panel".text)
    arguments.promptTextProperty().bind(i18n"For example %p, or --line 1 %p".text)

    val browse = new Button
    browse.textProperty().bind(i18n"Choose …".text)
    browse.disableProperty().bind(nothing)
    browse.setMinWidth(Region.USE_PREF_SIZE)
    val programRow = new HBox(8, program, browse)
    HBox.setHgrow(program, Priority.ALWAYS)

    // The key field takes the key pressed in it; Backspace or Delete clears it.
    val key = new TextField
    key.getStyleClass.addAll("mono", "tool-key")
    key.setEditable(false)
    key.disableProperty().bind(nothing)
    key.promptTextProperty().bind(i18n"Press the key combination".text)
    model.key.asObservable.subscribe(value => key.setText(Option(value).filter(_.nonEmpty).fold("")(Texts.keyLabel)))
    key.addEventFilter(
      KeyEvent.KEY_PRESSED,
      (event: KeyEvent) =>
        val plain = !event.isControlDown && !event.isAltDown && !event.isMetaDown && !event.isShiftDown
        event.getCode match
          case KeyCode.TAB | KeyCode.ESCAPE | KeyCode.ENTER if plain => ()
          case KeyCode.BACK_SPACE | KeyCode.DELETE if plain =>
            model.key.set("")
            event.consume()
          case code if code.isModifierKey => event.consume()
          case _ =>
            KeyChord.fromEvent(event).foreach(chord => model.key.set(Keymap.normalizeKey(chord.format)))
            event.consume()
    )
    val keyNote = new Label
    keyNote.getStyleClass.addAll("muted", "tool-key-note")
    keyNote.textProperty().bind(
      model.key.asObservable.flatMap { value =>
        val chord = Keymap.normalizeKey(value)
        val taken = Option
          .when(chord.nonEmpty)(keymap.resolve(chord, Seq("view:list", "panel", "global")))
          .flatten
          .filterNot(_.startsWith(Tools.Prefix))
        taken.fold(noText)(command => i18n"Replaces “${named("command", Texts.command(command).resolveNow)}”".text)
      }
    )
    val keyRow = new HBox(10, key, keyNote)
    keyRow.setAlignment(Pos.CENTER_LEFT)
    key.setPrefWidth(180)

    val form = new GridPane
    form.getStyleClass.add("tool-form")
    form.setHgap(10)
    form.setVgap(8)
    val labels = new ColumnConstraints
    labels.setHalignment(HPos.LEFT)
    val inputs = new ColumnConstraints
    inputs.setHgrow(Priority.ALWAYS)
    inputs.setFillWidth(true)
    form.getColumnConstraints.setAll(labels, inputs)
    form.addRow(0, caption(i18n"Name"), name)
    form.addRow(1, caption(i18n"Program"), programRow)
    form.addRow(2, caption(i18n"Arguments"), arguments)
    form.addRow(3, caption(i18n"Start in"), directory)
    form.addRow(4, caption(i18n"Key"), keyRow)

    val preview = new Label
    preview.getStyleClass.addAll("mono", "tool-preview")
    preview.setWrapText(true)
    preview.setMaxWidth(Double.MaxValue)
    preview.textProperty().bind(
      model.preview.asObservable.flatMap(_.fold(problem => Texts.of(problem).text, line => fixedText(line)))
    )
    def pseudo(problem: Boolean): Unit =
      preview.pseudoClassStateChanged(javafx.css.PseudoClass.getPseudoClass("problem"), problem)
    model.preview.asObservable.subscribe(result => pseudo(result.isLeft))

    val help = new Label(
      Seq(
        "%p" -> i18n"path of the file under the cursor",
        "%n" -> i18n"its name",
        "%o" -> i18n"its name without extension",
        "%e" -> i18n"its extension",
        "%d" -> i18n"folder of the active panel",
        "%t" -> i18n"folder of the other panel",
        "%s" -> i18n"paths of all selected entries",
        "%%" -> i18n"a percent sign"
      ).map((code, meaning) => s"$code  ${meaning.resolveNow}").mkString("\n")
    )
    help.getStyleClass.addAll("mono", "tool-help")

    val right = new VBox(12, form, caption(i18n"Starts as"), preview, caption(i18n"Placeholders"), help)
    HBox.setHgrow(right, Priority.ALWAYS)
    val body = new HBox(16, left, right)
    body.getStyleClass.add("tool-editor")

    // --- dialog -----------------------------------------------------------------------------------
    val dialog = new Dialog[ButtonType]
    val pane = dialog.getDialogPane
    pane.getStyleClass.add("tool-dialog")
    pane.setContent(body)
    pane.setPrefSize(860, 520)
    val save   = new ButtonType(i18n"Save".resolveNow, ButtonBar.ButtonData.OK_DONE)
    val cancel = new ButtonType(i18n"Cancel".resolveNow, ButtonBar.ButtonData.CANCEL_CLOSE)
    pane.getButtonTypes.setAll(save, cancel)
    val saveButton = pane.lookupButton(save).asInstanceOf[Button]
    saveButton.getStyleClass.add("primary")
    saveButton.disableProperty().bind(computed { model.problem().isDefined }.asObservableBoolean)
    val problem = new Label
    problem.getStyleClass.add("tool-problem")
    problem.textProperty().bind(
      model.problem.asObservable.flatMap(found => found.fold(noText)(message => Texts.of(message).text))
    )
    right.getChildren.add(problem)

    browse.setOnAction { _ =>
      val chooser = new FileChooser
      chooser.setTitle(i18n"Choose the program".resolveNow)
      Option(chooser.showOpenDialog(pane.getScene.getWindow)).foreach(file => model.program.set(file.getAbsolutePath))
    }

    DialogChrome.prepare(dialog, i18n"Own tools".resolveNow)
    dialog.setResizable(true)
    dialog.setOnShown(_ => if model.tools.isEmpty then model.add(i18n"New tool".resolveNow))
    val answer = dialog.showAndWait()
    if answer.isPresent && answer.get == save && model.problem.get.isEmpty then
      store.state.settings.get.tools.setAll(model.result)
      // Saved right away, not only on quitting: the tools are the user's work.
      store.scheduleSave()
    model.close()
    scope.close()
