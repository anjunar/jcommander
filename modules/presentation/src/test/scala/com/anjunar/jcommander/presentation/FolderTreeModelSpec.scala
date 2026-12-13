package com.anjunar.jcommander.presentation

import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.core.*
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.testkit.{ManualAppThread, MemoryVfsProvider}
import com.anjunar.jcommander.state.*
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty}

final class FolderTreeModelSpec extends AnyFunSuite:

  test("the tree lists a hidden folder only when it lies on the way to its location"):
    val tempCfg   = Files.createTempFile("jc-tree-cfg", ".json")
    val appThread = new ManualAppThread()
    val memVfs    = new MemoryVfsProvider(scheme = "file", batchSize = 32)
    val store     = new DefaultStateStore(new JsonStateCodec(), appThread)
    val tasks     = new VirtualThreadTasks(appThread)
    val bus       = new DefaultVfsChangeBus(appThread)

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

    def local(segments: String*) = Location(RootRef.Local, VfsPath(segments))

    def childrenOf(model: FolderTreeModel, node: FolderNode): Seq[String] =
      var delivered = Option.empty[Seq[String]]
      model.children(node)(nodes => delivered = Some(nodes.map(_.label)))
      val deadline = System.nanoTime() + 4_000_000_000L
      while delivered.isEmpty && System.nanoTime() < deadline do
        Thread.sleep(5)
        appThread.runAll()
      delivered.getOrElse(fail("Timed out waiting for the children"))

    try
      StartupConfig.install(StartupConfig(configFileOverride = Some(tempCfg)))
      store.initializeOnAppThread()
      memVfs.putDirectory(VfsPath(Seq("C:", "Users", "AppData")), hidden = true)
      memVfs.putDirectory(VfsPath(Seq("C:", "Users", "AppData", "Temp")))
      memVfs.putDirectory(VfsPath(Seq("C:", "Users", "Documents")))

      val users = FolderNode.of(local("C:", "Users"))

      val inside = new FolderTreeState
      inside.location.set(local("C:", "Users", "AppData", "Temp"))
      val revealing = new FolderTreeModel(inside, panelCtx, store, vfs, tasks, bus, () => fail("no workspace needed"))
      assert(childrenOf(revealing, users) == Seq("AppData", "Documents"))
      revealing.close()

      val outside = new FolderTreeState
      outside.location.set(local("C:", "Users", "Documents"))
      val plain = new FolderTreeModel(outside, panelCtx, store, vfs, tasks, bus, () => fail("no workspace needed"))
      assert(childrenOf(plain, users) == Seq("Documents"))
      plain.close()
    finally
      tasks.close()
      store.close()
      StartupConfig.install(StartupConfig())
      Files.deleteIfExists(tempCfg)
      Files.deleteIfExists(SessionLock.fileOf(tempCfg))
