package com.anjunar.jcommander.platform.linux

import java.io.{InputStream, OutputStream}
import java.nio.file.Path

import com.anjunar.jcommander.domain.{VfsError, VfsException}
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** Opening files through GIO, the layer GNOME, Xfce and many file managers share (§5.2 `gio`). */
@Candidate
@Backend(id = "gio", os = Os.Linux, priority = 150, native = true)
@ApplicationScoped
class GioShellService extends ShellService:
  override def probe(): Availability =
    if SystemTools.onPath("gio") || SystemTools.onPath("xdg-open") then Availability.Available
    else Availability.Unavailable("neither gio nor xdg-open")

  override def supported: Boolean = true

  override def openDefault(path: Path): Unit =
    val command =
      if SystemTools.onPath("gio") then Seq("gio", "open", path.toString) else Seq("xdg-open", path.toString)
    val result = SystemTools.run(command)
    if !result.ok then throw VfsException(VfsError.IoFailure(result.err.trim))

  override def showProperties(path: Path): Boolean = false

/** The user's terminal emulator, and a real pseudo terminal for the embedded terminal through
  * `script` from util-linux (§11, `forkpty` without native code).
  */
@Candidate
@Backend(id = "linux", os = Os.Linux, priority = 150, native = true)
@ApplicationScoped
class LinuxTerminalService extends TerminalService:
  override def supported: Boolean = true

  override def openExternal(directory: Path): Unit =
    val command = LinuxTerminals.external(directory, SystemTools.onPath)
      .getOrElse(throw VfsException(VfsError.Unsupported("terminal")))
    new ProcessBuilder(command*).directory(directory.toFile).start()

  override def openPty(directory: Path, columns: Int, rows: Int): Option[Pty] =
    if !SystemTools.onPath("script") then None
    else
      val shell = Option(System.getenv("SHELL")).filter(_.nonEmpty).getOrElse("/bin/sh")
      val builder = new ProcessBuilder(LinuxTerminals.scriptCommand(shell, columns, rows)*)
        .directory(directory.toFile)
        .redirectErrorStream(true)
      builder.environment().put("TERM", "xterm-256color")
      Some(new ScriptPty(builder.start()))

object LinuxTerminals:
  /** Terminal emulators with their option for the start folder, most specific first. */
  def external(directory: Path, available: String => Boolean): Option[Seq[String]] =
    val dir = directory.toString
    val known = Seq(
      Option(System.getenv("TERMINAL")).filter(_.nonEmpty).map(Seq(_)),
      Some(Seq("x-terminal-emulator")),
      Some(Seq("gnome-terminal", s"--working-directory=$dir")),
      Some(Seq("konsole", "--workdir", dir)),
      Some(Seq("xfce4-terminal", s"--working-directory=$dir")),
      Some(Seq("kitty", "--directory", dir)),
      Some(Seq("alacritty", "--working-directory", dir)),
      Some(Seq("xterm"))
    ).flatten
    known.find(command => available(command.head))

  /** `script` gives the shell a pseudo terminal; its size is set before the shell starts. */
  def scriptCommand(shell: String, columns: Int, rows: Int): Seq[String] =
    val start = s"stty cols ${math.max(columns, 1)} rows ${math.max(rows, 1)} 2>/dev/null; exec ${SystemTools.shellQuote(shell)} -i"
    Seq("script", "--quiet", "--flush", "--return", "--command", start, "/dev/null")

/** A shell under `script`: input is echoed and line editing works; the size is fixed at start. */
final class ScriptPty(process: Process) extends Pty:
  override def output: InputStream = process.getInputStream
  override def input: OutputStream = process.getOutputStream
  override def interactive: Boolean = true
  override def resize(columns: Int, rows: Int): Unit = ()
  override def isAlive: Boolean = process.isAlive
  override def exitCode: Option[Int] = if process.isAlive then None else Some(process.exitValue())
  override def close(): Unit =
    process.descendants().forEach(_.destroy())
    process.destroy()

/** Repeats an operation as administrator through polkit's `pkexec` (§6.4). Existing targets are
  * overwritten: the conflict rules of the core ran before the operation failed.
  */
@Candidate
@Backend(id = "pkexec", os = Os.Linux, priority = 150, native = true)
@ApplicationScoped
class PkexecElevationService extends ElevationService:
  override def probe(): Availability =
    if SystemTools.onPath("pkexec") then Availability.Available else Availability.Unavailable("no pkexec")

  override def supported: Boolean = true

  override def run(operation: ElevatedOperation): Unit =
    val command = PkexecCommands.of(operation)
    val program = SystemTools.find(command.head).map(_.toString).getOrElse(s"/usr/bin/${command.head}")
    val result = SystemTools.run(Seq("pkexec", program) ++ command.tail, timeoutSeconds = 3600)
    PkexecCommands.check(result.exit, result.err, operation)

object PkexecCommands:
  def of(operation: ElevatedOperation): Seq[String] = operation match
    case ElevatedOperation.Copy(sources, directory) =>
      Seq("cp", "-a", "-f", "-t", directory.toString, "--") ++ sources.map(_.toString)
    case ElevatedOperation.Move(sources, directory) =>
      Seq("mv", "-f", "-t", directory.toString, "--") ++ sources.map(_.toString)
    case ElevatedOperation.Delete(sources) =>
      // `rm -r` never follows links; it also stays on the volume of each source.
      Seq("rm", "-r", "-f", "--one-file-system", "--") ++ sources.map(_.toString)
    case ElevatedOperation.CreateDirectory(path) => Seq("mkdir", "--", path.toString)
    case ElevatedOperation.Rename(source, name) =>
      if name.isEmpty || name == "." || name == ".." || name.contains('/') || name.contains('\u0000') then
        throw VfsException(VfsError.InvalidName(name))
      Seq("mv", "-f", "-T", "--", source.toString, source.resolveSibling(name).toString)

  /** pkexec answers 126 when the user dismissed the prompt and 127 when not authorized. */
  def check(exit: Int, errors: String, operation: ElevatedOperation): Unit =
    if exit == 126 || exit == 127 then throw VfsException(VfsError.AccessDenied(targetOf(operation)))
    else if exit != 0 then throw VfsException(VfsError.IoFailure(errors.trim))

  private def targetOf(operation: ElevatedOperation): String = operation match
    case ElevatedOperation.Copy(_, directory)    => directory.toString
    case ElevatedOperation.Move(_, directory)    => directory.toString
    case ElevatedOperation.Delete(sources)       => sources.headOption.fold("")(_.toString)
    case ElevatedOperation.CreateDirectory(path) => path.toString
    case ElevatedOperation.Rename(source, _)     => source.toString
