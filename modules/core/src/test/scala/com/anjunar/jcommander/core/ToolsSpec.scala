package com.anjunar.jcommander.core

import java.nio.file.{Files, Path}

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.{ManualAppThread, ScriptedInteraction}
import com.anjunar.jcommander.state.*
import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.reflection.Reflection

final class ToolsSpec extends AnyFunSuite:

  test("a program without folder is looked up on the search path, on Windows with PATHEXT"):
    val bin   = Path.of("/opt/bin")
    val tools = Path.of("/tools")
    val found = Set(tools.resolve("code.cmd"), bin.resolve("idea"))
    def exists(path: Path) = found.contains(path)
    assert(ProgramLauncher.resolve("code", Os.Windows, Seq(bin, tools), Seq(".EXE", ".CMD"), exists) == tools.resolve("code.cmd").toString)
    assert(ProgramLauncher.resolve("code.cmd", Os.Windows, Seq(tools), Seq(".EXE", ".CMD"), exists) == tools.resolve("code.cmd").toString)
    assert(ProgramLauncher.resolve("idea", Os.Linux, Seq(tools, bin), Nil, exists) == bin.resolve("idea").toString)
    // unknown programs and paths stay as written
    assert(ProgramLauncher.resolve("nowhere", Os.Linux, Seq(bin), Nil, exists) == "nowhere")
    assert(ProgramLauncher.resolve("./run.sh", Os.Linux, Seq(bin), Nil, exists) == "./run.sh")
    assert(ProgramLauncher.resolve("C:\\x\\y.exe", Os.Windows, Seq(bin), Seq(".EXE"), exists) == "C:\\x\\y.exe")

  test("a macOS app bundle opens through open -a"):
    assert(
      ProgramLauncher.command("/Applications/IntelliJ IDEA.app", Seq("/x/a.txt"), Os.MacOs) ==
        Vector("/usr/bin/open", "-a", "/Applications/IntelliJ IDEA.app", "--args", "/x/a.txt")
    )
    assert(ProgramLauncher.command("/Applications/Preview.app/", Nil, Os.MacOs) == Vector("/usr/bin/open", "-a", "/Applications/Preview.app/"))
    assert(ProgramLauncher.command("/usr/bin/vim", Seq("a"), Os.Linux) == Vector("/usr/bin/vim", "a"))

  test("own tools are commands of the registry, have keys in the keymap and start with the panels' folders"):
    val tempCfg     = Files.createTempFile("jc-tools-cfg", ".json")
    val appThread   = new ManualAppThread()
    val interaction = new ScriptedInteraction()
    val launched    = mutable.ArrayBuffer.empty[ToolLaunch]
    val edited      = mutable.ArrayBuffer.empty[ToolContext]
    val palettes    = mutable.ArrayBuffer.empty[String]
    var failNext    = false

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
          Reflection.of[ToolRunner],
          Reflection.of[ToolCommands]
        )
        .mock[AppThread](appThread)
        .mock[Interaction](interaction)
        .mock[MountManager](new MountManager {
          override def withSession[A](root: RootRef)(use: VfsSession => A)(using Cancel): A =
            throw VfsException(VfsError.Unsupported("test"))
          override def close(): Unit = ()
        })
        .mock[Vfs](new Vfs {
          override def listBatches(loc: Location)(onBatch: Seq[Entry] => Unit)(using Cancel): Unit = ()
          override def listAll(loc: Location)(using Cancel): Vector[Entry] = Vector.empty
          override def stat(loc: Location)(using Cancel): Entry = Entry("x", EntryKind.File, None, None)
          override def localPath(loc: Location): Option[Path] =
            Option.when(loc.root == RootRef.Local)(Path.of("/" + loc.path.segments.mkString("/")))
        })
        .mock[ProgramLauncher](new ProgramLauncher:
          override def launch(launch: ToolLaunch): Unit =
            if failNext then
              failNext = false
              throw new java.io.IOException("not found")
            launched.synchronized(launched += launch)
        )
        .mock[ToolEditor](new ToolEditor:
          override def edit(context: ToolContext): Unit = edited += context
        )
        .mock[CommandPaletteDialog](new CommandPaletteDialog:
          override def open(): Unit                   = palettes += ""
          override def openWith(prefix: String): Unit = palettes += prefix
        )
        .run { container =>
          val store    = container.select[StateStore].get
          val ws       = container.select[Workspace].get
          val registry = container.select[CommandRegistry].get
          val keymap   = container.select[Keymap].get

          store.initializeOnAppThread()
          val left  = Location(RootRef.Local, VfsPath(Seq("home", "ana")))
          val right = Location(RootRef.Local, VfsPath(Seq("srv", "backup")))
          ws.ensureInitialized(Seq(left, right))

          def settle(until: => Boolean): Unit =
            val deadline = System.nanoTime() + 4_000_000_000L
            appThread.runAll()
            while !until && System.nanoTime() < deadline do
              Thread.sleep(5)
              appThread.runAll()

          // Without tools "Run tool" sets one up; with tools it opens the palette with them only.
          assert(registry.execute("tool.run"))
          assert(edited.size == 1)
          assert(edited.head.folder.contains(Path.of("/home/ana").toString))
          assert(edited.head.target.contains(Path.of("/srv/backup").toString))
          assert(registry.execute("tool.configure"))
          assert(edited.size == 2)

          val sync = ToolDefinition("tool1", "Sync", "rsync", "-a %d/ %t", key = "ctrl+alt+s")
          val open = ToolDefinition("tool2", "Open", "idea", "%p")
          val tab  = ToolDefinition("tool3", "Tab", "x", "", key = "Tab")
          store.state.settings.get.tools.setAll(Vector(sync, open, tab))
          assert(registry.execute("tool.run"))
          assert(palettes.toVector == Vector(Tools.Prefix))

          // The registry knows them by "tool:<id>" with the user's names as title
          assert(Set("tool:tool1", "tool:tool2", "tool:tool3").subsetOf(registry.commandIds))
          assert(registry.dynamicTitle("tool:tool1").contains("Sync"))
          assert(registry.dynamicTitle("panel.switch").isEmpty)
          assert(registry.enabled("tool:tool1").get)
          assert(!registry.enabled("tool:gone").get)
          assert(!registry.execute("tool:gone"))

          // A tool's key resolves to it and wins over a default with the same key in the panels
          assert(keymap.resolve("Ctrl+Alt+S", Seq("view:list", "panel", "global")).contains("tool:tool1"))
          assert(keymap.resolve("Tab", Seq("view:list", "panel", "global")).contains("tool:tool3"))
          assert(keymap.primaryShortcut("tool:tool1").get.contains("Ctrl+Alt+S"))
          store.state.settings.get.tools.setAll(Vector(sync, open))
          assert(keymap.resolve("Tab", Seq("view:list", "panel", "global")).contains("panel.switch"))

          // Running one starts its command line and says so
          assert(registry.execute("tool:tool1"))
          settle(ws.notice.get.exists(_.key == "tool.started"))
          assert(launched.toVector == Vector(
            ToolLaunch("rsync", Vector("-a", Path.of("/home/ana").toString + "/", Path.of("/srv/backup").toString), Some(Path.of("/home/ana").toString))
          ))
          assert(ws.notice.get.contains(Message.of("tool.started", "name" -> "Sync")))

          // A placeholder without anything to stand for stops it before it starts
          assert(registry.execute("tool:tool2"))
          assert(ws.notice.get.map(_.key).contains("tool.noFile"))
          assert(launched.size == 1)

          // A program that does not start is named in the status line
          failNext = true
          assert(registry.execute("tool:tool1"))
          settle(ws.notice.get.exists(_.key == "tool.failed"))
          assert(ws.notice.get.contains(Message.of("tool.failed", "name" -> "Sync", "detail" -> "not found")))

          // Removed tools are gone from the registry and the keymap
          store.state.settings.get.tools.setAll(Vector.empty)
          assert(!registry.enabled("tool:tool1").get)
          assert(!registry.commandIds.contains("tool:tool1"))
          assert(keymap.resolve("Ctrl+Alt+S", Seq("view:list", "panel", "global")).isEmpty)

          ws.close()
          container.select[Tasks].get.close()
          store.close()
        }
    finally
      StartupConfig.install(StartupConfig())
      Files.deleteIfExists(tempCfg)
