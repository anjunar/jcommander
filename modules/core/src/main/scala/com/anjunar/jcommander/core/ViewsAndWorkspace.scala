package com.anjunar.jcommander.core

import scala.collection.mutable
import scala.reflect.ClassTag

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.state.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.Instance
import com.anjunar.scalaee.property.{
  Equality,
  ListProperty,
  Property,
  ReadOnlyListProperty,
  ReadOnlyProperty,
  Subscription,
  computed
}
import com.anjunar.scalaee.reflection.annotation.reflect

/** Identifier of a `ViewKind` (`"list"`, `"tree"`, `"quickview"`, …, §7.2). */
final case class ViewKindId(value: String):
  override def toString: String = value

object ViewKindId:
  val List: ViewKindId      = ViewKindId("list")
  val Tree: ViewKindId      = ViewKindId("tree")
  val QuickView: ViewKindId = ViewKindId("quickview")
  val Info: ViewKindId      = ViewKindId("info")
  val Jobs: ViewKindId      = ViewKindId("jobs")
  val Terminal: ViewKindId  = ViewKindId("terminal")

// --- View capabilities (§7.3) ---

@reflect
trait HasLocation:
  def location: ReadOnlyProperty[Location]

@reflect
trait Navigable:
  def navigate(to: Location, focus: Option[String] = None): Unit

/** Back and forward through the folders a view showed (Alt+← and Alt+→), like a browser. */
@reflect
trait HasHistory:
  def canGoBack: ReadOnlyProperty[Boolean]
  def canGoForward: ReadOnlyProperty[Boolean]
  def goBack(): Unit
  def goForward(): Unit

@reflect
trait Markable:
  def toggleMark(advance: Boolean): Unit
  def invertMarks(): Unit
  def markAll(): Unit
  def clearMarks(): Unit

  /** Marks (or, with `mark = false`, unmarks) every listed entry `matches` accepts; `..` never.
    * Returns how many entries matched.
    */
  def markWhere(matches: Item => Boolean, mark: Boolean = true): Int

@reflect
trait Sortable:
  def sort: ReadOnlyProperty[SortSpec]
  def sortBy(spec: SortSpec): Unit

@reflect
trait QuickSearchable:
  def quickSearch(text: String): Unit

@reflect
trait Refreshable:
  def refresh(): Unit

@reflect
trait TransferTarget:
  def targetLocation: Location

@reflect
trait HasSelection:
  def cursor: ReadOnlyProperty[Option[Item]]
  def marked: ReadOnlyListProperty[Item]
  def effective: Seq[Item]

/** Display modes of a file list (§7.2): `full` (table), `brief` (columns of names), `thumbnails`. */
@reflect
trait HasDisplayMode:
  def display: ReadOnlyProperty[String]
  def showAs(mode: String): Unit

object DisplayMode:
  val Full       = "full"
  val Brief      = "brief"
  val Thumbnails = "thumbnails"

@reflect
trait InlineRename:
  def beginRename(item: Item, commit: String => Unit): Unit

// --- View & ViewKind contracts (§7.2) ---

@reflect
trait PanelContext:
  def panelId: String
  def isActive: ReadOnlyProperty[Boolean]
  def activate(): Unit
  def reportError(error: VfsError): Unit
  def postNotice(message: Message): Unit

@reflect
trait View:
  def kind: ViewKindId
  def title: ReadOnlyProperty[String]
  def summary: ReadOnlyProperty[Message]
  def loading: ReadOnlyProperty[Boolean]

  /** Tab caption as a message, so views without a folder name ("Jobs") follow the UI language.
    * Defaults to the literal title.
    */
  def caption: ReadOnlyProperty[Message] = computed { Message.of("text.literal", "text" -> title()) }

  def capability[C](using tag: ClassTag[C]): Option[C] =
    if tag.runtimeClass.isInstance(this) then Some(this.asInstanceOf[C])
    else None

  def close(): Unit

@reflect
trait ViewKind:
  def id: ViewKindId
  def stateClass: Class[? <: ViewState]
  def newState(start: Option[Location]): ViewState
  def open(state: ViewState, panel: PanelContext): View

/** Live tab instance inside a [[PanelHandle]]. */
final class TabHandle(
    val state: ViewState,
    val view: View,
    val closable: ReadOnlyProperty[Boolean]
)

