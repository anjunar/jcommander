package com.anjunar.jcommander.core

import java.io.File
import java.lang.ProcessBuilder.Redirect
import java.nio.file.{Files, Path}
import java.util.Locale
import scala.collection.mutable
import scala.util.Try

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.Os
import com.anjunar.jcommander.state.{StateStore, ToolDefinition}
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.{ReadOnlyProperty, computed}
import com.anjunar.scalaee.reflection.annotation.reflect

/** Commands that come and go while the application runs, such as the user's own tools
  * (`tool:<id>`). The [[CommandRegistry]] asks them for every ID its `@Command` methods do not have.
  */
@reflect
trait DynamicCommands:
  def ids: Set[String]
  def handles(id: String): Boolean

  /** The title as the user wrote it; dynamic commands have no translation. */
  def title(id: String): Option[String]
  def enabled(id: String): ReadOnlyProperty[Boolean]
  def canExecuteNow(id: String): Boolean
  def execute(id: String): Boolean

/** Starts programs of the user's own tools without waiting for them. */
@reflect
trait ProgramLauncher:
  def launch(launch: ToolLaunch): Unit

@ApplicationScoped
class ProcessProgramLauncher extends ProgramLauncher:
  override def launch(launch: ToolLaunch): Unit =
    val builder = new ProcessBuilder(ProgramLauncher.command(launch.program, launch.arguments)*)
    launch.directory.flatMap(dir => Try(Path.of(dir)).toOption).filter(Files.isDirectory(_)).foreach(dir => builder.directory(dir.toFile))
    // Nobody reads what the program writes; a full pipe would stop it.
    builder.redirectErrorStream(true)
    builder.redirectOutput(Redirect.DISCARD)
    builder.start()

object ProgramLauncher:
  /** What to start: a program named without folder is looked up on the search path (on Windows with
    * the extensions of `PATHEXT`, so `code` finds `code.cmd`); a macOS app bundle opens through `open -a`.
    */
  def command(program: String, arguments: Seq[String], os: Os = Os.current): Vector[String] =
    if os == Os.MacOs && program.toLowerCase(Locale.ROOT).stripSuffix("/").endsWith(".app") then
      Vector("/usr/bin/open", "-a", program) ++ (if arguments.isEmpty then Vector.empty else "--args" +: arguments.toVector)
    else resolve(program, os, searchPath(), extensions(os), Files.isRegularFile(_)) +: arguments.toVector

  /** `program` as a path: as it stands when it names a folder, else the first match on `path`. */
  def resolve(program: String, os: Os, path: Seq[Path], extensions: Seq[String], exists: Path => Boolean): String =
    if program.contains('/') || program.contains('\\') then program
    else
      val lower = program.toLowerCase(Locale.ROOT)
      val names =
        if os == Os.Windows && !extensions.exists(ext => lower.endsWith(ext.toLowerCase(Locale.ROOT))) then
          extensions.map(ext => program + ext.toLowerCase(Locale.ROOT))
        else Seq(program)
      path.iterator
        .flatMap(folder => names.iterator.flatMap(name => Try(folder.resolve(name)).toOption))
        .find(exists)
        .map(_.toString)
        .getOrElse(program)

  private def searchPath(): Seq[Path] =
    Option(System.getenv("PATH")).toSeq
      .flatMap(_.split(File.pathSeparator))
      .map(_.trim.stripPrefix("\"").stripSuffix("\""))
      .filter(_.nonEmpty)
      .flatMap(entry => Try(Path.of(entry)).toOption)

  private def extensions(os: Os): Seq[String] =
    if os != Os.Windows then Nil
    else Option(System.getenv("PATHEXT")).getOrElse(".COM;.EXE;.BAT;.CMD").split(';').toSeq.map(_.trim).filter(_.startsWith("."))

