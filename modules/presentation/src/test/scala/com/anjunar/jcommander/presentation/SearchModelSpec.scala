package com.anjunar.jcommander.presentation

import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.core.*
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.{ManualAppThread, MemoryVfsProvider, ScriptedInteraction}
import com.anjunar.jcommander.state.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.reflection.Reflection

object SearchModelFixture:
  @volatile var files: MemoryVfsProvider = new MemoryVfsProvider(scheme = "file", batchSize = 3)

@ApplicationScoped
class SearchModelFiles extends VfsProvider:
  override val scheme: String = "file"
  override def open(root: RootRef)(using Cancel): VfsSession = SearchModelFixture.files.open(root)

final class SearchModelSpec extends AnyFunSuite:
  private val work = Location(RootRef.Local, VfsPath(Seq("C:", "Work")))

  private final class Env(
      val appThread: ManualAppThread,
      val store: StateStore,
      val workspace: Workspace,
      val searches: SearchService,
      val bus: VfsChangeBus,
      val jobs: JobManager
  ):
    def left: PanelHandle = workspace.panels.asSeq.find(_.id == "left").get

    def await(condition: => Boolean): Unit =
      val deadline = System.nanoTime() + 5_000_000_000L
      appThread.runAll()
      while !condition && System.nanoTime() < deadline do
        Thread.sleep(5)
        appThread.runAll()
      assert(condition, "timed out waiting for the search or the list")

  private def withWorkspace(test: Env => Unit): Unit =
    val tempCfg   = Files.createTempFile("jc-search-model", ".json")
    val appThread = new ManualAppThread()
    val files     = new MemoryVfsProvider(scheme = "file", batchSize = 3)
    SearchModelFixture.files = files
    files.putText(work.path / "readme.md", "root")
    files.putText(work.path / "docs" / "readme.md", "docs readme")
    files.putText(work.path / "docs" / "guide.txt", "guide")
    files.putText(work.path / "src" / "Main.scala", "object Main")
    try
      StartupConfig.install(StartupConfig(configFileOverride = Some(tempCfg)))
      CdiTestKit
        .of(
          Reflection.of[JsonStateCodec],
          Reflection.of[DefaultStateStore],
          Reflection.of[VirtualThreadTasks],
          Reflection.of[DefaultVfsChangeBus],
          Reflection.of[DefaultMountManager],
          Reflection.of[DefaultVfs],
          Reflection.of[DefaultJobManager],
          Reflection.of[DefaultSearchService],
          Reflection.of[SearchVfsProvider],
          Reflection.of[SearchModelFiles],
          Reflection.of[FileListViewKind],
          Reflection.of[DefaultWorkspace]
        )
        .mock[AppThread](appThread)
        .mock[Interaction](new ScriptedInteraction())
        .mock[GitStatusService](new GitStatusService:
          override def statusOf(folder: java.nio.file.Path)(using Cancel): Option[Map[String, GitMark]] = None
        )
        .mock[DirectoryWatcher](new DirectoryWatcher:
          override def watch(directory: Location)(onChange: () => Unit)(using Cancel): Unit = ()
        )
        .run { container =>
          val store    = container.select[StateStore].get
          val ws       = container.select[Workspace].get
          val searches = container.select[SearchService].get
          store.initializeOnAppThread()
          store.state.settings.get.general.get.restoreSession.set(false)
          ws.ensureInitialized(Seq(work, work))
          try test(new Env(appThread, store, ws, searches, container.select[VfsChangeBus].get, container.select[JobManager].get))
          finally
            searches.close()
            ws.close()
            container.select[Tasks].get.close()
            store.close()
        }
    finally
      StartupConfig.install(StartupConfig())
      Files.deleteIfExists(tempCfg)

  private def listOf(panel: PanelHandle): FileListModel =
    panel.activeView.get.collect { case list: FileListModel => list }.get

  test("SearchModel streams formatted hits, keeps a history, and validates the form"):
    withWorkspace { env =>
      val store = env.store
      val model = new SearchModel(work, env.left, env.searches, store)
      assert(model.folder.get == work.displayString)
      assert(model.pattern.get == "*")
      assert(model.canStart.get)
      assert(model.headline.get == Message.of("search.ready"))

      model.pattern.set("readme")
      model.excludes.set("src, .git")
      assert(model.start())
      val job = model.job.get.get
      env.await(job.state.get == JobState.Finished && model.rows.size == 2)
      assert(model.rows.asSeq.map(_.name) == Seq("readme.md", "readme.md"))
      assert(model.rows.asSeq.map(_.place) == Seq(".", "docs"))
      assert(model.rows.asSeq.forall(_.iconKey == IconKey.File))
      assert(model.headline.get == Message.of("search.hits", "count" -> 2))
      assert(model.detail.get == Message.of("search.done"))
      assert(!model.running.get)
      assert(store.state.history.get.searchPatterns.asSeq.headOption.contains("readme"))
      assert(store.state.history.get.searchExcludes.get == "src, .git")

      // A new search replaces the hits and releases the previous one, which was not kept.
      model.pattern.set("*.txt")
      assert(model.start())
      assert(env.searches.find(job.id).isEmpty)
      val second = model.job.get.get
      env.await(second.state.get == JobState.Finished && model.rows.size == 1)
      assert(model.rows(0).name == "guide.txt")
      assert(model.rows(0).place == "docs")
      assert(store.state.history.get.searchPatterns.asSeq.take(2) == Seq("*.txt", "readme"))

      // Invalid input blocks the search and says why.
      model.syntax.set(PatternSyntax.Regex)
      model.pattern.set("([")
      assert(!model.canStart.get)
      assert(!model.start())
      assert(model.request.get.left.exists(_.key == "search.invalidPattern"))
      model.syntax.set(PatternSyntax.Glob)
      model.folder.set("")
      assert(model.request.get.left.exists(_.key == "search.invalidFolder"))
      model.folder.set(work.displayString)

      // Further filters: sizes in a unit, a date range, text inside the files.
      model.pattern.set("*")
      assert(model.activeFilters.get == 0)
      assert(model.request.get.toOption.get.filters.isEmpty)
      model.sizeMin.set("0,5")
      model.modified.set(ModifiedRange.Today)
      model.content.set("readme")
      assert(model.activeFilters.get == 3)
      val filters = model.request.get.toOption.get.filters
      assert(filters.contains(SearchFilter.Size(Some(512L), None)))
      assert(filters.contains(SearchFilter.Content("readme")))
      assert(filters.exists {
        case SearchFilter.Modified(Some(after), None) => !after.isAfter(java.time.Instant.now())
        case _                                        => false
      })
      model.sizeMax.set("0.25")
      assert(model.request.get.left.exists(_.key == "search.invalidSize"))
      model.sizeMax.set("viel")
      assert(model.request.get.left.exists(_.key == "search.invalidSize"))
      assert(!model.start())
      model.sizeMax.set("")
      model.sizeMin.set("")
      model.modified.set(ModifiedRange.Anytime)

      // Only files whose text contains the words are hits.
      assert(model.start())
      val third = model.job.get.get
      env.await(third.state.get == JobState.Finished)
      assert(model.rows.asSeq.map(r => r.name -> r.place) == Seq("readme.md" -> "docs"))
      model.content.set("")
      model.excludes.set("")
      model.sizeMin.set("6")
      model.sizeUnit.set(SizeUnit.B)
      assert(model.start())
      val fourth = model.job.get.get
      env.await(fourth.state.get == JobState.Finished)
      assert(model.rows.asSeq.map(_.name).toSet == Set("readme.md", "Main.scala"))
      assert(model.activeFilters.get == 1)

      // Closing the dialog without a tab forgets the search.
      model.close()
      assert(env.searches.find(fourth.id).isEmpty)
      assert(!model.start())
    }

  test("results open as a list tab with real locations; go to file leaves the result tab alone"):
    withWorkspace { env =>
      val left = env.left
      env.await(!listOf(left).loading.get)
      val model = new SearchModel(work, left, env.searches, env.store)
      model.pattern.set("readme.md")
      assert(model.start())
      val job = model.job.get.get
      env.await(job.state.get == JobState.Finished && model.rows.size == 2)

      assert(model.openAsTab())
      assert(left.tabs.size == 2)
      val results = listOf(left)
      assert(results.location.get == job.location)
      env.await(!results.loading.get && results.rows.size == 2)
      // The tab is titled after the search; sorting it is not remembered for later sessions.
      assert(results.title.get == "readme.md in Work")
      results.sortBy(SortSpec(SortKey.Size, descending = true))
      assert(env.store.state.folderSorts.get(job.location.toUri).isEmpty)
      val rows = results.rows.asSeq
      assert(rows.map(_.name) == Seq("readme.md", "readme.md"))
      assert(rows.map(_.item.location).toSet == Set(work / "readme.md", work / "docs" / "readme.md"))
      assert(rows.map(_.placeText).toSet == Set(work.displayString, (work / "docs").displayString))

      // Same names, different files: each is marked on its own and commands see the real files.
      results.cursorIndex.set(0)
      results.toggleMark(advance = true)
      assert(results.marked.size == 1)
      results.toggleMark(advance = true)
      assert(results.marked.asSeq.map(_.location).toSet == rows.map(_.item.location).toSet)

      // A deleted hit disappears from the open tab.
      given Cancel = Cancel.Uncancelled
      SearchModelFixture.files.open(RootRef.Local).delete(work.path / "readme.md")
      env.bus.publish(VfsChanged(work / "readme.md", ChangeKind.Deleted))
      env.await(results.rows.size == 1)

      model.selected.set(0)
      assert(model.selectedRow.map(_.item.location).contains(work / "docs" / "readme.md"))
      assert(model.goToFile())
      assert(left.tabs.size == 3)
      val folder = listOf(left)
      assert(folder.location.get == work / "docs")
      env.await(!folder.loading.get && folder.cursor.get.exists(_.name == "readme.md"))
      assert(left.tabs.asSeq.exists(_.view eq results))

      // The kept search outlives the dialog; a result tab that moves on to a folder lets it go.
      model.close()
      assert(env.searches.find(job.id).isDefined)
      results.navigate(work)
      env.await(!results.loading.get && results.location.get == work)
      assert(env.searches.find(job.id).isEmpty)
      assert(!env.jobs.jobs.asSeq.exists(_ eq job))

      def search(pattern: String): (SearchModel, SearchJob) =
        val dialog = new SearchModel(work, left, env.searches, env.store)
        dialog.pattern.set(pattern)
        assert(dialog.start())
        val started = dialog.job.get.get
        env.await(!started.state.get.active)
        assert(dialog.openAsTab())
        dialog -> started

      // Closing the last tab that shows a search releases it once the dialog is gone ...
      val (closedFirst, kept) = search("*.txt")
      closedFirst.close()
      assert(env.searches.find(kept.id).isDefined)
      left.closeTab(left.tabs.asSeq.last)
      assert(env.searches.find(kept.id).isEmpty)
      assert(!env.jobs.jobs.asSeq.exists(_ eq kept))

      // ... and while the dialog still shows it, the dialog's end does.
      val (stillOpen, shown) = search("*.md")
      left.closeTab(left.tabs.asSeq.last)
      assert(env.searches.find(shown.id).isDefined)
      assert(stillOpen.rows.size == 1)
      stillOpen.close()
      assert(env.searches.find(shown.id).isEmpty)
    }
