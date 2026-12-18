package com.anjunar.jcommander.document

import java.nio.ByteBuffer
import java.nio.file.{Files, Path}
import java.util.concurrent.{CountDownLatch, FutureTask, TimeUnit}
import scala.collection.concurrent.TrieMap

import javafx.application.Platform

import com.anjunar.jcommander.core.{ContentService, ContentSource, VirtualThreadTasks}
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.{AppThread, Interaction}
import com.anjunar.jcommander.spi.testkit.ScriptedInteraction
import com.anjunar.jcommander.state.{DefaultStateStore, JsonStateCodec, StartupConfig}
import com.anjunar.jcommander.ui.i18n.Languages
import com.anjunar.jcommander.viewer.*
import com.anjunar.scalaee.ui.component.UiEnvironment
import com.anjunar.scalaee.ui.javafx.fx.FxEnvironment

import org.scalatest.Assertions

object DocumentFixture:
  /** JavaFX starts once per process. */
  lazy val toolkit: Unit =
    val ready = new CountDownLatch(1)
    Platform.startup(() => ready.countDown())
    Platform.setImplicitExit(false)
    if !ready.await(20, TimeUnit.SECONDS) then throw new IllegalStateException("JavaFX did not start")

/** The FX thread, files in memory and scripted answers for the windows of this module. */
trait DocumentFixture extends Assertions:

  protected def fx[A](body: => A): A =
    DocumentFixture.toolkit
    if Platform.isFxApplicationThread then body
    else
      val task = new FutureTask[A](() => body)
      Platform.runLater(task)
      task.get(20, TimeUnit.SECONDS)

  protected def eventually(what: String)(condition: => Boolean): Unit =
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
    var met      = fx(condition)
    while !met && System.nanoTime() < deadline do
      Thread.sleep(25)
      met = fx(condition)
    assert(met, what)

  private object fxThread extends AppThread:
    override def isAppThread: Boolean             = Platform.isFxApplicationThread
    override def execute(task: () => Unit): Unit = Platform.runLater(() => task())

  /** Files in memory, read and written like the virtual file system's. */
  private final class MemoryContent(files: TrieMap[Location, Array[Byte]]) extends ContentService:
    override def open(at: Location, onCopied: Long => Unit)(using Cancel): ContentSource =
      val bytes = files.getOrElse(at, throw VfsException(VfsError.NotFound(at.displayString)))
      new ContentSource:
        override def location: Location      = at
        override def size: Long              = bytes.length
        override def localPath: Option[Path] = None
        override def close(): Unit           = ()
        override def read(position: Long, dst: ByteBuffer)(using Cancel): Int =
          val count = math.min(dst.remaining.toLong, bytes.length - position).toInt
          if count <= 0 then -1 else { dst.put(bytes, position.toInt, count); count }
    override def save(location: Location, bytes: Array[Byte])(using Cancel): Unit = files.put(location, bytes): Unit

  protected final class Answers(answer: Option[Int]):
    var asked = Vector.empty[Seq[Message]]
    private val base = new ScriptedInteraction
    base.nextText = Some("Kopie.docx")
    def errors: Seq[(Message, Message)] = base.errors.toSeq
    val interaction: Interaction = new Interaction:
      export base.{showError, showInfo, confirm, askText, chooseVolume, chooseFavorite, editSettings}
      override def choose(title: Message, prompt: Message, details: Seq[Message], answers: Seq[Message]): Option[Int] =
        asked :+= details
        answer

  protected val folder: Location = Location.fromLocalPath(Path.of(System.getProperty("java.io.tmpdir")))

  protected def environment(files: TrieMap[Location, Array[Byte]], author: String = "", theme: String = "light"): ViewerEnvironment =
    StartupConfig.install(StartupConfig(configFileOverride = Some(Files.createTempDirectory("jc-doc").resolve("config.json"))))
    val store = new DefaultStateStore(new JsonStateCodec(), fxThread)
    fx(store.initializeFrom(Right(None)))
    fx {
      store.state.settings.get.viewer.get.author.set(author)
      store.state.settings.get.general.get.theme.set(theme)
    }
    new ViewerEnvironment(new MemoryContent(files), new VirtualThreadTasks(fxThread), store, null)

  /** What the main window hands to the windows it opens. */
  protected def germanUi: UiEnvironment = FxEnvironment(i18n = Languages.createRuntime(Some("de"), EmberLanguages.catalog))
