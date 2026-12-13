package com.anjunar.jcommander.core

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.state.{PanelLayout, SplitOrientation, WindowState}
import com.anjunar.scalaee.property.{ListProperty, Property, ReadOnlyListProperty, ReadOnlyProperty}

/** Menus, the function key bar and the palette offer a command only when it has something to work on. */
final class ApplicableSpec extends AnyFunSuite:

  private val folder = Location(RootRef.Local, VfsPath(Seq("C:", "Projekte")))
  private def file(name: String)   = Item(folder / name, Entry(name, EntryKind.File, Some(1L), None))
  private def dir(name: String)    = Item(folder / name, Entry(name, EntryKind.Directory, None, None))
  private val up                   = Item(folder.parent.get, Entry("..", EntryKind.Directory, None, None), isParentLink = true)

  /** A file list as the selection commands see it: marked entries, else the one under the cursor. */
  private final class ListView(start: Location) extends View, HasSelection, HasLocation, HasHistory, ListsItems:
    val at         = Property(start)
    val cursorProp = Property[Option[Item]](None)
    val marks      = ListProperty[Item]()
    val back       = Property(false)
    val forward    = Property(false)
    var listed     = Seq.empty[Item]

    override def kind: ViewKindId                     = ViewKindId.List
    override def title: ReadOnlyProperty[String]      = Property("list")
    override def summary: ReadOnlyProperty[Message]   = Property(Message.of("ok"))
    override def loading: ReadOnlyProperty[Boolean]   = Property(false)
    override def close(): Unit                        = ()
    override def location: ReadOnlyProperty[Location] = at
    override def cursor: ReadOnlyProperty[Option[Item]] = cursorProp
    override def marked: ReadOnlyListProperty[Item]   = marks
    override def effective: Seq[Item] =
      if !marks.isEmpty then marks.snapshot else cursorProp.get.filterNot(_.isParentLink).toVector
    override def items: Seq[Item]                     = listed
    override def canGoBack: ReadOnlyProperty[Boolean]    = back
    override def canGoForward: ReadOnlyProperty[Boolean] = forward
    override def goBack(): Unit                       = ()
    override def goForward(): Unit                    = ()

  /** Only what [[Applicable]] reads: the active and the target view, and the panels. */
  private final class Panels(active: View, target: View) extends Workspace:
    val activeProp = Property[Option[View]](Some(active))
    override def activeView: ReadOnlyProperty[Option[View]]        = activeProp
    override def targetView: ReadOnlyProperty[Option[View]]        = Property(Some(target))
    override def panels: ReadOnlyListProperty[PanelHandle]         = ListProperty[PanelHandle]()
    override def activePanel: ReadOnlyProperty[Option[PanelHandle]] = Property(None)
    override def windows: ReadOnlyListProperty[WindowState]        = ???
    override def activePanelId: ReadOnlyProperty[String]           = ???
    override def targetPanel: ReadOnlyProperty[Option[PanelHandle]] = ???
    override def notice: ReadOnlyProperty[Option[Message]]         = ???
    override def ensureInitialized(initialLocations: Seq[Location]): Unit = ???
    override def panelFor(layout: PanelLayout): PanelHandle        = ???
    override def panelAtSide(index: Int): Option[PanelHandle]      = ???
    override def activatePanel(panelId: String): Unit              = ???
    override def switchPanel(): Unit                               = ???
    override def swapPanels(): Unit                                = ???
    override def splitActivePanel(orientation: SplitOrientation): Unit = ???
    override def closeActivePanel(): Unit                          = ???
    override def openWindow(start: Location): WindowState          = ???
    override def closeWindow(window: WindowState): Unit            = ???
    override def detachActiveTab(): Boolean                        = ???
    override def postNotice(message: Message): Unit                = ???
    override def clearNotice(): Unit                               = ???
    override def onQuitRequested(handler: () => Unit): AutoCloseable = ???
    override def requestQuit(): Unit                               = ???
    override def close(): Unit                                     = ???

  test("on .. there is nothing to copy, rename or view; an entry under the cursor or a mark changes that"):
    val here      = new ListView(folder)
    val workspace = new Panels(here, new ListView(Location(RootRef.Local, VfsPath(Seq("D:")))))
    val entries   = Applicable.entries(workspace)
    val atCursor  = Applicable.entryAtCursor(workspace)
    val fileThere = Applicable.fileAtCursor(workspace)
    val anything  = Applicable.anythingAtCursor(workspace)

    assert(!entries.get && !atCursor.get && !anything.get, "an empty list offers nothing")
    here.cursorProp.set(Some(up))
    assert(!entries.get && !atCursor.get && !fileThere.get)
    assert(anything.get, "Enter on .. goes up")
    here.cursorProp.set(Some(dir("src")))
    assert(entries.get && atCursor.get && !fileThere.get, "a folder can be copied but not viewed")
    assert(Applicable.folderAtCursor(workspace).get)
    here.cursorProp.set(Some(up))
    here.marks.add(dir("src"))
    assert(entries.get, "marked entries count with the cursor on ..")
    assert(!Applicable.files(workspace).get, "no archive among folders")
    here.marks.add(file("build.zip"))
    assert(Applicable.files(workspace).get)

  test("up, the root and the history follow the folder shown"):
    val here      = new ListView(folder)
    val workspace = new Panels(here, new ListView(folder))
    val parent    = Applicable.parentFolder(workspace)
    val belowRoot = Applicable.belowRoot(workspace)
    val back      = Applicable.back(workspace)
    assert(parent.get && belowRoot.get)
    here.at.set(folder.rootLocation)
    assert(!parent.get && !belowRoot.get, "C: has nothing above it")
    assert(!back.get && !Applicable.forward(workspace).get)
    here.back.set(true)
    assert(back.get)
    workspace.activeProp.set(None)
    assert(!parent.get && !back.get && !Applicable.entries(workspace).get, "without a view nothing applies")

  test("two files to compare: two marked, or one here and one under the other cursor"):
    val here      = new ListView(folder)
    val there     = new ListView(Location(RootRef.Local, VfsPath(Seq("D:", "Kopie"))))
    val workspace = new Panels(here, there)
    val twoFiles  = Applicable.twoFiles(workspace)
    here.cursorProp.set(Some(file("a.txt")))
    assert(!twoFiles.get, "nothing on the other side")
    there.cursorProp.set(Some(file("b.txt").copy(location = there.at.get / "b.txt")))
    assert(twoFiles.get)
    there.cursorProp.set(Some(up))
    here.marks.add(file("a.txt"))
    here.marks.add(file("b.txt"))
    assert(twoFiles.get)

  test("menus follow the rules of the commands; a key still runs them"):
    val sets = Seq(
      new OperationCommands(null, null, null),
      new ClipboardCommands(null, null, null),
      new ViewerCommands(null),
      new MultiRenameCommands(null),
      new FileDiffCommands(null)
    )
    val here      = new ListView(folder)
    val workspace = new Panels(here, new ListView(folder))
    def offered(id: String): Boolean = sets.flatMap(_.applicable(id, workspace)).forall(_.get)
    here.cursorProp.set(Some(up))
    Seq("file.copy", "file.move", "file.delete", "file.trash", "file.rename", "clipboard.copy", "file.view", "file.multiRename")
      .foreach(id => assert(!offered(id), s"$id is offered on .."))
    assert(offered("clipboard.paste"), "pasting needs no entry")
    assert(offered("file.makeDirectory"))
    here.cursorProp.set(Some(file("a.txt")))
    Seq("file.copy", "file.rename", "clipboard.cut", "file.view", "file.edit").foreach(id => assert(offered(id), s"$id is not offered on a file"))
