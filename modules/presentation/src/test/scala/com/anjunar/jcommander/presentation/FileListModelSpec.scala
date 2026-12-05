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
    val codec     = new ReflectiveStateCodec()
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

      assert(lastError.isEmpty)
      model.close()
    finally
      finishSlowListing.countDown()
      tasks.close()
      store.close()
      StartupConfig.install(StartupConfig())
      Files.deleteIfExists(tempCfg)
