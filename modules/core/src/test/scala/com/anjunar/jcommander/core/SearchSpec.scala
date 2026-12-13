package com.anjunar.jcommander.core

import java.nio.file.Files
import java.util.concurrent.{CountDownLatch, TimeUnit}

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.{ManualAppThread, MemoryVfsProvider, ScriptedInteraction}
import com.anjunar.jcommander.state.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.reflection.Reflection

/** Files the search tests walk: a memory tree for `file:` and a provider for `slow:` whose listing
  * waits until the test opens the gate.
  */
object SearchFixture:
  @volatile var files: MemoryVfsProvider = new MemoryVfsProvider(scheme = "file", batchSize = 2)
  @volatile var entered: CountDownLatch  = new CountDownLatch(1)
  @volatile var gate: CountDownLatch     = new CountDownLatch(1)

@ApplicationScoped
class SearchTestFiles extends VfsProvider:
  override val scheme: String = "file"
  override def open(root: RootRef)(using Cancel): VfsSession = SearchFixture.files.open(root)

@ApplicationScoped
class SearchSlowFiles extends VfsProvider:
  override val scheme: String = "slow"
  override def open(root: RootRef)(using Cancel): VfsSession =
    new VfsSession:
      private def unsupported: Nothing = throw VfsException(VfsError.Unsupported("slow"))
      override def capabilities: Set[VfsCapability] = Set.empty
      override def list(dir: VfsPath)(using Cancel): Iterator[Seq[Entry]] =
        SearchFixture.entered.countDown()
        require(SearchFixture.gate.await(5, TimeUnit.SECONDS))
        Iterator(Seq(Entry("sub", EntryKind.Directory, None, None)))
      override def stat(path: VfsPath)(using Cancel): Entry = Entry("slow", EntryKind.Directory, None, None)
      override def read(path: VfsPath)(using Cancel): ReadChannel                    = unsupported
      override def write(path: VfsPath, mode: WriteMode)(using Cancel): WriteChannel = unsupported
      override def createDirectory(path: VfsPath)(using Cancel): Unit                = unsupported
      override def rename(from: VfsPath, to: VfsPath)(using Cancel): Unit            = unsupported
      override def delete(path: VfsPath)(using Cancel): Unit                         = unsupported
      override def localPath(path: VfsPath): Option[java.nio.file.Path]              = None
      override def close(): Unit                                                     = ()

/** Renames and moves inside the memory tree, reporting changes like the real engines do. */
final class SearchMovingEngine(files: MemoryVfsProvider) extends OperationEngine:
  override def supports(request: OperationRequest): Option[Int] = Some(1)

  override def run(request: OperationRequest, emit: OperationEvent => Unit, control: OperationControl): Unit =
    given Cancel = control
    val session = files.open(RootRef.Local)
    def move(from: Location, to: Location): Unit =
      session.rename(from.path, to.path)
      emit(OperationEvent.Changed(VfsChanged(from, ChangeKind.Deleted)))
      emit(OperationEvent.Changed(VfsChanged(to, ChangeKind.Created)))
    request match
      case OperationRequest.Rename(source, name) => move(source, source.parent.get / name)
      case OperationRequest.Transfer(sources, directory, true, asName) =>
        sources.foreach(source => move(source, directory / asName.getOrElse(source.name)))
      case other => throw VfsException(VfsError.Unsupported(other.commandId))