/** Live panel controller bound to a [[PanelLayout]] leaf of the window layout tree (§7.1, §7.3). */
final class PanelHandle(
    val id: String,
    val layoutState: PanelLayout,
    owner: WorkspaceInternal,
    viewKindsById: Map[ViewKindId, ViewKind],
    viewKindsByState: Vector[(Class[? <: ViewState], ViewKind)]
) extends PanelContext:

  private val tabsList  = ListProperty.from[TabHandle](Nil, Equality.reference)
  private val pulseProp = Property[Long](0L)
  private var closed    = false

  val tabs: ReadOnlyListProperty[TabHandle] = tabsList
  val activeIndex: Property[Int]            = layoutState.active
  val focusPulse: ReadOnlyProperty[Long]    = pulseProp

  override val panelId: String = id

  override val isActive: ReadOnlyProperty[Boolean] =
    computed { owner.activePanelIdProp() == id }

  val activeTab: ReadOnlyProperty[Option[TabHandle]] =
    computed {
      val list = tabsList()
      val idx  = activeIndex()
      if list.isEmpty then None
      else
        val clamped = math.max(0, math.min(idx, list.size - 1))
        Some(list(clamped))
    }

  val activeView: ReadOnlyProperty[Option[View]] =
    computed { activeTab().map(_.view) }

  private val closableComputed: ReadOnlyProperty[Boolean] =
    computed { tabsList().size > 1 }

  /** Opens the views of the saved tabs; `restoring` a saved session drops tabs on virtual roots. */
  def initializeTabs(fallbackStart: Location, restoring: Boolean = true): Unit =
    if layoutState.tabs.isEmpty then
      val defaultKind = viewKindsById.getOrElse(
        ViewKindId.List,
        viewKindsById.valuesIterator.next()
      )
      val initialState = defaultKind.newState(Some(fallbackStart))
      layoutState.tabs.add(initialState)
      layoutState.active.set(0)

    val opened = layoutState.tabs.snapshot.flatMap(openViewForState)
    // Virtual roots such as search results live in memory only; their tabs do not survive a restart.
    // A tab moved into a new window keeps them.
    val (stale, handles) = opened.partition(handle => restoring && handle.view.capability[HasLocation].exists(_.location.get.root match
      case RootRef.Virtual(_, _) => true
      case _                     => false
    ))
    if stale.nonEmpty then
      val active = opened.lift(layoutState.active.get)
      stale.foreach(_.view.close())
      Property.batch {
        layoutState.tabs.setAll(handles.map(_.state))
        layoutState.active.set(active.map(handles.indexOf).filter(_ >= 0).getOrElse(0))
      }
    if handles.isEmpty then
      viewKindsById.get(ViewKindId.List).foreach { vk =>
        val st = vk.newState(Some(fallbackStart))
        layoutState.tabs.setAll(Seq(st))
        handles // rebuild below
      }
    val finalHandles =
      if handles.nonEmpty then handles
      else layoutState.tabs.snapshot.flatMap(openViewForState)
    val clampedIdx =
      if finalHandles.isEmpty then 0
      else math.max(0, math.min(layoutState.active.get, finalHandles.size - 1))
    Property.batch {
      tabsList.setAll(finalHandles)
      layoutState.active.set(clampedIdx)
    }

  private def openViewForState(st: ViewState): Option[TabHandle] =
    viewKindsByState
      .collectFirst { case (cls, vk) if cls.isInstance(st) => vk }
      .map { vk =>
        val view = vk.open(st, this)
        new TabHandle(st, view, closableComputed)
      }

  override def activate(): Unit =
    owner.activatePanel(id)

  def requestFocus(): Unit =
    pulseProp.modify(_ + 1L)

  override def reportError(error: VfsError): Unit =
    owner.reportError(error)

  override def postNotice(message: Message): Unit =
    owner.postNotice(message)

  def newTab(start: Option[Location] = None, kindId: ViewKindId = ViewKindId.List): Unit =
    viewKindsById.get(kindId).foreach { vk =>
      val inheritedLoc = start.orElse {
        activeView.get.flatMap(_.capability[HasLocation]).map(_.location.get)
      }
      val st     = vk.newState(inheritedLoc)
      val view   = vk.open(st, this)
      val handle = new TabHandle(st, view, closableComputed)
      Property.batch {
        layoutState.tabs.add(st)
        tabsList.add(handle)
        layoutState.active.set(tabsList.size - 1)
      }
      owner.onStateChanged()
      requestFocus()
    }

  def closeTab(target: TabHandle): Unit =
    if tabsList.size > 1 then
      val idx = tabsList.snapshot.indexWhere(_ eq target)
      if idx >= 0 then
        val curActive = layoutState.active.get
        val nextActive =
          if curActive > idx then curActive - 1
          else math.min(curActive, tabsList.size - 2)
        Property.batch {
          layoutState.tabs.removeAt(idx)
          tabsList.removeAt(idx)
          layoutState.active.set(math.max(0, nextActive))
        }
        target.view.close()
        owner.onStateChanged()
        if isActive.get then requestFocus()

  def closeActiveTab(): Unit =
    activeTab.get.foreach(closeTab)

  def cycleTab(delta: Int): Unit =
    val n = tabsList.size
    if n > 1 then
      val next = Math.floorMod(layoutState.active.get + delta, n)
      layoutState.active.set(next)
      owner.onStateChanged()
      requestFocus()

  def moveTab(from: Int, to: Int): Unit =
    val n = tabsList.size
    if from >= 0 && from < n && to >= 0 && to < n && from != to then
      Property.batch {
        layoutState.tabs.move(from, to)
        tabsList.move(from, to)
        layoutState.active.set(to)
      }
      owner.onStateChanged()

  def closeAllViews(): Unit =
    if !closed then
      closed = true
      tabsList.snapshot.foreach(_.view.close())
      tabsList.clear()

