package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.i18n.{I18nRuntime, i18n}
import javafx.application.Platform
import javafx.collections.FXCollections
import javafx.scene.control.{Label, ListCell, ListView, TextField}
import javafx.scene.input.{KeyCode, KeyEvent, MouseButton, MouseEvent}
import javafx.scene.layout.{HBox, Priority, Region, VBox}
import javafx.scene.text.{Text, TextFlow}
import javafx.stage.{Stage, Window}
import scala.jdk.CollectionConverters.*

import com.anjunar.jcommander.core.{CommandPaletteDialog, CommandRegistry, Keymap}
import com.anjunar.jcommander.presentation.{CommandPaletteModel, PaletteEntry, PaletteLine}
import com.anjunar.jcommander.state.StateStore
import com.anjunar.jcommander.ui.i18n.{Languages, Texts}
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.resolveNow
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.ui.javafx.stage.PopoverWindow

/** Command palette (Ctrl+Shift+P): a search field over the list of every command that can run now,
  * at the top of the window. Enter or a click runs the command, Escape closes the palette.
  */
@Singleton
class FxCommandPalette(registry: CommandRegistry, keymap: Keymap, store: StateStore) extends CommandPaletteDialog:

  private var recent = Vector.empty[String]

  override def open(): Unit = present("")

  override def openWith(prefix: String): Unit = present(prefix)

  private def present(prefix: String): Unit =
    owner.foreach { window =>
      given I18nRuntime = Languages.createRuntime(Some(store.state.settings.get.general.get.locale.get))
      // Built-in commands carry translated titles; the own tools the names the user gave them.
      def title(id: String): Option[String] = Texts.commandTitle(id).map(_.resolveNow).orElse(registry.dynamicTitle(id))
      val entries = registry.commandIds.toVector
        .filter(id => id != "app.commandPalette" && id.startsWith(prefix) && registry.canExecuteNow(id))
        .flatMap(id => title(id).map(PaletteEntry(id, _, keymap.primaryShortcut(id).get.fold("")(Texts.keyLabel))))
      val model = new CommandPaletteModel(entries, recent, Languages.javaLocale(summon[I18nRuntime].locale.get))
      val popover = new PopoverWindow()

      val field = new TextField
      field.getStyleClass.add("palette-field")
      field.setPromptText(i18n"Type the name of a command".resolveNow)
      val list = new ListView[PaletteLine]
      list.getStyleClass.add("palette-list")
      list.setFocusTraversable(false)
      list.setPlaceholder(new Label(i18n"No command found".resolveNow))
      list.setCellFactory(_ => new PaletteCell)

      def show(lines: Vector[PaletteLine]): Unit =
        list.setItems(FXCollections.observableArrayList(lines*))
        if lines.nonEmpty then
          list.getSelectionModel.select(0)
          list.scrollTo(0)
      show(model.lines.get)
      field.textProperty().addListener((_, _, text) =>
        model.query.set(text)
        show(model.lines.get)
      )

      def run(line: Option[PaletteLine]): Unit = line.foreach { chosen =>
        recent = CommandPaletteModel.remember(recent, chosen.entry.id)
        popover.hide()
        // After the palette has closed, so that the command finds the window as it was.
        Platform.runLater(() => registry.execute(chosen.entry.id))
      }
      def selected = Option(list.getSelectionModel.getSelectedItem)
      def moveBy(delta: Int): Unit =
        val size = list.getItems.size
        if size > 0 then
          val next = math.max(0, math.min(size - 1, list.getSelectionModel.getSelectedIndex + delta))
          list.getSelectionModel.select(next)
          list.scrollTo(math.max(0, next - 4))
      field.addEventFilter(
        KeyEvent.KEY_PRESSED,
        (event: KeyEvent) =>
          event.getCode match
            case KeyCode.DOWN      => moveBy(1); event.consume()
            case KeyCode.UP        => moveBy(-1); event.consume()
            case KeyCode.PAGE_DOWN => moveBy(PageSize); event.consume()
            case KeyCode.PAGE_UP   => moveBy(-PageSize); event.consume()
            case KeyCode.ENTER     => run(selected); event.consume()
            case _                 => ()
      )
      list.addEventHandler(
        MouseEvent.MOUSE_CLICKED,
        (event: MouseEvent) => if event.getButton == MouseButton.PRIMARY then run(selected)
      )

      val content = new VBox(6, field, list)
      content.getStyleClass.add("command-palette")
      VBox.setVgrow(list, Priority.ALWAYS)
      popover.surface.getChildren.add(content)
      popover.getScene.getStylesheets.setAll(window.getScene.getStylesheets)
      popover.setOnShown(_ => field.requestFocus())
      val width = math.min(PaletteWidth, window.getWidth - 40)
      content.setPrefWidth(width)
      popover.show(window, window.getX + (window.getWidth - width) / 2, window.getY + TopOffset)
    }

  /** The JCommander window the palette belongs to: the focused one, else the first. */
  private def owner: Option[Window] =
    val windows = Window.getWindows.asScala.toVector.collect {
      case stage: Stage if stage.isShowing && stage.getScene != null && stage.getScene.getRoot.lookup("#commander") != null => stage
    }
    windows.find(_.isFocused).orElse(windows.headOption)

  private val PaletteWidth = 560.0
  private val TopOffset    = 64.0
  private val PageSize     = 8

/** A command with the letters the query matched in bold and its shortcut at the right. */
private final class PaletteCell extends ListCell[PaletteLine]:
  getStyleClass.add("palette-cell")

  override def updateItem(line: PaletteLine, empty: Boolean): Unit =
    super.updateItem(line, empty)
    setText(null)
    if empty || line == null then setGraphic(null)
    else
      val title = line.entry.title
      val hits  = line.positions.toSet
      val runs  = Vector.newBuilder[Text]
      var start = 0
      while start < title.length do
        val hit = hits.contains(start)
        var end = start + 1
        while end < title.length && hits.contains(end) == hit do end += 1
        val run = new Text(title.substring(start, end))
        run.getStyleClass.add(if hit then "palette-hit" else "palette-title")
        runs += run
        start = end
      val name = new TextFlow(runs.result()*)
      val gap  = new Region
      HBox.setHgrow(gap, Priority.ALWAYS)
      val key = new Label(line.entry.shortcut)
      key.getStyleClass.add("palette-key")
      key.setMinWidth(Region.USE_PREF_SIZE)
      val row = new HBox(12, name, gap, key)
      row.setAlignment(javafx.geometry.Pos.CENTER_LEFT)
      setGraphic(row)
