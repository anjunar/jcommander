package com.anjunar.jcommander.app

import java.nio.file.{Files, Path, Paths}
import scala.util.Using
import scala.util.control.NonFatal

import com.anjunar.jcommander.core.{LocalOperationEngine, Vfs}
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.{AppDirectories, IconService, NativeImage, OperationControl, OperationEvent, Os}
import com.anjunar.jcommander.state.StartupConfig
import com.anjunar.scalaee.cdi.se.SeContainerInitializer

/** `JCommander --smoke-test <folder>`: the smoke test of a delivered build (§14 "Native Image"),
  * without a window. It starts the container, lists the folder, asks for a file icon, copies a file through the local
  * engine the platform chose and reports on standard output. Exit code 0 means passed.
  */
object SmokeTest:
  def run(folder: Path): Int =
    try
      val directory = Files.createDirectories(folder.toAbsolutePath.normalize())
      StartupConfig.install(StartupConfig(configFileOverride = Some(directory.resolve("smoke-config.json"))))
      Using.resource(SeContainerInitializer().initialize()) { container =>
        given Cancel = Cancel.Uncancelled
        val source = Files.writeString(directory.resolve("smoke-source.txt"), "JCommander smoke test")
        val target = Files.createDirectories(directory.resolve("smoke-target"))

        val vfs = container.select[Vfs].get
        val listed = vfs.listAll(Location.fromLocalPath(directory)).map(_.name)
        check(listed.contains("smoke-source.txt"), s"listing misses the source: ${listed.mkString(", ")}")

        // Windows always has shell icons: in the native image through the native library.
        val icon = container.select[IconService].get.iconFor(Some(source), source.getFileName.toString, directory = false, 16)
        check(icon.isDefined || Os.current != Os.Windows, "no system icon for a text file")

        val events = Vector.newBuilder[OperationEvent]
        val control = new OperationControl:
          override def isCancelled: Boolean = false
          override def checkpoint(): Unit = ()
          override def decide(question: OperationQuestion): OperationDecision = OperationDecision(OperationAction.Skip)
        val engine = container.select[LocalOperationEngine].get
        engine.run(
          OperationRequest.Transfer(Vector(Location.fromLocalPath(source)), Location.fromLocalPath(target), move = false),
          event => events += event,
          control
        )
        val copy = target.resolve("smoke-source.txt")
        check(Files.isRegularFile(copy) && Files.readString(copy) == "JCommander smoke test", "the copy is missing or differs")
        // Windows has a native copy engine; a build that silently fell back to NIO fails here.
        val native = engine.accelerated
        check(native || Os.current != Os.Windows, "the native library did not load: the copy ran through NIO")

        val network = NetworkSmoke.run(new AppDirectories:
          override def configDirectory: Path = directory.resolve("smoke-config")
          override def cacheDirectory: Path  = directory.resolve("smoke-cache")
        )

        val path  = if native then "native engine" else "NIO engine"
        val image = if NativeImage.running then "native image" else "JVM"
        val icons = if icon.isDefined then "system icon found" else "no system icon"
        println(s"JCommander smoke test passed: ${listed.size} entries listed, $icons, copy through the $path, $network (${Os.current}, $image)")
        0
      }
    catch
      case NonFatal(error) =>
        System.err.println(s"JCommander smoke test failed: $error")
        error.printStackTrace()
        1

  private def check(condition: Boolean, message: => String): Unit =
    if !condition then throw new IllegalStateException(message)

  def folderOf(args: Array[String]): Option[Path] =
    args.toSeq match
      case Seq("--smoke-test", folder, _*) => Some(Paths.get(folder))
      case Seq("--smoke-test")             => Some(Files.createTempDirectory("jcommander-smoke"))
      case _                               => None