private[core] trait WorkspaceInternal:
  def activePanelIdProp: Property[String]
  def activatePanel(panelId: String): Unit
  def reportError(error: VfsError): Unit
  def postNotice(message: Message): Unit
  def onStateChanged(): Unit

/** Application workspace coordinating windows, layout trees, panels, and active/target roles (§7). */
@reflect
trait Workspace:
  def windows: ReadOnlyListProperty[WindowState]
  def panels: ReadOnlyListProperty[PanelHandle]
  def activePanelId: ReadOnlyProperty[String]
  def activePanel: ReadOnlyProperty[Option[PanelHandle]]
  def targetPanel: ReadOnlyProperty[Option[PanelHandle]]
  def activeView: ReadOnlyProperty[Option[View]]
  def targetView: ReadOnlyProperty[Option[View]]
  def notice: ReadOnlyProperty[Option[Message]]

  def ensureInitialized(initialLocations: Seq[Location]): Unit
  def panelFor(layout: PanelLayout): PanelHandle
  def panelAtSide(index: Int): Option[PanelHandle]
  def activatePanel(panelId: String): Unit
  def switchPanel(): Unit
  def swapPanels(): Unit
  def splitActivePanel(orientation: SplitOrientation): Unit
  def closeActivePanel(): Unit

  /** Opens a further window with two lists at `start` (§7.1, `window.new`). */
  def openWindow(start: Location): WindowState

  /** Removes a further window and its panels from the session; the first window stays. */
  def closeWindow(window: WindowState): Unit

  /** Moves the active tab into a window of its own (`tab.detach`); the panel keeps its other tabs. */
  def detachActiveTab(): Boolean

  def postNotice(message: Message): Unit
  def clearNotice(): Unit
  def onQuitRequested(handler: () => Unit): AutoCloseable
  def requestQuit(): Unit
  def close(): Unit

