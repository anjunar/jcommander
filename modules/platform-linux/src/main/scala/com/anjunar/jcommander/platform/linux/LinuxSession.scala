package com.anjunar.jcommander.platform.linux

import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.util.Arrays
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.{VfsError, VfsException}
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** Passwords in the Secret Service (GNOME Keyring, KWallet) through `secret-tool` of libsecret.
  * The secret travels over standard input, never on the command line.
  */
@Candidate
@Backend(id = "libsecret", os = Os.Linux, priority = 150, native = true)
@ApplicationScoped
class LibsecretStore extends SecretStore:
  override def probe(): Availability =
    if SystemTools.onPath("secret-tool") then Availability.Available else Availability.Unavailable("no secret-tool")

  override def supported: Boolean = true

  override def load(key: String): Option[Array[Char]] =
    val result = SystemTools.run(Seq("secret-tool", "lookup") ++ LibsecretStore.attributes(key))
    Option.when(result.ok && result.out.nonEmpty)(result.out.toCharArray)

  override def store(key: String, secret: Array[Char]): Unit =
    val bytes = LibsecretStore.utf8(secret)
    try
      val result = SystemTools.run(Seq("secret-tool", "store", s"--label=JCommander: $key") ++ LibsecretStore.attributes(key), Some(bytes))
      if !result.ok then throw VfsException(VfsError.IoFailure(result.err.trim))
    finally Arrays.fill(bytes, 0.toByte)

  override def remove(key: String): Unit =
    SystemTools.run(Seq("secret-tool", "clear") ++ LibsecretStore.attributes(key))

object LibsecretStore:
  def attributes(key: String): Seq[String] = Seq("application", "jcommander", "key", key)

  def utf8(secret: Array[Char]): Array[Byte] =
    val buffer = UTF_8.encode(java.nio.CharBuffer.wrap(secret))
    val bytes = new Array[Byte](buffer.remaining())
    buffer.get(bytes)
    if buffer.hasArray then Arrays.fill(buffer.array(), 0.toByte)
    bytes

/** Files on the clipboard in the format of GNOME's file managers (`x-special/gnome-copied-files`),
  * which also says whether they were cut. Wayland through `wl-copy`/`wl-paste`, X11 through `xclip`.
  */
@Candidate
@Backend(id = "gnome-files", os = Os.Linux, priority = 150, native = true)
@ApplicationScoped
class GnomeFileClipboard extends NativeFileClipboard:
  private def wayland = Option(System.getenv("WAYLAND_DISPLAY")).exists(_.nonEmpty)
  private def x11     = Option(System.getenv("DISPLAY")).exists(_.nonEmpty)

  override def supported: Boolean =
    (wayland && SystemTools.onPath("wl-copy") && SystemTools.onPath("wl-paste")) || (x11 && SystemTools.onPath("xclip"))

  override def probe(): Availability =
    if supported then Availability.Available else Availability.Unavailable("no clipboard tool")

  override def read(): Option[(Vector[Path], Boolean)] =
    val command =
      if wayland && SystemTools.onPath("wl-paste") then Seq("wl-paste", "--no-newline", "--type", GnomeFileClipboard.Format)
      else Seq("xclip", "-selection", "clipboard", "-target", GnomeFileClipboard.Format, "-out")
    try
      val result = SystemTools.run(command, timeoutSeconds = 5)
      if result.ok then GnomeFileClipboard.decode(result.out) else None
    catch case NonFatal(_) => None

  override def write(paths: Vector[Path], move: Boolean): Boolean =
    val command =
      if wayland && SystemTools.onPath("wl-copy") then Seq("wl-copy", "--type", GnomeFileClipboard.Format)
      else Seq("xclip", "-selection", "clipboard", "-target", GnomeFileClipboard.Format, "-in")
    try SystemTools.feed(command, GnomeFileClipboard.encode(paths, move).getBytes(UTF_8))
    catch case NonFatal(_) => false

object GnomeFileClipboard:
  val Format = "x-special/gnome-copied-files"

  def encode(paths: Vector[Path], move: Boolean): String =
    ((if move then "cut" else "copy") +: paths.map(_.toAbsolutePath.toUri.toString)).mkString("\n")

  def decode(text: String): Option[(Vector[Path], Boolean)] =
    val lines = text.split("\r?\n").iterator.map(_.trim).filter(_.nonEmpty).toVector
    lines.headOption.filter(head => head == "copy" || head == "cut").flatMap { head =>
      val paths = lines.tail.flatMap { line =>
        // Not `Path.of(uri)`: it asks for every installed file system, which the native image cannot hold.
        try Some(new File(URI.create(line)).toPath)
        catch case NonFatal(_) => None
      }
      Option.when(paths.nonEmpty)(paths -> (head == "cut"))
    }

/** Progress on the launcher button through the Unity LauncherEntry API, which the KDE task
  * manager, Dash to Dock and Plank follow (§5.2 "Dock"). Sent with `gdbus`, at most twice a second.
  */
@Candidate
@Backend(id = "launcher-entry", os = Os.Linux, priority = 150, native = true)
@ApplicationScoped
class LauncherEntryIntegration extends WindowIntegration:
  @volatile private var lastSent = 0L
  @volatile private var lastState: TaskbarState = TaskbarState.None

  override def probe(): Availability =
    if SystemTools.onPath("gdbus") && Option(System.getenv("DBUS_SESSION_BUS_ADDRESS")).exists(_.nonEmpty) then Availability.Available
    else Availability.Unavailable("no session bus")

  override def supported: Boolean = true

  override def setProgress(windowTitle: String, state: TaskbarState, done: Long, total: Long): Unit =
    val now = System.nanoTime()
    if state != lastState || now - lastSent > 500_000_000L then
      lastSent = now
      lastState = state
      SystemTools.run(LauncherEntryIntegration.command(LauncherEntryIntegration.desktopId, state, done, total), timeoutSeconds = 5)

object LauncherEntryIntegration:
  /** The desktop file of the installed application; jpackage names it after the package. */
  def desktopId: String = System.getProperty("jcommander.desktopId", "jcommander.desktop")

  def command(desktopId: String, state: TaskbarState, done: Long, total: Long): Seq[String] =
    val visible = state != TaskbarState.None
    val fraction =
      if state == TaskbarState.Normal || state == TaskbarState.Paused || state == TaskbarState.Error then
        if total > 0 then math.max(0.0, math.min(1.0, done.toDouble / total)) else 0.0
      else 0.0
    val urgent = state == TaskbarState.Error
    val properties =
      s"{'progress': <${f"$fraction%.4f".replace(',', '.')}>, 'progress-visible': <$visible>, 'urgent': <$urgent>}"
    Seq(
      "gdbus", "emit", "--session",
      "--object-path", "/com/anjunar/jcommander/launcherentry",
      "--signal", "com.canonical.Unity.LauncherEntry.Update",
      s"application://$desktopId",
      properties
    )