final class SearchSpec extends AnyFunSuite:
  private val root = Location(RootRef.Local, VfsPath(Seq("C:", "Work")))

  private def await(appThread: ManualAppThread, condition: => Boolean): Unit =
    val deadline = System.nanoTime() + 5_000_000_000L
    appThread.runAll()
    while !condition && System.nanoTime() < deadline do
      Thread.sleep(5)
      appThread.runAll()
    assert(condition, "timed out waiting for the search")

  private def names(job: SearchJob): Set[String] = job.hits.asSeq.map(_.name).toSet

  private def searchBeans =
    Seq(
      Reflection.of[DefaultVfsChangeBus],
      Reflection.of[DefaultMountManager],
      Reflection.of[DefaultVfs],
      Reflection.of[DefaultJobManager],
      Reflection.of[DefaultSearchService],
      Reflection.of[SearchVfsProvider],
      Reflection.of[SearchTestFiles],
      Reflection.of[SearchSlowFiles]
    )

  test("searches walk the VFS with excludes and depth, stream into search:<id>, follow changes, and stop"):
    val appThread = new ManualAppThread()
    val files     = new MemoryVfsProvider(scheme = "file", batchSize = 2)
    SearchFixture.files = files
    files.putText(root.path / "a.scala", "a")
    files.putText(root.path / "notes.txt", "n")
    files.putText(root.path / "src" / "B.scala", "b")
    files.putText(root.path / "src" / "deep" / "C.scala", "c")
    files.putText(root.path / "target" / "D.scala", "d")
    files.putText(VfsPath(Seq("C:", "Other")) / "src" / "E.scala", "e")

    CdiTestKit
      .of(searchBeans*)
      .mock[AppThread](appThread)
      .mock[Interaction](new ScriptedInteraction())
      .run { container =>
        val searches = container.select[SearchService].get
        val vfs      = container.select[Vfs].get
        val bus      = container.select[VfsChangeBus].get
        val manager  = container.select[JobManager].get
        val announced = mutable.ArrayBuffer.empty[VfsChanged]
        bus.subscribe(event => if SearchJob.idOf(event.location).isDefined then announced += event)
        given Cancel = Cancel.Uncancelled

        // Excluded folders are neither reported nor searched.
        val job = searches.start(SearchRequest(root, "*.scala", excludes = Seq("target"))).toOption.get
        await(appThread, job.state.get == JobState.Finished)
        assert(names(job) == Set("a.scala", "B.scala", "C.scala"))
        assert(job.hits.asSeq.find(_.name == "C.scala").map(_.location).contains(root / "src" / "deep" / "C.scala"))
        assert(job.folder.get.isEmpty)
        assert(job.folders.get == 3L)
        assert(announced.contains(VfsChanged(job.location, ChangeKind.Refreshed)))

        // Searches show in the job strip, but do not count as file operations that block quitting.
        assert(manager.jobs.asSeq.exists(_ eq job))
        assert(!manager.active.get)

        // The virtual location lists the hits with their real locations; its name is the search's label.
        val listed = vfs.listAll(job.location)
        assert(listed.map(_.name).toSet == names(job))
        assert(listed.forall(entry => entry.origin.exists(_.name == entry.name)))
        assert(listed.flatMap(_.origin).toSet == job.hits.asSeq.map(_.location).toSet)
        assert(vfs.stat(job.location).isDirectory)
        assert(vfs.stat(job.location).name == "*.scala in Work")
        assert(intercept[VfsException](vfs.listAll(job.location / "nested")).error.isInstanceOf[VfsError.NotFound])
        assert(searches.startFolder(job.location) == root)
        assert(searches.startFolder(root) == root)

        // Depth 1 stops below the direct subfolders; a flat search stays in the root.
        val shallow = searches.start(SearchRequest(root, "*.scala", maxDepth = Some(1))).toOption.get
        await(appThread, shallow.state.get == JobState.Finished)
        assert(names(shallow) == Set("a.scala", "B.scala", "D.scala"))
        val flat = searches.start(SearchRequest(root, "*.scala", recursive = false)).toOption.get
        await(appThread, flat.state.get == JobState.Finished)
        assert(names(flat) == Set("a.scala"))

        assert(searches.start(SearchRequest(root, "([", syntax = PatternSyntax.Regex)).isLeft)

        // Deleted and changed files are re-checked when the change bus reports their folder.
        val session = files.open(RootRef.Local)
        session.delete(root.path / "src" / "B.scala")
        bus.publish(VfsChanged(root / "src" / "B.scala", ChangeKind.Deleted))
        await(appThread, !names(job).contains("B.scala"))
        files.putText(root.path / "a.scala", "much longer content")
        bus.publish(VfsChanged(root / "a.scala", ChangeKind.Modified))
        await(appThread, job.hits.asSeq.find(_.name == "a.scala").flatMap(_.entry.size).contains(19L))
        assert(vfs.listAll(job.location).map(_.name).toSet == Set("a.scala", "C.scala"))

        // Renamed and moved hits stay in the results at their new place, also below a moved folder.
        val engine = new SearchMovingEngine(files)
        manager.enqueue(OperationRequest.Rename(root / "a.scala", "renamed.scala"), engine)
        await(appThread, names(job).contains("renamed.scala"))
        assert(job.hits.asSeq.find(_.name == "renamed.scala").map(_.location).contains(root / "renamed.scala"))
        assert(!names(job).contains("a.scala"))
        files.putDirectory(root.path / "lib")
        manager.enqueue(OperationRequest.Transfer(Vector(root / "src"), root / "lib", move = true), engine)
        await(appThread, job.hits.asSeq.exists(_.location == root / "lib" / "src" / "deep" / "C.scala"))
        assert(job.hits.asSeq.map(_.location).toSet == Set(root / "renamed.scala", root / "lib" / "src" / "deep" / "C.scala"))
        assert(vfs.listAll(job.location).flatMap(_.origin).toSet == job.hits.asSeq.map(_.location).toSet)

        // Content filters keep files whose text contains the words, also across read chunks.
        files.putText(root.path / "x.txt", "alpha NEEDLE omega")
        files.putText(root.path / "y.txt", "nothing to see")
        files.putText(root.path / "z.txt", ("." * (TextFinder.ChunkSize - 3)) + "needle")
        val content = searches
          .start(SearchRequest(root, "*.txt", filters = Seq(SearchFilter.Content("needle"))))
          .toOption
          .get
        await(appThread, content.state.get == JobState.Finished)
        assert(names(content) == Set("x.txt", "z.txt"))
        val exact = searches
          .start(SearchRequest(root, "*.txt", caseSensitive = true, filters = Seq(SearchFilter.Content("needle"))))
          .toOption
          .get
        await(appThread, exact.state.get == JobState.Finished)
        assert(names(exact) == Set("z.txt"))

        // Released searches are gone from the strip; their location no longer lists.
        searches.release(job)
        assert(searches.find(job.id).isEmpty)
        assert(!manager.jobs.asSeq.exists(_ eq job))
        assert(intercept[VfsException](vfs.listAll(job.location)).error.isInstanceOf[VfsError.NotFound])

        // A failing start folder fails the search.
        val missing = searches.start(SearchRequest(root / "missing", "*")).toOption.get
        await(appThread, missing.state.get == JobState.Failed)
        assert(missing.error.get.exists(_.isInstanceOf[VfsError.NotFound]))

        // Stopping ends a running search as cancelled.
        SearchFixture.entered = new CountDownLatch(1)
        SearchFixture.gate = new CountDownLatch(1)
        val slow = searches.start(SearchRequest(Location(RootRef.Remote("slow", "p"), VfsPath.Root), "*")).toOption.get
        assert(SearchFixture.entered.await(5, TimeUnit.SECONDS))
        assert(slow.state.get == JobState.Running)
        manager.cancel(slow)
        SearchFixture.gate.countDown()
        await(appThread, slow.state.get == JobState.Cancelled)
        assert(slow.hits.asSeq.isEmpty)

        searches.close()
        manager.close()
      }

  test("search.open opens the dialog on the active location; search tabs do not survive a restart"):
    val tempCfg     = Files.createTempFile("jc-search-cfg", ".json")
    val appThread   = new ManualAppThread()
    val opened      = mutable.ArrayBuffer.empty[(Location, String)]
    val locA        = Location(RootRef.Local, VfsPath(Seq("C:", "Alpha")))
    SearchFixture.files = new MemoryVfsProvider(scheme = "file")
    SearchFixture.files.putDirectory(VfsPath(Seq("C:", "Beta")))

    try
      StartupConfig.install(StartupConfig(configFileOverride = Some(tempCfg)))
      CdiTestKit
        .of(
          (searchBeans ++ Seq(
            Reflection.of[JsonStateCodec],
            Reflection.of[DefaultStateStore],
            Reflection.of[DummyViewKind],
            Reflection.of[DefaultWorkspace],
            Reflection.of[ReflectiveCommandRegistry],
            Reflection.of[SearchCommands]
          ))*
        )
        .mock[AppThread](appThread)
        .mock[Interaction](new ScriptedInteraction())
        .mock[SearchDialog](new SearchDialog:
          override def open(start: Location, panel: PanelHandle): Unit = opened += (start -> panel.id)
        )
        .run { container =>
          val store    = container.select[StateStore].get
          val ws       = container.select[Workspace].get
          val registry = container.select[CommandRegistry].get
          val searches = container.select[SearchService].get
          store.initializeOnAppThread()

          def tab(at: Location): DummyViewState =
            val state = new DummyViewState
            state.location.set(at)
            state
          val window = new WindowState
          window.layout.set(
            SplitLayout.of(
              PanelLayout.of("left", Seq(tab(SearchJob.locationOf("7")), tab(locA)), activeIndex = 1),
              PanelLayout.of("right", Seq(tab(SearchJob.locationOf("8")))),
              SplitOrientation.Horizontal,
              0.5
            )
          )
          store.state.session.get.windows.setAll(Seq(window))
          store.state.session.get.activePanel.set("left")
          ws.ensureInitialized(Nil)

          val left  = ws.panels.asSeq.find(_.id == "left").get
          val right = ws.panels.asSeq.find(_.id == "right").get
          def locations(panel: PanelHandle) = panel.tabs.asSeq.map(_.view.capability[HasLocation].get.location.get)
          assert(locations(left) == Seq(locA))
          assert(left.activeIndex.get == 0)
          assert(locations(right).size == 1)
          assert(!locations(right).head.root.isInstanceOf[RootRef.Virtual])

          assert(registry.enabled("search.open").get)
          assert(registry.execute("search.open"))
          assert(opened.toVector == Vector(locA -> "left"))

          // From a result list, a new search starts in the folder the results came from.
          val beta = Location(RootRef.Local, VfsPath(Seq("C:", "Beta")))
          val job  = searches.start(SearchRequest(beta, "*")).toOption.get
          await(appThread, !job.state.get.active)
          ws.activeView.get.flatMap(_.capability[Navigable]).foreach(_.navigate(job.location, None))
          assert(registry.execute("search.open"))
          assert(opened.last == (beta -> "left"))

          searches.close()
          ws.close()
          store.close()
        }
    finally
      StartupConfig.install(StartupConfig())
      Files.deleteIfExists(tempCfg)