@ApplicationScoped
class DefaultWorkspace(
    stateStore: StateStore,
    interaction: com.anjunar.jcommander.spi.Interaction,
    viewKinds: Instance[ViewKind]
) extends Workspace, WorkspaceInternal:

  private lazy val kindsById: Map[ViewKindId, ViewKind] =
    viewKinds.iterator.map(vk => vk.id -> vk).toMap

  private lazy val kindsByState: Vector[(Class[? <: ViewState], ViewKind)] =
    viewKinds.iterator.map(vk => vk.stateClass -> vk).toVector

  private val panelsById    = mutable.LinkedHashMap.empty[String, PanelHandle]
  private val panelsProp    = ListProperty.from[PanelHandle](Nil, Equality.reference)
  private val activeId      = Property[String]("left")
  private val lastTargetId  = Property[Option[String]](None)
  private val noticeProp    = Property[Option[Message]](None)
  private val quitListeners = mutable.ArrayBuffer.empty[() => Unit]
  private var nextPanelSeq  = 1
  private var initialized   = false
  private var sessionSub    = Subscription.empty

  override def activePanelIdProp: Property[String] = activeId
  override def windows: ReadOnlyListProperty[WindowState] = stateStore.state.session.get.windows
  override def panels: ReadOnlyListProperty[PanelHandle]  = panelsProp
  override def activePanelId: ReadOnlyProperty[String]    = activeId
  override def notice: ReadOnlyProperty[Option[Message]]  = noticeProp

  override val activePanel: ReadOnlyProperty[Option[PanelHandle]] =
    computed {
      val wanted = activeId()
      val list   = panelsProp()
      list.asSeq.find(_.id == wanted).orElse(list.asSeq.headOption)
    }

  override val activeView: ReadOnlyProperty[Option[View]] =
    computed {
      activePanel().flatMap(_.activeView())
    }

  /** Target panel (§7.3): most recently active *other* panel whose active view offers
    * `TransferTarget`, falling back to the first other panel offering `TransferTarget`.
    */
  override val targetPanel: ReadOnlyProperty[Option[PanelHandle]] =
    computed {
      val currentId = activePanel().map(_.id)
      val preferred = lastTargetId()
      val all       = panelsProp().asSeq

      def isEligibleTarget(p: PanelHandle): Boolean =
        !currentId.contains(p.id) && p.activeView().exists(_.capability[TransferTarget].isDefined)

      preferred
        .flatMap(pid => all.find(_.id == pid))
        .filter(isEligibleTarget)
        .orElse(all.find(isEligibleTarget))
    }

  override val targetView: ReadOnlyProperty[Option[View]] =
    computed {
      targetPanel().flatMap(_.activeView())
    }

  override def ensureInitialized(initialLocations: Seq[Location]): Unit =
    if !initialized then
      initialized = true
      val appState       = stateStore.state
      val restoreSession = appState.settings.get.general.get.restoreSession.get
      val session        = appState.session.get

      val leftStart  = initialLocations.headOption.getOrElse(Location.home)
      val rightStart = initialLocations.lift(1).getOrElse(leftStart)

      if !restoreSession || session.windows.isEmpty then
        val win   = new WindowState
        val left  = PanelLayout.of("left", Nil)
        val right = PanelLayout.of("right", Nil)
        win.layout.set(SplitLayout.of(left, right, SplitOrientation.Horizontal, 0.5))
        session.windows.setAll(Seq(win))
        session.activePanel.set("left")
      else if initialLocations.nonEmpty then
        // Apply explicit CLI startup locations to the first two panels
        val leaves = collectPanelLayouts(session.windows(0).layout.get)
        leaves.headOption.foreach { p =>
          kindsById.get(ViewKindId.List).foreach { vk =>
            p.tabs.setAll(Seq(vk.newState(Some(leftStart))))
            p.active.set(0)
          }
        }
        if initialLocations.size >= 2 then
          leaves.lift(1).foreach { p =>
            kindsById.get(ViewKindId.List).foreach { vk =>
              p.tabs.setAll(Seq(vk.newState(Some(rightStart))))
              p.active.set(0)
            }
          }

      rebuildPanelHandles(leftStart, rightStart, restoring = true)

      val savedActive = session.activePanel.get
      val resolvedActive =
        if panelsById.contains(savedActive) then savedActive
        else panelsProp.asSeq.headOption.map(_.id).getOrElse("left")
      activeId.set(resolvedActive)
      session.activePanel.set(resolvedActive)

      sessionSub = activeId.onChange { (prev, next) =>
        session.activePanel.set(next)
        panelsById.get(prev).foreach { prevPanel =>
          if prev != next && prevPanel.activeView.get.exists(_.capability[TransferTarget].isDefined) then
            lastTargetId.set(Some(prev))
        }
        stateStore.scheduleSave()
      }

      stateStore.startupWarning.foreach(postNotice)

  private def rebuildPanelHandles(leftFallback: Location, rightFallback: Location, restoring: Boolean = false): Unit =
    val leaves = stateStore.state.session.get.windows.snapshot.flatMap(w => collectPanelLayouts(w.layout.get))
    val ordered = leaves.zipWithIndex.map { (pl, idx) =>
      val pid = pl.id.get
      panelsById.getOrElseUpdate(
        pid, {
          val h        = new PanelHandle(pid, pl, this, kindsById, kindsByState)
          val fallback = if idx == 0 then leftFallback else rightFallback
          h.initializeTabs(fallback, restoring)
          h
        }
      )
    }
    val liveIds = ordered.map(_.id).toSet
    panelsById.keys.filterNot(liveIds.contains).toVector.foreach { staleId =>
      panelsById.remove(staleId).foreach(_.closeAllViews())
    }
    panelsProp.setAll(ordered)

  private def collectPanelLayouts(node: LayoutNode): Vector[PanelLayout] = node match
    case p: PanelLayout => Vector(p)
    case s: SplitLayout => collectPanelLayouts(s.first.get) ++ collectPanelLayouts(s.second.get)

  private def nextUniquePanelId(): String =
    var candidate = s"panel-$nextPanelSeq"
    while panelsById.contains(candidate) do
      nextPanelSeq += 1
      candidate = s"panel-$nextPanelSeq"
    nextPanelSeq += 1
    candidate

  override def panelFor(layout: PanelLayout): PanelHandle =
    panelsById.getOrElseUpdate(
      layout.id.get, {
        // A window opened during the session asks for its panels before they are rebuilt: its tabs
        // are not a restored session, so a moved tab with search results stays.
        val h = new PanelHandle(layout.id.get, layout, this, kindsById, kindsByState)
        h.initializeTabs(Location.home, restoring = false)
        panelsProp.add(h)
        h
      }
    )

  override def panelAtSide(index: Int): Option[PanelHandle] =
    panelsProp.asSeq.lift(index)

  override def activatePanel(panelId: String): Unit =
    if panelsById.contains(panelId) then
      if activeId.get != panelId then noticeProp.set(None)
      activeId.set(panelId)

  override def switchPanel(): Unit =
    val all = panelsProp.asSeq
    if all.size > 1 then
      val curIdx  = all.indexWhere(_.id == activeId.get)
      val nextIdx = Math.floorMod(curIdx + 1, all.size)
      val target  = all(nextIdx)
      activatePanel(target.id)
      target.requestFocus()

  override def swapPanels(): Unit =
    val layouts = windows.snapshot.map(_.layout)
    for
      a <- activePanel.get
      b <- targetPanel.get
      first <- layouts.iterator.flatMap(panelSlot(_, a.layoutState)).nextOption()
      second <- layouts.iterator.flatMap(panelSlot(_, b.layoutState)).nextOption()
    do
      Property.batch {
        first.set(b.layoutState)
        second.set(a.layoutState)
        rebuildPanelHandles(Location.home, Location.home)
        activatePanel(b.id)
      }
      b.requestFocus()
      onStateChanged()

  private def panelSlot(holder: Property[LayoutNode], target: PanelLayout): Option[Property[LayoutNode]] =
    holder.get match
      case panel: PanelLayout if panel eq target => Some(holder)
      case split: SplitLayout => panelSlot(split.first, target).orElse(panelSlot(split.second, target))
      case _ => None

  override def splitActivePanel(orientation: SplitOrientation): Unit =
    activePanel.get.foreach { current =>
      val startLoc = current.activeView.get
        .flatMap(_.capability[HasLocation])
        .map(_.location.get)
        .getOrElse(Location.home)
      val newId     = nextUniquePanelId()
      val newLayout = PanelLayout.of(newId, Nil)
      val newHandle = new PanelHandle(newId, newLayout, this, kindsById, kindsByState)
      newHandle.initializeTabs(startLoc)
      panelsById.put(newId, newHandle)

      val windowsList = stateStore.state.session.get.windows
      windowsList.snapshot.foreach { win =>
        replacePanelInTree(win.layout, current.layoutState, SplitLayout.of(current.layoutState, newLayout, orientation, 0.5))
      }
      rebuildPanelHandles(Location.home, Location.home)
      activatePanel(newId)
      newHandle.requestFocus()
      onStateChanged()
    }

  override def closeActivePanel(): Unit =
    if panelsProp.size > 1 then
      activePanel.get.foreach { current =>
        val windowsList = stateStore.state.session.get.windows
        var removed     = false
        windowsList.snapshot.foreach { win =>
          if removePanelFromTree(win.layout, current.layoutState) then removed = true
        }
        if removed then
          rebuildPanelHandles(Location.home, Location.home)
          panelsProp.asSeq.headOption.foreach { next =>
            activatePanel(next.id)
            next.requestFocus()
          }
          onStateChanged()
      }

  private def furtherWindow(layout: LayoutNode): WindowState =
    val window = new WindowState
    val origin = windows.snapshot.headOption.map(_.bounds.get)
    // Each further window steps down a little more, so none hides the one before it.
    val offset = 40 * windows.size
    origin.foreach { bounds =>
      val next = window.bounds.get
      next.x.set(bounds.x.get + offset)
      next.y.set(bounds.y.get + offset)
      next.width.set(bounds.width.get)
      next.height.set(bounds.height.get)
    }
    window.layout.set(layout)
    window

  override def openWindow(start: Location): WindowState =
    // The window opens as soon as it joins the session: its lists already know where they start.
    def startTabs = kindsById.get(ViewKindId.List).map(_.newState(Some(start))).toSeq
    val left   = PanelLayout.of(nextUniquePanelId(), startTabs)
    val right  = PanelLayout.of(nextUniquePanelId(), startTabs)
    val window = furtherWindow(SplitLayout.of(left, right, SplitOrientation.Horizontal, 0.5))
    stateStore.state.session.get.windows.add(window)
    rebuildPanelHandles(start, start)
    panelsById.get(left.id.get).foreach { panel =>
      activatePanel(panel.id)
      panel.requestFocus()
    }
    onStateChanged()
    window

  override def closeWindow(window: WindowState): Unit =
    val list = stateStore.state.session.get.windows
    val index = list.snapshot.indexWhere(_ eq window)
    if index > 0 then
      list.removeAt(index)
      rebuildPanelHandles(Location.home, Location.home)
      if !panelsById.contains(activeId.get) then
        panelsProp.asSeq.headOption.foreach(panel => activatePanel(panel.id))
      onStateChanged()

  override def detachActiveTab(): Boolean =
    activePanel.get.filter(_.tabs.size > 1).flatMap(panel => panel.activeTab.get.map(panel -> _)) match
      case Some((panel, tab)) =>
        // The new window shows the tab before the panel lets it go: search results stay held.
        val layout = PanelLayout.of(nextUniquePanelId(), Seq(tab.state))
        stateStore.state.session.get.windows.add(furtherWindow(layout))
        rebuildPanelHandles(Location.home, Location.home)
        panel.closeTab(tab)
        panelsById.get(layout.id.get).foreach { detached =>
          activatePanel(detached.id)
          detached.requestFocus()
        }
        onStateChanged()
        true
      case None => false

  private def replacePanelInTree(
      holder: Property[LayoutNode],
      target: PanelLayout,
      replacement: LayoutNode
  ): Boolean =
    holder.get match
      case p: PanelLayout if p eq target =>
        holder.set(replacement)
        true
      case s: SplitLayout =>
        replacePanelInTree(s.first, target, replacement) ||
          replacePanelInTree(s.second, target, replacement)
      case _ => false

  private def removePanelFromTree(holder: Property[LayoutNode], target: PanelLayout): Boolean =
    holder.get match
      case s: SplitLayout =>
        if s.first.get eq target then
          holder.set(s.second.get)
          true
        else if s.second.get eq target then
          holder.set(s.first.get)
          true
        else removePanelFromTree(s.first, target) || removePanelFromTree(s.second, target)
      case _ => false

  override def reportError(error: VfsError): Unit =
    if error != VfsError.Cancelled then
      interaction.showError(Message.of("dialog.error.title"), error.toMessage)

  override def postNotice(message: Message): Unit =
    noticeProp.set(Some(message))

  override def clearNotice(): Unit =
    noticeProp.set(None)

  override def onStateChanged(): Unit =
    stateStore.scheduleSave()

  override def onQuitRequested(handler: () => Unit): AutoCloseable =
    quitListeners += handler
    () => { quitListeners -= handler; () }

  override def requestQuit(): Unit =
    quitListeners.toVector.foreach(_.apply())

  override def close(): Unit =
    sessionSub.close()
    panelsById.valuesIterator.foreach(_.closeAllViews())
    panelsById.clear()
    panelsProp.clear()
