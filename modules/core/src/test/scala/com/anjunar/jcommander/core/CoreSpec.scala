package com.anjunar.jcommander.core

import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.{ManualAppThread, ScriptedInteraction}
import com.anjunar.jcommander.state.*
import com.anjunar.scalaee.cdi.context.Dependent
import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.json.mapper.annotation.JsonTypeName
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty}
import com.anjunar.scalaee.reflection.Reflection
import com.anjunar.scalaee.reflection.annotation.reflect

object ProbeCounters:
  val unchosenNativeCreated = new AtomicInteger(0)
  val failingNativeProbed   = new AtomicInteger(0)

@Candidate
@Backend(id = "portable", os = Os.Any, priority = 100, native = false)
@Dependent
class TestPortableVolumes extends VolumeService:
  override def roots(): Seq[VolumeInfo] =
    Seq(VolumeInfo(Location(RootRef.Local, VfsPath(Seq("C:"))), "portable-root", VolumeKind.Fixed))

@Candidate
@Backend(id = "broken-native", os = Os.Any, priority = 300, native = true)
@Dependent
class TestFailingNativeVolumes extends VolumeService:
  override def probe(): Availability =
    ProbeCounters.failingNativeProbed.incrementAndGet()
    Availability.Unavailable("DLL missing")
  override def roots(): Seq[VolumeInfo] = Nil

@Candidate
@Backend(id = "other-os", os = Os.MacOs, priority = 500, native = true)
@Dependent
class TestOtherOsVolumes extends VolumeService:
  ProbeCounters.unchosenNativeCreated.incrementAndGet()
  override def roots(): Seq[VolumeInfo] = Nil

@reflect
@JsonTypeName("dummy-list")
final class DummyViewState extends ViewState:
  val location = Property[Location](Location(RootRef.Local, VfsPath(Seq("C:"))))

final class DummyView(val st: DummyViewState)
    extends View,
      HasLocation,
      Navigable,
      Refreshable,
      TransferTarget:
  private val titleProp   = Property(st.location.get.name)
  private val summaryProp = Property(Message.of("ok"))
  private val busyProp    = Property(false)
  var refreshes           = 0

  override def kind: ViewKindId                       = ViewKindId.List
  override def title: ReadOnlyProperty[String]        = titleProp
  override def summary: ReadOnlyProperty[Message]     = summaryProp
  override def loading: ReadOnlyProperty[Boolean]     = busyProp
  override def location: ReadOnlyProperty[Location]   = st.location
  override def targetLocation: Location               = st.location.get
  override def navigate(to: Location, focus: Option[String]): Unit =
    st.location.set(to)
    titleProp.set(to.name)
  override def refresh(): Unit = refreshes += 1
  override def close(): Unit   = ()

@Dependent
class DummyViewKind extends ViewKind:
  override def id: ViewKindId                     = ViewKindId.List
  override def stateClass: Class[? <: ViewState]  = classOf[DummyViewState]
  override def newState(start: Option[Location]): ViewState =
    val s = new DummyViewState
    start.foreach(s.location.set)
    s
  override def open(state: ViewState, panel: PanelContext): View =
    new DummyView(state.asInstanceOf[DummyViewState])