object Tools:
  /** Command IDs of the user's own tools: `tool:` and the tool's ID. */
  final val Prefix = "tool:"

  def commandId(tool: ToolDefinition): String = Prefix + tool.id

  /** What the placeholders stand for now: the folders, the cursor and the selection of the panels. */
  def context(workspace: Workspace, vfs: Vfs): ToolContext =
    def folder(view: Option[View]): Option[String] =
      view.flatMap(_.capability[HasLocation]).flatMap(at => vfs.localPath(at.location.get)).map(_.toString)
    def file(item: Item): ToolFile = ToolFile(vfs.localPath(item.location).map(_.toString), item.name)
    val active    = workspace.activeView.get
    val selection = active.flatMap(_.capability[HasSelection])
    ToolContext(
      folder(active),
      folder(workspace.targetView.get),
      selection.flatMap(_.cursor.get).filterNot(_.isParentLink).map(file),
      selection.map(_.effective.filterNot(_.isParentLink).map(file)).getOrElse(Nil)
    )

/** Runs the user's own tools: one command `tool:<id>` per tool of `settings.tools`, for the menu,
  * the command palette and the tool's own key.
  */
@Singleton
class ToolRunner(store: StateStore, workspace: Workspace, vfs: Vfs, launcher: ProgramLauncher, tasks: Tasks)
    extends DynamicCommands:
  private val enabledCache = mutable.HashMap.empty[String, ReadOnlyProperty[Boolean]]

  private def tools: Seq[ToolDefinition] = store.state.settings.get.tools.snapshot

  private def find(id: String): Option[ToolDefinition] = tools.find(tool => Tools.commandId(tool) == id)

  override def ids: Set[String] = tools.map(Tools.commandId).toSet

  override def handles(id: String): Boolean = id.startsWith(Tools.Prefix)

  override def title(id: String): Option[String] = find(id).map(_.name)

  override def enabled(id: String): ReadOnlyProperty[Boolean] =
    enabledCache.getOrElseUpdate(
      id,
      computed {
        store.state.settings().tools().asSeq.exists(tool => Tools.commandId(tool) == id) &&
          workspace.activeView().flatMap(_.capability[HasLocation]).isDefined
      }
    )

  override def canExecuteNow(id: String): Boolean =
    find(id).isDefined && workspace.activeView.get.flatMap(_.capability[HasLocation]).isDefined

  override def execute(id: String): Boolean =
    find(id).filter(_ => canExecuteNow(id)) match
      case None => false
      case Some(tool) =>
        run(tool)
        true

  /** Puts the command line together and starts it; a problem shows in the status line. */
  def run(tool: ToolDefinition): Unit =
    ToolCommandLine.build(tool.program, tool.arguments, tool.directory, Tools.context(workspace, vfs)) match
      case Left(problem) => workspace.postNotice(problem)
      case Right(line) =>
        tasks.run(_ => launcher.launch(line)) {
          case Right(_)                         => workspace.postNotice(Message.of("tool.started", "name" -> tool.name))
          case Left(VfsError.IoFailure(detail)) => workspace.postNotice(Message.of("tool.failed", "name" -> tool.name, "detail" -> detail))
          case Left(error)                      => workspace.postNotice(error.toMessage)
        }

/** UI port of the dialog that sets up the user's own tools; `context` shows what the placeholders
  * stand for right now.
  */
@reflect
trait ToolEditor:
  def edit(context: ToolContext): Unit

@Singleton
class ToolCommands(editor: ToolEditor, palette: CommandPaletteDialog, store: StateStore, vfs: Vfs) extends CommandSet:

  /** The dialog of the own tools: name, program, arguments with placeholders, folder and key. */
  @Command("tool.configure")
  def configure(workspace: Workspace): Unit = editor.edit(Tools.context(workspace, vfs))

  /** The command palette with the own tools only; without any tool yet, the dialog to set one up. */
  @Command("tool.run")
  def choose(workspace: Workspace): Unit =
    if store.state.settings.get.tools.isEmpty then configure(workspace)
    else palette.openWith(Tools.Prefix)
