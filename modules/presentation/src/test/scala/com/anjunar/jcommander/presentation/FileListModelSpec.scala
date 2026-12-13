package com.anjunar.jcommander.presentation

import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.{CountDownLatch, TimeUnit}

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.core.*
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.testkit.{ManualAppThread, MemoryVfsProvider}
import com.anjunar.jcommander.state.*
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty}

final class FileListModelSpec extends AnyFunSuite:

  private def awaitDrained(appThread: ManualAppThread, condition: => Boolean): Unit =
    val deadline = System.nanoTime() + 4_000_000_000L
    appThread.runAll()
    while !condition && System.nanoTime() < deadline do
      Thread.sleep(10)
      appThread.runAll()
    assert(condition, "Timed out waiting for async ViewModel task")

  test("FileListModel loads asynchronously, sorts off-thread, marks rows, filters, quick-searches, and cancels superseded navigations without JavaFX"):
    val tempCfg   = Files.createTempFile("jc-pres-cfg", ".json")
    val appThread = new ManualAppThread()
    val memVfs    = new MemoryVfsProvider(scheme = "file", batchSize = 32)
    val codec     = new JsonStateCodec()
    val store     = new DefaultStateStore(codec, appThread)
    val tasks     = new VirtualThreadTasks(appThread)
    val bus       = new DefaultVfsChangeBus(appThread)
    val slowPath  = VfsPath(Seq("C:", "Slow"))
    val finishSlowListing = new CountDownLatch(1)

    val vfs = new Vfs:
      override def listBatches(location: Location)(onBatch: Seq[Entry] => Unit)(using Cancel): Unit =
        if location.path == slowPath then
          onBatch(Seq(Entry("first.txt", EntryKind.File, None, None)))
          require(finishSlowListing.await(5, TimeUnit.SECONDS))
          onBatch(Seq(Entry("late.txt", EntryKind.File, None, None)))
        else
          val session = memVfs.open(location.root)
          try session.list(location.path).foreach(onBatch)
          finally session.close()
      override def listAll(location: Location)(using Cancel): Vector[Entry] =
        val b = Vector.newBuilder[Entry]
        listBatches(location)(b ++= _)
        b.result()
      override def stat(location: Location)(using Cancel): Entry =
        val s = memVfs.open(location.root)
        try s.stat(location.path)
        finally s.close()
      override def localPath(location: Location): Option[java.nio.file.Path] = None

    val activeProp = Property(true)
    var lastError  = Option.empty[VfsError]
    val panelCtx = new PanelContext:
      override def panelId: String                       = "left"
      override def isActive: ReadOnlyProperty[Boolean]   = activeProp
      override def activate(): Unit                      = ()
      override def reportError(error: VfsError): Unit    = lastError = Some(error)
      override def postNotice(message: Message): Unit    = ()

    try
      StartupConfig.install(StartupConfig(configFileOverride = Some(tempCfg)))
      store.initializeOnAppThread()

      val rootPath = VfsPath(Seq("C:", "Work"))
      val otherDir = VfsPath(Seq("C:", "Other"))
      memVfs.putDirectory(rootPath / "sub-folder", modified = Instant.ofEpochSecond(100))
      memVfs.putText(rootPath / "file10.txt", "1234567890", modified = Instant.ofEpochSecond(200))
      memVfs.putText(rootPath / "file2.txt", "12", modified = Instant.ofEpochSecond(300))
      memVfs.putText(rootPath / ".secret", "hidden", hidden = true, modified = Instant.ofEpochSecond(400))
      memVfs.putText(otherDir / "winner.md", "ok")

      val st = new FileListState
      st.location.set(Location(RootRef.Local, rootPath))

      val model = new FileListModel(st, panelCtx, store, vfs, tasks, bus)

      // Rapid second navigation supersedes the first before draining AppThread, then return to Work
      model.navigate(Location(RootRef.Local, otherDir))
      awaitDrained(appThread, !model.loading.get && model.location.get.path == otherDir)
      assert(model.rows.snapshot.map(_.name) == Vector("..", "winner.md"))

      model.navigate(Location(RootRef.Local, rootPath), focus = Some("file2.txt"))
      awaitDrained(appThread, !model.loading.get && model.location.get.path == rootPath)

      // '..' on top, folder first, natural order (file2 < file10), hidden excluded
      assert(model.rows.snapshot.map(_.name) == Vector("..", "sub-folder", "file2.txt", "file10.txt"))
      assert(model.cursorIndex.get == 2)
      assert(model.cursor.get.map(_.name).contains("file2.txt"))

      // Marking toggles and advances cursor
      model.toggleMark(advance = true)
      assert(model.marked.size == 1)
      assert(model.marked(0).name == "file2.txt")
      assert(model.rows(2).marked)
      assert(model.cursorIndex.get == 3)

      // Marking by a condition (compare, mark by pattern) adds to the marks, never the '..' row
      assert(model.markWhere(item => item.name.startsWith("file") || item.isParentLink) == 2)
      assert(model.marked.asSeq.map(_.name).toSet == Set("file2.txt", "file10.txt"))
      assert(model.rows(3).marked && !model.rows(0).marked)
      assert(model.markWhere(_.name == "file10.txt", mark = false) == 1)
      assert(model.marked.asSeq.map(_.name) == Seq("file2.txt"))
      assert(model.markWhere(_.name == "nothing") == 0)

      // QuickSearch jumps cursor to matching prefix
      model.quickSearch("sub")
      assert(model.cursorIndex.get == 1)

      // Sort by size descending keeps '..' and folders on top, reverses file2 vs file10, and remembers folder sort
      model.sortBy(SortSpec(SortKey.Size, descending = true, foldersFirst = true))
      awaitDrained(appThread, model.rows.size == 4 && model.rows(2).name == "file10.txt")
      assert(model.rows.snapshot.map(_.name) == Vector("..", "sub-folder", "file10.txt", "file2.txt"))
      assert(store.state.folderSorts.contains(Location(RootRef.Local, rootPath).toUri))

      // Filter narrows visible rows while keeping '..'
      model.filter.set("file2")
      awaitDrained(appThread, model.rows.size == 2)
      assert(model.rows.snapshot.map(_.name) == Vector("..", "file2.txt"))

      model.navigate(Location(RootRef.Local, slowPath))
      awaitDrained(appThread, model.loading.get && model.location.get.path == slowPath)
      assert(model.rows.snapshot.map(_.name) == Vector("..", "first.txt"))
      model.navigate(Location(RootRef.Local, otherDir))
      finishSlowListing.countDown()
      awaitDrained(appThread, !model.loading.get && model.location.get.path == otherDir)
      assert(model.rows.snapshot.map(_.name) == Vector("..", "winner.md"))

      // Up again (Enter on '..', address bar …): the cursor is back on the folder the user came from
      model.navigate(Location(RootRef.Local, rootPath / "sub-folder"))
      awaitDrained(appThread, !model.loading.get && model.location.get.path == rootPath / "sub-folder")
      model.navigate(Location(RootRef.Local, rootPath))
      awaitDrained(appThread, !model.loading.get && model.location.get.path == rootPath)
      assert(model.cursor.get.map(_.name).contains("sub-folder"))

      // A deleted entry hands the cursor to its neighbour instead of the top of the list
      model.cursorIndex.set(2)
      val vanishing = model.cursor.get.map(_.name).get
      locally {
        given Cancel = Cancel.Uncancelled
        val session = memVfs.open(RootRef.Local)
        try session.delete(rootPath / vanishing)
        finally session.close()
      }
      model.refresh()
      awaitDrained(appThread, !model.loading.get && model.rows.size == 3)
      assert(model.cursorIndex.get == 2)
      assert(!model.cursor.get.map(_.name).contains(vanishing))

      assert(lastError.isEmpty)
      model.close()
    finally
      finishSlowListing.countDown()
      tasks.close()
      store.close()
      StartupConfig.install(StartupConfig())
      Files.deleteIfExists(tempCfg)
      Files.deleteIfExists(SessionLock.fileOf(tempCfg))

  test("going up puts the cursor on the entry that leads back, also out of archives"):
    def local(segments: String*) = Location(RootRef.Local, VfsPath(segments))
    assert(FileRow.childToward(local("C:", "Work"), local("C:", "Work", "a", "b")).contains("a"))
    assert(FileRow.childToward(local("C:", "Work"), local("C:", "Work")).isEmpty)
    assert(FileRow.childToward(local("C:", "Work"), local("C:", "Other", "x")).isEmpty)
    assert(FileRow.childToward(local("C:"), local("C:", "Work")).contains("Work"))
    val archive = Location(RootRef.Archive(local("C:", "Work", "pack.zip")), VfsPath(Seq("docs")))
    assert(FileRow.childToward(local("C:", "Work"), archive).contains("pack.zip"))
    assert(FileRow.childToward(Location(RootRef.Archive(local("C:", "Work", "pack.zip")), VfsPath.Root), archive).contains("docs"))

  test("back and forward walk the folders a list showed, with the cursor where it was"):
    val tempCfg   = Files.createTempFile("jc-pres-history", ".json")
    val appThread = new ManualAppThread()
    val memVfs    = new MemoryVfsProvider(scheme = "file", batchSize = 32)
    val store     = new DefaultStateStore(new JsonStateCodec(), appThread)
    val tasks     = new VirtualThreadTasks(appThread)
    val bus       = new DefaultVfsChangeBus(appThread)
    def at(segments: String*) = Location(RootRef.Local, VfsPath(segments))
    val home  = at("C:", "Home")
    val docs  = at("C:", "Home", "docs")
    val other = at("C:", "Other")
    memVfs.putText(home.path / "a.txt", "a")
    memVfs.putText(home.path / "b.txt", "b")
    memVfs.putText(docs.path / "readme.md", "r")
    memVfs.putText(other.path / "x.txt", "x")
    val vfs = new Vfs:
      override def listBatches(location: Location)(onBatch: Seq[Entry] => Unit)(using Cancel): Unit =
        val session = memVfs.open(location.root)
        try session.list(location.path).foreach(onBatch)
        finally session.close()
      override def listAll(location: Location)(using Cancel): Vector[Entry] =
        val b = Vector.newBuilder[Entry]
        listBatches(location)(b ++= _)
        b.result()
      override def stat(location: Location)(using Cancel): Entry =
        val s = memVfs.open(location.root)
        try s.stat(location.path)
        finally s.close()
      override def localPath(location: Location): Option[java.nio.file.Path] = None
    val panelCtx = new PanelContext:
      override def panelId: String                     = "left"
      override def isActive: ReadOnlyProperty[Boolean] = Property(true)
      override def activate(): Unit                    = ()
      override def reportError(error: VfsError): Unit  = ()
      override def postNotice(message: Message): Unit  = ()
    try
      StartupConfig.install(StartupConfig(configFileOverride = Some(tempCfg)))
      store.initializeOnAppThread()
      val st = new FileListState
      st.location.set(home)
      val model = new FileListModel(st, panelCtx, store, vfs, tasks, bus)
      def shows(location: Location) = !model.loading.get && model.location.get == location
      awaitDrained(appThread, shows(home))
      assert(!model.canGoBack.get && !model.canGoForward.get)
      model.goBack() // nothing to go back to
      model.navigate(home, Some("b.txt"))
      awaitDrained(appThread, shows(home) && model.cursor.get.exists(_.name == "b.txt"))
      assert(!model.canGoBack.get) // the same folder again is no step

      model.navigate(docs)
      awaitDrained(appThread, shows(docs))
      model.navigate(other)
      awaitDrained(appThread, shows(other))
      assert(model.canGoBack.get && !model.canGoForward.get)

      model.goBack()
      awaitDrained(appThread, shows(docs))
      model.goBack()
      awaitDrained(appThread, shows(home))
      assert(model.cursor.get.map(_.name).contains("b.txt"))
      assert(!model.canGoBack.get && model.canGoForward.get)

      model.goForward()
      awaitDrained(appThread, shows(docs))
      assert(model.canGoBack.get && model.canGoForward.get)
      // A new folder cuts off the way forward.
      model.navigate(home)
      awaitDrained(appThread, shows(home))
      assert(!model.canGoForward.get)
      model.goBack()
      awaitDrained(appThread, shows(docs))
      model.goBack()
      awaitDrained(appThread, shows(home))
      assert(!model.canGoBack.get)
      model.close()
    finally
      tasks.close()
      store.close()
      StartupConfig.install(StartupConfig())
      Files.deleteIfExists(tempCfg)
      Files.deleteIfExists(SessionLock.fileOf(tempCfg))

  test("inside a repository the rows carry Git marks and the Git column shows; elsewhere it hides"):
    val tempCfg   = Files.createTempFile("jc-pres-git", ".json")
    val appThread = new ManualAppThread()
    val memVfs    = new MemoryVfsProvider(scheme = "file", batchSize = 32)
    val store     = new DefaultStateStore(new JsonStateCodec(), appThread)
    val tasks     = new VirtualThreadTasks(appThread)
    val bus       = new DefaultVfsChangeBus(appThread)
    def at(segments: String*) = Location(RootRef.Local, VfsPath(segments))
    val repo  = at("C:", "repo")
    val plain = at("C:", "plain")
    memVfs.putText(repo.path / "changed.txt", "a")
    memVfs.putText(repo.path / "clean.txt", "b")
    memVfs.putText(repo.path / "src" / "new.scala", "c")
    memVfs.putText(plain.path / "x.txt", "x")
    val vfs = new Vfs:
      override def listBatches(location: Location)(onBatch: Seq[Entry] => Unit)(using Cancel): Unit =
        val session = memVfs.open(location.root)
        try session.list(location.path).foreach(onBatch)
        finally session.close()
      override def listAll(location: Location)(using Cancel): Vector[Entry] =
        val b = Vector.newBuilder[Entry]
        listBatches(location)(b ++= _)
        b.result()
      override def stat(location: Location)(using Cancel): Entry =
        val s = memVfs.open(location.root)
        try s.stat(location.path)
        finally s.close()
      override def localPath(location: Location): Option[java.nio.file.Path] =
        Some(java.nio.file.Path.of(location.path.segments.last))
    var answer: Option[Map[String, GitMark]] = Some(Map("changed.txt" -> GitMark.Modified, "src" -> GitMark.Untracked))
    val asked = Vector.newBuilder[java.nio.file.Path]
    val git = new GitStatusService:
      override def statusOf(folder: java.nio.file.Path)(using Cancel): Option[Map[String, GitMark]] =
        asked.synchronized(asked += folder)
        if folder.toString.contains("repo") then answer else None
    val panelCtx = new PanelContext:
      override def panelId: String                     = "left"
      override def isActive: ReadOnlyProperty[Boolean] = Property(true)
      override def activate(): Unit                    = ()
      override def reportError(error: VfsError): Unit  = ()
      override def postNotice(message: Message): Unit  = ()
    try
      StartupConfig.install(StartupConfig(configFileOverride = Some(tempCfg)))
      store.initializeOnAppThread()
      val st = new FileListState
      st.location.set(repo)
      val model = new FileListModel(st, panelCtx, store, vfs, tasks, bus, git = Some(git))
      def marks = model.rows.snapshot.filterNot(_.isParentLink).map(row => row.name -> row.gitText).toMap
      awaitDrained(appThread, !model.loading.get && model.inRepository.get)
      assert(marks == Map("changed.txt" -> "M", "clean.txt" -> "", "src" -> "?"))
      // Marking keeps the Git marks
      model.markAll()
      awaitDrained(appThread, model.rows.snapshot.filterNot(_.isParentLink).forall(_.marked))
      assert(marks == Map("changed.txt" -> "M", "clean.txt" -> "", "src" -> "?"))

      // A refresh asks again
      answer = Some(Map("clean.txt" -> GitMark.Added))
      model.refresh()
      awaitDrained(appThread, !model.loading.get && marks("clean.txt") == "A")
      assert(marks("changed.txt") == "")

      model.navigate(plain)
      awaitDrained(appThread, !model.loading.get && model.location.get == plain && !model.inRepository.get)
      assert(marks == Map("x.txt" -> ""))
      model.close()
    finally
      tasks.close()
      store.close()
      StartupConfig.install(StartupConfig())
      Files.deleteIfExists(tempCfg)
      Files.deleteIfExists(SessionLock.fileOf(tempCfg))