final class CoreSpec extends AnyFunSuite:

  test("BackendSelector filters OS/mode via @Backend metadata without instantiating mismatched beans and falls back on probe failure"):
    val tempCfg   = Files.createTempFile("jc-core-cfg", ".json")
    val appThread = new ManualAppThread()
    ProbeCounters.unchosenNativeCreated.set(0)
    ProbeCounters.failingNativeProbed.set(0)

    try
      StartupConfig.install(StartupConfig(configFileOverride = Some(tempCfg)))
      CdiTestKit
        .of(
          Reflection.of[JsonStateCodec],
          Reflection.of[DefaultStateStore],
          Reflection.of[DefaultBackendSelector],
          Reflection.of[PlatformProducers],
          Reflection.of[TestPortableVolumes],
          Reflection.of[TestFailingNativeVolumes],
          Reflection.of[TestOtherOsVolumes]
        )
        .mock[AppThread](appThread)
        .run { container =>
          val store = container.select[StateStore].get
          store.initializeOnAppThread()

          val volumes = container.select[VolumeService].get
          assert(volumes.roots().map(_.label) == Seq("portable-root"))
          assert(ProbeCounters.failingNativeProbed.get() == 1)
          if Os.current != Os.MacOs then
            assert(ProbeCounters.unchosenNativeCreated.get() == 0)

          store.close()
        }
    finally
      StartupConfig.install(StartupConfig())
      Files.deleteIfExists(tempCfg)

  test("Workspace, ReflectiveCommandRegistry, and Keymap wire capabilities, active/target roles, tabs, and overrides"):
    val tempCfg     = Files.createTempFile("jc-ws-cfg", ".json")
    val appThread   = new ManualAppThread()
    val interaction = new ScriptedInteraction()
    val transfers = scala.collection.mutable.ArrayBuffer.empty[OperationRequest]

    try
      StartupConfig.install(StartupConfig(configFileOverride = Some(tempCfg)))
      CdiTestKit
        .of(
          Reflection.of[JsonStateCodec],
          Reflection.of[DefaultStateStore],
          Reflection.of[DefaultBackendSelector],
          Reflection.of[PlatformProducers],
          Reflection.of[TestPortableVolumes],
          Reflection.of[DummyViewKind],
          Reflection.of[DefaultWorkspace],
          Reflection.of[ReflectiveCommandRegistry],
          Reflection.of[DefaultKeymap],
          Reflection.of[VirtualThreadTasks],
          Reflection.of[NavigationAndPanelCommands],
          Reflection.of[AppAndSystemCommands],
          Reflection.of[OperationCommands],
          Reflection.of[ViewCommands],
          Reflection.of[RemoteCommands]
        )
        .mock[AppThread](appThread)
        .mock[Interaction](interaction)
        .mock[RemoteConnectDialog](new RemoteConnectDialog:
          override def choose(profiles: Seq[RemoteProfile]): Option[RemoteConnectChoice] =
            Some(RemoteConnectChoice(RemoteProfile("Neu", "example.org", user = "anna"), remember = false))
        )
        .mock[OperationService](new OperationService:
          override def submit(request: OperationRequest): Unit = transfers += request
        )
        .mock[ShellService](new ShellService {
          override def supported: Boolean                = true
          override def openDefault(path: java.nio.file.Path): Unit = ()
          override def showProperties(path: java.nio.file.Path): Boolean = false
        })
        .mock[MountManager](new MountManager {
          override def withSession[A](root: RootRef)(use: VfsSession => A)(using Cancel): A =
            throw VfsException(VfsError.Unsupported("test"))
          override def close(): Unit = ()
        })
        .mock[TerminalService](new TerminalService {
          override def supported: Boolean                    = true
          override def openExternal(dir: java.nio.file.Path): Unit = ()
        })
        .mock[Vfs](new Vfs {
          override def listBatches(loc: Location)(onBatch: Seq[Entry] => Unit)(using Cancel): Unit = ()
          override def listAll(loc: Location)(using Cancel): Vector[Entry] = Vector.empty
          override def stat(loc: Location)(using Cancel): Entry =
            Entry("x", EntryKind.File, None, None)
          override def localPath(loc: Location): Option[java.nio.file.Path] = None
        })
        .run { container =>
          val store    = container.select[StateStore].get
          val ws       = container.select[Workspace].get
          val registry = container.select[CommandRegistry].get
          val keymap   = container.select[Keymap].get

          store.initializeOnAppThread()
          val locA = Location(RootRef.Local, VfsPath(Seq("C:", "Alpha")))
          val locB = Location(RootRef.Local, VfsPath(Seq("D:", "Beta")))
          ws.ensureInitialized(Seq(locA, locB))

          assert(ws.activePanelId.get == "left")
          assert(ws.targetPanel.get.map(_.id).contains("right"))

          assert(registry.enabled("panel.switch").get)
          assert(registry.enabled("nav.parent").get)
          assert(!registry.enabled("file.copy").get)
          assert(!registry.enabled("mark.toggle").get) // DummyView does not implement Markable
          val dragged = Vector(locA / "entry.txt")
          val dropped = TransferInput(dragged, locB / "subfolder", promptForDestination = false)
          assert(registry.executeTransfer("file.copy", dropped))
          assert(registry.executeTransfer("file.move", dropped))
          assert(!registry.executeTransfer("file.trash", dropped))
          assert(transfers.toVector == Vector(
            OperationRequest.Transfer(dragged, dropped.destination, move = false),
            OperationRequest.Transfer(dragged, dropped.destination, move = true)
          ))

          // The drive picker offers the saved servers and opens one or a new connection
          def shown: Location = ws.activeView.get.get.capability[HasLocation].get.location.get
          def pickRoot(choice: RootChoice): Location =
            interaction.nextRootChoice = Some(choice)
            assert(registry.execute("panel.roots.active"))
            val deadline = System.nanoTime() + 4_000_000_000L
            appThread.runAll()
            while shown.root == RootRef.Local && System.nanoTime() < deadline do
              Thread.sleep(10)
              appThread.runAll()
            interaction.nextRootChoice = None
            shown
          store.state.remotes.add(RemoteProfile("Testserver", "127.0.0.1", port = 2222, user = "tester", directory = "/projekt"))
          val server = Location(RootRef.Remote("sftp", "Testserver"), VfsPath(Seq("projekt")))
          assert(pickRoot(RootChoice.Open(server)) == server)
          assert(interaction.offeredServers == Seq(ServerInfo("Testserver", "tester@127.0.0.1:2222", server)))
          ws.activeView.get.get.capability[Navigable].get.navigate(locA)
          assert(pickRoot(RootChoice.NewConnection) == Location(RootRef.Remote("sftp", "Neu"), VfsPath.Root))
          assert(store.state.remotes.snapshot.map(_.id) == Vector("Testserver", "Neu"))
          ws.activeView.get.get.capability[Navigable].get.navigate(locA)
          store.state.remotes.setAll(Vector.empty)

          // Execute panel.switch and panel.swap via registry
          assert(registry.execute("panel.switch"))
          assert(ws.activePanelId.get == "right")
          assert(ws.targetPanel.get.map(_.id).contains("left"))

          assert(registry.execute("panel.swap"))
          assert(ws.panels.snapshot.map(_.id) == Vector("right", "left"))
          assert(ws.activeView.get.get.capability[HasLocation].get.location.get == locA)
          assert(ws.targetView.get.get.capability[HasLocation].get.location.get == locB)

          // Tabs and layout splitting
          assert(registry.execute("tab.new"))
          assert(ws.activePanel.get.get.tabs.size == 2)
          assert(registry.execute("tab.close"))
          assert(ws.activePanel.get.get.tabs.size == 1)

          assert(registry.execute("layout.splitHorizontal"))
          assert(ws.panels.size == 3)
          assert(registry.execute("panel.close"))
          assert(ws.panels.size == 2)

          // Keymap resolution, F-bar projection, and user overrides
          assert(keymap.resolve("Tab", Seq("view:list", "panel", "global")).contains("panel.switch"))

          // Space marks like Insert and goes on to the next line.
          assert(keymap.resolve("Space", Seq("view:list", "panel", "global")).contains("mark.toggleAndMeasure"))
          assert(keymap.resolve("Insert", Seq("view:list", "panel", "global")).contains("mark.toggle"))
          val advances = scala.collection.mutable.ArrayBuffer.empty[Boolean]
          val markable = new Markable:
            override def toggleMark(advance: Boolean): Unit                       = advances += advance
            override def invertMarks(): Unit                                      = ()
            override def markAll(): Unit                                          = ()
            override def clearMarks(): Unit                                       = ()
            override def markWhere(matches: Item => Boolean, mark: Boolean): Int = 0
          val navigation = container.select[NavigationAndPanelCommands].get
          navigation.markToggleWithSpace(markable)
          navigation.markToggle(markable)
          assert(advances == Seq(true, true))

          assert(keymap.functionBarSlot(ctrl = false, alt = false, shift = false, meta = false, slot = 1).get.contains("app.settings"))
          assert(keymap.functionBarSlot(ctrl = false, alt = true, shift = false, meta = false, slot = 1).get.contains("panel.roots.left"))

          store.state.settings.get.keymap.add(KeyBindingOverride("F1", "view.refresh", "global"))
          assert(keymap.functionBarSlot(ctrl = false, alt = false, shift = false, meta = false, slot = 1).get.contains("view.refresh"))

          ws.close()
          container.select[Tasks].get.close()
          store.close()
        }
    finally
      StartupConfig.install(StartupConfig())
      Files.deleteIfExists(tempCfg)
