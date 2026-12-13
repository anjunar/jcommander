package com.anjunar.jcommander.platform.portable

import java.io.{InputStream, OutputStream}
import java.nio.file.Path

import com.anjunar.jcommander.domain.{VfsError, VfsException}
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** Portable ports without an OS service behind them: they report `supported = false` (§5.2). */
@Candidate
@Backend(id = "portable", os = Os.Any, priority = 100, native = false)
@ApplicationScoped
class PortableSecretStore extends SecretStore:
  override def supported: Boolean = false
  override def load(key: String): Option[Array[Char]] = None
  override def store(key: String, secret: Array[Char]): Unit = ()
  override def remove(key: String): Unit = ()

@Candidate
@Backend(id = "portable", os = Os.Any, priority = 100, native = false)
@ApplicationScoped
class PortableIconService extends IconService:
  override def supported: Boolean = false
  override def iconFor(path: Option[Path], name: String, directory: Boolean, size: Int): Option[IconImage] = None

@Candidate
@Backend(id = "portable", os = Os.Any, priority = 100, native = false)
@ApplicationScoped
class PortableElevationService extends ElevationService:
  override def supported: Boolean = false
  override def run(operation: ElevatedOperation): Unit =
    throw VfsException(VfsError.Unsupported("elevation"))

@Candidate
@Backend(id = "portable", os = Os.Any, priority = 100, native = false)
@ApplicationScoped
class PortableWindowIntegration extends WindowIntegration:
  override def supported: Boolean = false
  override def setProgress(windowTitle: String, state: TaskbarState, done: Long, total: Long): Unit = ()

@Candidate
@Backend(id = "portable", os = Os.Any, priority = 100, native = false)
@ApplicationScoped
class PortableNativeFileClipboard extends NativeFileClipboard:
  override def supported: Boolean = false
  override def read(): Option[(Vector[Path], Boolean)] = None
  override def write(paths: Vector[Path], move: Boolean): Boolean = false

/** Shell attached to pipes: the embedded terminal works line by line without a real PTY (§11). */
final class PipePty(process: Process) extends Pty:
  override def output: InputStream = process.getInputStream
  override def input: OutputStream = process.getOutputStream
  override def interactive: Boolean = false
  override def resize(columns: Int, rows: Int): Unit = ()
  override def isAlive: Boolean = process.isAlive
  override def exitCode: Option[Int] = if process.isAlive then None else Some(process.exitValue())
  override def close(): Unit =
    process.descendants().forEach(_.destroy())
    process.destroy()

object PipePty:
  def start(directory: Path): PipePty =
    val windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows")
    val command =
      if windows then Seq("cmd.exe", "/Q")
      else Seq(Option(System.getenv("SHELL")).filter(_.nonEmpty).getOrElse("/bin/sh"), "-i")
    val builder = new ProcessBuilder(command*).directory(directory.toFile).redirectErrorStream(true)
    builder.environment().put("TERM", "dumb")
    new PipePty(builder.start())
