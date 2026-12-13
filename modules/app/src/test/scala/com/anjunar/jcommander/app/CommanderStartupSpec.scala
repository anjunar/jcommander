package com.anjunar.jcommander.app

import java.awt.{GraphicsEnvironment, MouseInfo, Robot as AwtRobot}
import java.awt.event.InputEvent
import java.nio.ByteBuffer
import java.nio.file.{Files, Path}
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.util.concurrent.{CountDownLatch, FutureTask, TimeUnit}
import scala.jdk.CollectionConverters.*
import scala.util.Try

import javafx.application.Platform
import javafx.event.{ActionEvent, Event, EventHandler}
import javafx.geometry.Point2D
import javafx.scene.Node
import javafx.scene.control.{Button, ButtonBar, ButtonType, ComboBox, DialogPane, Label, TableRow, TableView, TabPane, TextField}
import javafx.scene.input.{DragEvent, KeyCode, KeyEvent, MouseButton, MouseEvent}
import javafx.scene.robot.Robot
import javafx.stage.Stage
import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.{Checksums, Location}
import com.anjunar.jcommander.presentation.{ChecksumRow, FileRow}

final class CommanderStartupSpec extends AnyFunSuite:
  private def onFx[A](body: => A): A =
    val task = new FutureTask[A](() => body)
    Platform.runLater(task)
    task.get(5, TimeUnit.SECONDS)

  test("the production entry point renders local panels, dispatches keys and saves the session"):
    assume(!GraphicsEnvironment.isHeadless, "JavaFX requires a display")
    val dir = Files.createTempDirectory("jcommander-startup")
    val left = Files.createDirectory(dir.resolve("left"))
    val crossVolumeDirectory = sys.env.get("JCOMMANDER_VERIFY_CROSS_VOLUME_DIR")
    val right = crossVolumeDirectory match
      case Some(path) => Files.createTempDirectory(Path.of(path), "jcommander-startup-right-")
      case None       => Files.createDirectory(dir.resolve("right"))
    val file = Files.writeString(left.resolve("listed.txt"), "test")
    val copy = right.resolve(file.getFileName)
    val moveSource = Files.writeString(right.resolve("move-me.txt"), "move test")
    val moveTarget = left.resolve(moveSource.getFileName)
    val external = right.resolve("external.txt")
    val renamed = right.resolve("renamed.txt")
    val dropFolder = Files.createDirectory(right.resolve("drop-here"))
    val droppedCopy = dropFolder.resolve(file.getFileName)
    val droppedMove = dropFolder.resolve(renamed.getFileName)
    val config = dir.resolve("config.json")
    val verifyNativeCopy = System.getProperty("os.name").startsWith("Windows") &&
      Option(System.getProperty("jcommander.native.library")).exists(path => Files.isRegularFile(Path.of(path))) &&
      Seq(left, right).forall(path => Files.getFileStore(path).supportsFileAttributeView(classOf[UserDefinedFileAttributeView]))
    val streamName = "jcommander-test"
    if verifyNativeCopy then
      Seq(file, moveSource).foreach { path =>
        Files.getFileAttributeView(path, classOf[UserDefinedFileAttributeView]).write(streamName, ByteBuffer.wrap(Array[Byte](42)))
      }
    val launch = new FutureTask[Unit](() => Main.main(Array("--config", config.toString, left.toString, right.toString)))
    val thread = new Thread(launch, "jcommander-startup-test")
    thread.setDaemon(true)
    thread.start()

    def stage: Option[Stage] =
      javafx.stage.Window.getWindows.asScala.collectFirst {
        case window: Stage if window.isShowing && window.getTitle == "JCommander" => window
      }

    def press(target: Node, code: KeyCode, ctrl: Boolean = false, shift: Boolean = false): Unit =
      Event.fireEvent(target, new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, shift, ctrl, false, false))

    def select(path: Path): TableView[FileRow] =
      val location = Location.fromLocalPath(path)
      val candidates = tables(stage.get).filter(_.getItems.asScala.exists(_.item.location == location))
      // A list in a tab that is not selected is visible itself but sits in hidden tab content, and the
      // focus cannot go there; Ctrl+T leaves the left folder in two tabs.
      def shown(node: Node): Boolean = Iterator.iterate(node)(_.getParent).takeWhile(_ != null).forall(_.isVisible)
      val table = candidates.find(shown).getOrElse(candidates.head)
      table.requestFocus()
      table.getSelectionModel.select(table.getItems.asScala.indexWhere(_.item.location == location))
      table

    def confirmTransfer(): Unit = Platform.runLater { () =>
      val prompt = javafx.stage.Window.getWindows.asScala.iterator
        .filter(_.isShowing)
        .map(_.getScene.getRoot)
        .collectFirst { case dialog: DialogPane => dialog }
        .get
      prompt.lookupButton(ButtonType.OK).asInstanceOf[Button].fire()
    }

    def assertStream(path: Path): Unit =
      if verifyNativeCopy then
        val stream = ByteBuffer.allocate(1)
        assert(Files.getFileAttributeView(path, classOf[UserDefinedFileAttributeView]).read(streamName, stream) == 1)
        assert(stream.get(0) == 42)

    def editor: Option[TextField] = Option(stage.get.getScene.getRoot.lookup(".table-text-editor")).collect {
      case field: TextField => field
    }

    try
      if crossVolumeDirectory.isDefined then
        assert(Files.getFileStore(left) != Files.getFileStore(right))
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
      var ready = false
      while !ready && !launch.isDone && System.nanoTime() < deadline do
        ready = Try(onFx {
          stage.exists { window =>
            tables(window).exists(_.getItems.asScala.exists(_.name == "listed.txt"))
          }
        }).getOrElse(false)
        if !ready then Thread.sleep(25)
      if launch.isDone then launch.get()
      assert(ready, "Production window did not show the start directory")

      onFx {
        val root = stage.get.getScene.getRoot
        val panels = root.lookupAll(".panel-tabs").asScala.collect { case tabs: TabPane => tabs }.toVector
        assert(panels.size == 2)
        val table = tables(stage.get).find(_.getItems.asScala.exists(_.name == "listed.txt")).get
        table.requestFocus()
        val row = table.getItems.asScala.indexWhere(_.name == "listed.txt")
        table.getSelectionModel.select(row)
        press(table, KeyCode.INSERT)
        assert(table.getItems.get(row).marked)
        confirmTransfer()
        press(table, KeyCode.F5)
        val panel = panels.find(_.getTabs.get(0).getText == "left").get
        press(table, KeyCode.T, ctrl = true)
        assert(panel.getTabs.size() == 2)
        assert(panel.getSelectionModel.getSelectedIndex == 1)
      }
      val copyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      var sourceAndCopyVisible = false
      while !sourceAndCopyVisible && System.nanoTime() < copyDeadline do
        sourceAndCopyVisible = onFx {
          tables(stage.get).count(_.getItems.asScala.exists(_.name == "listed.txt")) >= 2 &&
            tables(stage.get).exists(table =>
              table.getItems.asScala.exists(row => row.name == "listed.txt" && row.item.location == Location.fromLocalPath(copy))
            )
        }
        if !sourceAndCopyVisible then Thread.sleep(25)
      assert(sourceAndCopyVisible, "The F5 copy did not refresh the target file list")
      assert(Files.readString(copy) == "test")
      assertStream(copy)

      onFx {
        val source = select(moveSource)
        confirmTransfer()
        press(source, KeyCode.F6)
      }
      awaitFx {
        val dialogs = onFx(javafx.stage.Window.getWindows.asScala.iterator.filter(_.isShowing)
          .map(_.getScene.getRoot).collect { case dialog: DialogPane => dialog }
          .flatMap(_.lookupAll(".label").asScala.collect { case label: Label => label.getText }).mkString(", "))
        s"The F6 move did not refresh the target file list (source present=${Files.exists(moveSource)}, target present=${Files.exists(moveTarget)}, dialogs=$dialogs)"
      } {
        tables(stage.get).exists(_.getItems.asScala.exists(_.item.location == Location.fromLocalPath(moveTarget)))
      }
      assert(!Files.exists(moveSource))
      assert(Files.readString(moveTarget) == "move test")
      assertStream(moveTarget)

      Files.writeString(external, "external change")
      val watchDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      var externalVisible = false
      while !externalVisible && System.nanoTime() < watchDeadline do
        externalVisible = onFx(tables(stage.get).exists(_.getItems.asScala.exists(_.name == "external.txt")))
        if !externalVisible then Thread.sleep(25)
      assert(externalVisible, "A file created outside the application did not reach the target list")

      onFx(press(select(external), KeyCode.F2))
      awaitFx("F2 did not open a cell editor")(editor.isDefined)
      onFx {
        val field = editor.get
        assert(field.getText == "external.txt")
        field.setText("cancelled.txt")
        press(field, KeyCode.ESCAPE)
      }
      awaitFx("Escape did not close the editor")(editor.isEmpty)
      assert(Files.exists(external))
      assert(!Files.exists(right.resolve("cancelled.txt")))

      onFx(press(select(external), KeyCode.F2))
      awaitFx("F2 did not reopen the cell editor")(editor.isDefined)
      onFx {
        val field = editor.get
        field.setText("renamed.txt")
        Event.fireEvent(field, new ActionEvent())
      }
      awaitFx("The renamed file did not appear in the list") {
        tables(stage.get).exists(_.getItems.asScala.exists(_.item.location == Location.fromLocalPath(renamed)))
      }
      assert(Files.readString(renamed) == "external change")
      assert(!Files.exists(external))

      // Num+ marks by pattern and Num− unmarks; the character the key types afterwards changes
      // nothing, so Num * inverts once.
      def answerPattern(pattern: String): Unit = Platform.runLater { () =>
        val prompt = javafx.stage.Window.getWindows.asScala.iterator
          .filter(_.isShowing)
          .map(_.getScene.getRoot)
          .collectFirst { case dialog: DialogPane => dialog }
          .get
        prompt.lookup(".combo-box").asInstanceOf[ComboBox[?]].getEditor.setText(pattern)
        val ok = prompt.getButtonTypes.asScala.find(_.getButtonData == ButtonBar.ButtonData.OK_DONE).get
        prompt.lookupButton(ok).asInstanceOf[Button].fire()
      }
      def typed(target: Node, character: String): Unit =
        Event.fireEvent(target, new KeyEvent(KeyEvent.KEY_TYPED, character, "", KeyCode.UNDEFINED, false, false, false, false))
      def marked(table: TableView[FileRow]): Set[String] = table.getItems.asScala.filter(_.marked).map(_.name).toSet
      onFx {
        val table = select(renamed)
        answerPattern("*.txt | list*")
        press(table, KeyCode.ADD)
        typed(table, "+")
        assert(marked(table) == Set("renamed.txt"))
        press(table, KeyCode.MULTIPLY)
        typed(table, "*")
        assert(marked(table) == Set("drop-here", "listed.txt"))
        answerPattern("*/")
        press(table, KeyCode.SUBTRACT)
        typed(table, "-")
        assert(marked(table) == Set("listed.txt"))
        answerPattern("*")
        press(table, KeyCode.SUBTRACT)
        assert(marked(table).isEmpty)
      }

      // Ctrl+Shift+P opens the command palette over the window; Enter runs the best match.
      def palette: Option[javafx.scene.Parent] = javafx.stage.Window.getWindows.asScala.iterator
        .filter(window => window.isShowing && window.isInstanceOf[javafx.stage.PopupWindow])
        .map(_.getScene.getRoot.lookup(".command-palette"))
        .collectFirst { case node: javafx.scene.Parent => node }
      def tabCount: Int = stage.get.getScene.getRoot.lookupAll(".panel-tabs").asScala.toVector.collect { case tabs: TabPane => tabs.getTabs.size }.sum
      val tabsBefore = onFx(tabCount)
      onFx(press(select(renamed), KeyCode.P, ctrl = true, shift = true))
      awaitFx("Ctrl+Shift+P did not open the command palette")(palette.isDefined)
      onFx {
        val field = palette.get.lookup(".palette-field").asInstanceOf[TextField]
        field.setText("tab.new")
        press(field, KeyCode.ENTER)
      }
      awaitFx("The command palette did not run the chosen command")(palette.isEmpty && tabCount == tabsBefore + 1)

      // Ctrl+Shift+D compares the file under the cursor with the one of the same name in the other panel.
      def diffDialog: Option[DialogPane] = javafx.stage.Window.getWindows.asScala.iterator
        .filter(_.isShowing)
        .map(_.getScene.getRoot)
        .collectFirst { case pane: DialogPane if pane.getStyleClass.contains("diff-dialog") => pane }
      def diffStatus: String = diffDialog.flatMap(pane => Option(pane.lookup(".diff-status"))).collect { case label: Label => label.getText }.getOrElse("")
      // The tab the palette opened lists the right folder in the background; the copy has to be there.
      awaitFx("The new tab did not list the right folder") {
        tables(stage.get).count(_.getItems.asScala.exists(_.item.location == Location.fromLocalPath(copy))) >= 2
      }
      // A key reaches the panel whose list has the keyboard focus; after the palette the window may
      // get it back a moment later.
      def focusList(path: Path): TableView[FileRow] =
        val table = onFx {
          stage.get.requestFocus()
          select(path)
        }
        def owner: String = Option(stage.get.getScene.getFocusOwner) match
          case Some(other: TableView[?]) =>
            val names = other.getItems.asScala.collect { case row: FileRow => row.name }.take(4).mkString(", ")
            s"the list with $names, same list: ${other eq table}, visible: ${other.isVisible}, in window: ${other.getScene eq stage.get.getScene}"
          case other => other.map(_.getClass.getSimpleName).getOrElse("nothing")
        awaitFx(
          s"The list with ${path.getFileName} did not get the keyboard focus " +
            s"(window in the foreground: ${onFx(stage.get.isFocused)}, focus owner: ${onFx(owner)}, " +
            s"candidates: ${onFx(tables(stage.get).count(_.getItems.asScala.exists(_.item.location == Location.fromLocalPath(path))))})"
        )(table.isFocused)
        table
      val leftList = focusList(file)
      onFx(press(leftList, KeyCode.D, ctrl = true, shift = true))
      def statusLine: String = Option(stage.get.getScene.getRoot.lookup("#status-line")).collect { case label: Label => label.getText }.getOrElse("")
      awaitFx(s"Ctrl+Shift+D did not compare the two files (status line: ${onFx(statusLine)}, window: ${onFx(diffStatus)})") {
        diffDialog.exists(_.lookup(".diff-list").asInstanceOf[javafx.scene.control.ListView[?]].getItems.size == 1) &&
          diffStatus.nonEmpty && !diffStatus.contains("…")
      }
      onFx {
        val pane = diffDialog.get
        pane.lookupButton(pane.getButtonTypes.get(0)).asInstanceOf[Button].fire()
      }
      awaitFx("The comparison window did not close")(diffDialog.isEmpty)

      // "Checksums" from the command palette hashes the file under the cursor with SHA-256.
      def checksumDialog: Option[DialogPane] = javafx.stage.Window.getWindows.asScala.iterator
        .filter(_.isShowing)
        .map(_.getScene.getRoot)
        .collectFirst { case pane: DialogPane if pane.getStyleClass.contains("checksum-dialog") => pane }
      val fileHash = Checksums.hex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
      val fileList = focusList(file)
      onFx(press(fileList, KeyCode.P, ctrl = true, shift = true))
      awaitFx("Ctrl+Shift+P did not open the command palette again")(palette.isDefined)
      onFx {
        val field = palette.get.lookup(".palette-field").asInstanceOf[TextField]
        field.setText("file.checksum")
        press(field, KeyCode.ENTER)
      }
      awaitFx("The checksum dialog did not hash the file") {
        checksumDialog.exists(
          _.lookup(".checksum-results").asInstanceOf[TableView[?]].getItems.asScala
            .collect { case row: ChecksumRow => row }
            .exists(row => row.name == file.getFileName.toString && row.hex.contains(fileHash))
        )
      }
      onFx {
        val pane  = checksumDialog.get
        val close = pane.getButtonTypes.asScala.find(_.getButtonData == ButtonBar.ButtonData.CANCEL_CLOSE).get
        pane.lookupButton(close).asInstanceOf[Button].fire()
      }
      awaitFx("The checksum dialog did not close")(checksumDialog.isEmpty)

      // "Run tool …" without any tool yet opens "Own tools …"; a saved tool is then offered to run.
      def toolDialog: Option[DialogPane] = javafx.stage.Window.getWindows.asScala.iterator
        .filter(_.isShowing)
        .map(_.getScene.getRoot)
        .collectFirst { case pane: DialogPane if pane.getStyleClass.contains("tool-dialog") => pane }
      def runFromPalette(command: String): Unit =
        val list = focusList(file)
        onFx(press(list, KeyCode.P, ctrl = true, shift = true))
        awaitFx(s"Ctrl+Shift+P did not open the command palette for $command")(palette.isDefined)
        // The tool dialog waits for its answer; the key goes in without waiting for it.
        Platform.runLater { () =>
          val field = palette.get.lookup(".palette-field").asInstanceOf[TextField]
          field.setText(command)
          press(field, KeyCode.ENTER)
        }
      runFromPalette("tool.run")
      awaitFx("Run tool did not open the dialog of the own tools")(toolDialog.isDefined)
      onFx {
        val pane   = toolDialog.get
        val fields = pane.lookupAll(".text-field").asScala.collect { case field: TextField => field }.toVector
        val tools = pane.lookup(".tool-list").asInstanceOf[javafx.scene.control.ListView[?]].getItems.size
        assert(tools == 1)
        // Name and program are the fields of the first two rows of the form.
        val form = pane.lookup(".tool-form").asInstanceOf[javafx.scene.layout.GridPane]
        def inRow(row: Int): TextField = form.getChildren.asScala
          .filter(node => Option(javafx.scene.layout.GridPane.getRowIndex(node)).contains(row) && Option(javafx.scene.layout.GridPane.getColumnIndex(node)).contains(1))
          .flatMap(node => (node +: node.lookupAll(".text-field").asScala.toVector).collectFirst { case field: TextField => field })
          .head
        inRow(0).setText("Notes")
        inRow(1).setText("notepad")
        val problem = Option(pane.lookup(".tool-problem")).collect { case label: Label => label.getText }.getOrElse("")
        assert(problem.isEmpty, s"The dialog refuses to save: $problem (fields: ${fields.map(_.getText).mkString(", ")})")
        val save = pane.getButtonTypes.asScala.find(_.getButtonData == ButtonBar.ButtonData.OK_DONE).get
        pane.lookupButton(save).asInstanceOf[Button].fire()
      }
      awaitFx("The dialog of the own tools did not close")(toolDialog.isEmpty)
      awaitFx("The tool was not saved")(Try(Files.readString(config)).toOption.exists(_.contains("\"notepad\"")))
      runFromPalette("tool.run")
      def offered: String = palette.fold("no palette")(_.lookup(".palette-list").asInstanceOf[javafx.scene.control.ListView[?]].getItems.asScala.mkString("; "))
      awaitFx(s"Run tool did not offer the saved tool (palette: ${onFx(offered)}, tool dialog open: ${onFx(toolDialog.isDefined)})") {
        palette.exists(_.lookup(".palette-list").asInstanceOf[javafx.scene.control.ListView[?]].getItems.asScala.exists {
          case line: com.anjunar.jcommander.presentation.PaletteLine => line.entry.title == "Notes"
          case _                                                     => false
        })
      }
      onFx(palette.get.getScene.getWindow.hide())
      awaitFx("The command palette did not close")(palette.isEmpty)

      // "Compare and synchronize folders" opens with an empty summary and fills it once compared.
      def compareDialog: Option[DialogPane] = javafx.stage.Window.getWindows.asScala.iterator
        .filter(_.isShowing)
        .map(_.getScene.getRoot)
        .collectFirst { case pane: DialogPane if pane.getStyleClass.contains("compare-dialog") => pane }
      runFromPalette("compare.sync")
      awaitFx("The folder comparison did not open")(compareDialog.isDefined)
      awaitFx("The folder comparison did not sum up the folders") {
        compareDialog.flatMap(pane => Option(pane.lookup(".compare-summary"))).collect { case label: Label => label.getText }.exists(_.nonEmpty)
      }
      onFx {
        val pane  = compareDialog.get
        val close = pane.getButtonTypes.asScala.find(_.getButtonData == ButtonBar.ButtonData.CANCEL_CLOSE).get
        pane.lookupButton(close).asInstanceOf[Button].fire()
      }
      awaitFx("The folder comparison did not close")(compareDialog.isEmpty)

      // The function keys offer a command only when it has something to work on: F5 copies nothing from "..".
      def functionKey(slot: Int): Button =
        stage.get.getScene.getRoot.lookup("#command-bar").asInstanceOf[javafx.scene.layout.HBox].getChildren.get(slot).asInstanceOf[Button]
      val rightList = focusList(renamed)
      onFx(rightList.getSelectionModel.select(rightList.getItems.asScala.indexWhere(_.item.isParentLink)))
      awaitFx(s"F5 (${onFx(functionKey(5).getText)}) stayed enabled on ..")(functionKey(5).isDisabled)
      onFx(select(renamed))
      awaitFx("F5 did not come back on a file")(!functionKey(5).isDisabled)

      if sys.env.get("JCOMMANDER_VERIFY_NATIVE_DRAG").contains("1") then
        val window = onFx {
          val active = stage.get
          active.setAlwaysOnTop(true)
          active.toFront()
          active.requestFocus()
          active
        }
        try
          awaitFx("The test window could not receive native drag events")(window.isFocused)
          drag(window, file, dropFolder, KeyCode.CONTROL)
          awaitFx("Dragging with Ctrl did not copy into the folder")(Files.isRegularFile(droppedCopy))
          assert(Files.readString(droppedCopy) == "test")
          assert(Files.isRegularFile(file))
          drag(window, renamed, dropFolder, KeyCode.SHIFT)
          awaitFx("Dragging with Shift did not move into the folder") {
            Files.isRegularFile(droppedMove) && !Files.exists(renamed)
          }
          assert(Files.readString(droppedMove) == "external change")
          info("Native Windows drags copied and moved files into the selected folder")
        finally onFx(window.setAlwaysOnTop(false))
      // F9 opens the terminal inside the window as a tab, not in a window of its own (§2).
      val windowsBefore = onFx(javafx.stage.Window.getWindows.asScala.count(_.isShowing))
      onFx(press(select(file), KeyCode.F9))
      awaitFx("F9 did not open the embedded terminal in the window") {
        stage.get.getScene.getRoot.lookup(".terminal-pane") != null
      }
      assert(onFx(javafx.stage.Window.getWindows.asScala.count(_.isShowing)) == windowsBefore)
      onFx {
        stage.get.close()
      }
      launch.get(10, TimeUnit.SECONDS)
      val saved = Files.readString(config)
      assert(saved.contains(Location.fromLocalPath(left).toUri))
      assert(saved.contains(Location.fromLocalPath(right).toUri))
    finally
      if !launch.isDone then
        Try(onFx(Platform.exit()))
        Try(launch.get(5, TimeUnit.SECONDS))
      Seq(dir.resolve("config.json.bak"), dir.resolve("config.json.tmp"), dir.resolve("config.json.lock"), config, file, copy, moveSource, moveTarget, external, renamed,
        droppedCopy, droppedMove, dropFolder, left, right, dir)
        .foreach(Files.deleteIfExists)

  private def drag(window: Stage, source: Path, destination: Path, modifier: KeyCode): Unit =
    def rowPoint(path: Path): Point2D =
      val location = Location.fromLocalPath(path)
      val table = tables(window).find { candidate =>
        candidate.isVisible && candidate.localToScreen(candidate.getBoundsInLocal) != null &&
          candidate.getItems.asScala.exists(_.item.location == location)
      }.get
      val row = table.lookupAll(".table-row-cell").asScala.collect { case row: TableRow[?] => row }.find { row =>
        row.getItem match
          case item: FileRow => item.item.location == location
          case _ => false
      }.get
      val bounds = row.localToScreen(row.getBoundsInLocal)
      new Point2D(bounds.getMinX + 42, (bounds.getMinY + bounds.getMaxY) / 2)

    val (from, to) = onFx {
      window.getScene.getRoot.applyCss()
      window.getScene.getRoot.layout()
      rowPoint(source) -> rowPoint(destination)
    }

    // JavaFX starts the gesture. AWT can move and release the pointer while Windows owns the drag loop.
    val robot = onFx(new Robot)
    val original = onFx(robot.getMousePosition)
    val physical = new AwtRobot
    physical.setAutoDelay(45)
    val atSource = new CountDownLatch(1)
    val pressed = new CountDownLatch(1)
    val detected = new CountDownLatch(1)
    val atDestination = new CountDownLatch(1)
    val finished = new CountDownLatch(1)
    val sourceHandler: EventHandler[MouseEvent] = event =>
      if math.abs(event.getScreenX - from.getX) <= 3 && math.abs(event.getScreenY - from.getY) <= 3 then
        atSource.countDown()
    val pressHandler: EventHandler[MouseEvent] = event =>
      if event.getButton == MouseButton.PRIMARY then pressed.countDown()
    val detectHandler: EventHandler[MouseEvent] = _ => detected.countDown()
    val overHandler: EventHandler[DragEvent] = event =>
      if math.abs(event.getScreenX - to.getX) <= 3 && math.abs(event.getScreenY - to.getY) <= 3 then
        atDestination.countDown()
    val doneHandler: EventHandler[DragEvent] = _ => finished.countDown()
    val scene = onFx {
      val scene = window.getScene
      scene.addEventFilter(MouseEvent.MOUSE_MOVED, sourceHandler)
      scene.addEventFilter(MouseEvent.MOUSE_PRESSED, pressHandler)
      scene.addEventFilter(MouseEvent.DRAG_DETECTED, detectHandler)
      scene.addEventFilter(DragEvent.DRAG_OVER, overHandler)
      scene.addEventFilter(DragEvent.DRAG_DONE, doneHandler)
      robot.mouseMove(to)
      scene
    }

    try
      Thread.sleep(100)
      val screenTo = MouseInfo.getPointerInfo.getLocation
      onFx {
        robot.keyPress(modifier)
        robot.mouseMove(from)
      }
      assert(atSource.await(4, TimeUnit.SECONDS), "The application did not receive the pointer at the source row")
      val screenFrom = MouseInfo.getPointerInfo.getLocation
      onFx(robot.mousePress(MouseButton.PRIMARY))
      try
        assert(pressed.await(4, TimeUnit.SECONDS), "The application did not receive the native mouse press")
        onFx(robot.mouseMove(from.getX + 18, from.getY))
        assert(detected.await(4, TimeUnit.SECONDS), "The application did not detect the native drag")
        (1 to 12).foreach { step =>
          val fraction = step.toDouble / 12
          val x = screenFrom.x + (screenTo.x - screenFrom.x) * fraction
          val y = screenFrom.y + (screenTo.y - screenFrom.y) * fraction
          physical.mouseMove(x.toInt, y.toInt)
        }
        assert(atDestination.await(4, TimeUnit.SECONDS), "The native drag did not reach the selected folder")
      finally physical.mouseRelease(InputEvent.BUTTON1_DOWN_MASK)
      assert(finished.await(4, TimeUnit.SECONDS), "The native drag did not finish")
    finally
      onFx {
        robot.mouseRelease(MouseButton.PRIMARY)
        robot.keyRelease(modifier)
        robot.mouseMove(original)
        scene.removeEventFilter(MouseEvent.MOUSE_MOVED, sourceHandler)
        scene.removeEventFilter(MouseEvent.MOUSE_PRESSED, pressHandler)
        scene.removeEventFilter(MouseEvent.DRAG_DETECTED, detectHandler)
        scene.removeEventFilter(DragEvent.DRAG_OVER, overHandler)
        scene.removeEventFilter(DragEvent.DRAG_DONE, doneHandler)
      }

  private def awaitFx(message: => String)(ready: => Boolean): Unit =
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
    var succeeded = onFx(ready)
    while !succeeded && System.nanoTime() < deadline do
      Thread.sleep(25)
      succeeded = onFx(ready)
    assert(succeeded, message)

  private def tables(window: Stage): Vector[TableView[FileRow]] =
    window.getScene.getRoot.lookupAll(".files").asScala.collect {
      case node: TableView[?] => node.asInstanceOf[TableView[FileRow]]
    }.toVector
