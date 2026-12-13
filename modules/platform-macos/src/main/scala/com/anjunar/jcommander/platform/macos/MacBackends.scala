package com.anjunar.jcommander.platform.macos

import java.io.{InputStream, OutputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, LinkOption, Path, Paths}
import java.util.{Arrays, HexFormat}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.{Location, VfsError, VfsException, VolumeKind}
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

// --- volumes (§5.2 "DiskArbitration") ---

object MacVolumes:
  private val network = Set("smbfs", "nfs", "afpfs", "webdav", "ftp", "cifs", "macfuse", "osxfuse")
  private val optical = Set("cd9660", "udf", "cddafs")

  def kindOf(fsType: String, isRoot: Boolean): VolumeKind =
    val kind = fsType.toLowerCase(java.util.Locale.ROOT)
    if isRoot then VolumeKind.Fixed
    else if network.contains(kind) then VolumeKind.Network
    else if optical.contains(kind) then VolumeKind.Optical
    else VolumeKind.Removable

  /** `/` and every entry of `/Volumes`; the boot volume appears there as a link to `/` and only
    * lends `/` its name.
    */
  def scan(volumes: Path): Vector[(Path, String)] =
    val entries =
      if !Files.isDirectory(volumes) then Vector.empty
      else Using.resource(Files.list(volumes))(_.iterator().asScala.toVector.sortBy(_.getFileName.toString))
    val bootName = entries.find(entry => Files.isSymbolicLink(entry) && Files.readSymbolicLink(entry).toString == "/")
      .map(_.getFileName.toString).getOrElse("")
    val mounted = entries.filter(entry => !Files.isSymbolicLink(entry) && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS))
      .map(entry => entry -> entry.getFileName.toString)
    (Paths.get("/") -> bootName) +: mounted

@Candidate
@Backend(id = "volumes", os = Os.MacOs, priority = 150, native = true)
@ApplicationScoped
class MacVolumeService extends VolumeService:
  override def roots(): Seq[VolumeInfo] =
    val home = VolumeInfo(Location.fromLocalPath(Paths.get(System.getProperty("user.home", "/")).toAbsolutePath.normalize()), "", VolumeKind.Home)
    val volumes = MacVolumes.scan(Paths.get("/Volumes")).map { (path, label) =>
      val store = try Some(Files.getFileStore(path)) catch case NonFatal(_) => None
      VolumeInfo(
        Location.fromLocalPath(path),
        label,
        MacVolumes.kindOf(store.fold("")(_.`type`()), path.toString == "/"),
        store.flatMap(s => try Some(s.getTotalSpace) catch case NonFatal(_) => None),
        store.flatMap(s => try Some(s.getUsableSpace) catch case NonFatal(_) => None)
      )
    }
    (home +: volumes).distinctBy(_.location)

// --- shell (§5.2 "Launch Services") ---

@Candidate
@Backend(id = "launch-services", os = Os.MacOs, priority = 150, native = true)
@ApplicationScoped
class MacShellService extends ShellService:
  override def probe(): Availability =
    if SystemTools.exists("/usr/bin/open") then Availability.Available else Availability.Unavailable("no /usr/bin/open")

  override def supported: Boolean = true

  override def openDefault(path: Path): Unit =
    val result = SystemTools.run(Seq("/usr/bin/open", "--", path.toString))
    if !result.ok then throw VfsException(VfsError.IoFailure(result.err.trim))

  /** The Finder's information window. */
  override def showProperties(path: Path): Boolean =
    try SystemTools.run(Seq("/usr/bin/osascript", "-e", MacScripts.informationWindow(path))).ok
    catch case NonFatal(_) => false

  /** Finder aliases are bookmark files; the Finder resolves them. */
  override def resolveLink(path: Path): Option[Path] =
    try
      val result = SystemTools.run(Seq("/usr/bin/osascript", "-e", MacScripts.aliasTarget(path)), timeoutSeconds = 10)
      Option.when(result.ok && result.out.trim.startsWith("/"))(Paths.get(result.out.trim))
    catch case NonFatal(_) => None

object MacScripts:
  import SystemTools.appleScriptString

  def informationWindow(path: Path): String =
    s"""tell application "Finder"
       |  activate
       |  open information window of (POSIX file ${appleScriptString(path.toString)} as alias)
       |end tell""".stripMargin

  def aliasTarget(path: Path): String =
    s"""tell application "Finder"
       |  set f to (POSIX file ${appleScriptString(path.toString)} as alias)
       |  if class of item f is alias file then return POSIX path of (original item of item f as alias)
       |end tell""".stripMargin

  /** Runs a shell command as administrator; macOS asks with its own dialog (Authorization Services). */
  def administrator(command: Seq[String]): String =
    s"do shell script ${appleScriptString(command.map(SystemTools.shellQuote).mkString(" "))} with administrator privileges"

// --- terminal (§11 `forkpty` through BSD `script`) ---

@Candidate
@Backend(id = "macos", os = Os.MacOs, priority = 150, native = true)
@ApplicationScoped
class MacTerminalService extends TerminalService:
  override def supported: Boolean = true

  override def openExternal(directory: Path): Unit =
    new ProcessBuilder("/usr/bin/open", "-a", "Terminal", directory.toString).start()

  override def openPty(directory: Path, columns: Int, rows: Int): Option[Pty] =
    if !SystemTools.exists("/usr/bin/script") then None
    else
      val shell = Option(System.getenv("SHELL")).filter(_.nonEmpty).getOrElse("/bin/zsh")
      val builder = new ProcessBuilder(MacTerminal.scriptCommand(shell, columns, rows)*)
        .directory(directory.toFile)
        .redirectErrorStream(true)
      builder.environment().put("TERM", "xterm-256color")
      Some(new MacScriptPty(builder.start()))

object MacTerminal:
  def scriptCommand(shell: String, columns: Int, rows: Int): Seq[String] =
    val start = s"stty cols ${math.max(columns, 1)} rows ${math.max(rows, 1)} 2>/dev/null; exec ${SystemTools.shellQuote(shell)} -i"
    Seq("/usr/bin/script", "-q", "/dev/null", "/bin/sh", "-c", start)

final class MacScriptPty(process: Process) extends Pty:
  override def output: InputStream = process.getInputStream
  override def input: OutputStream = process.getOutputStream
  override def interactive: Boolean = true
  override def resize(columns: Int, rows: Int): Unit = ()
  override def isAlive: Boolean = process.isAlive
  override def exitCode: Option[Int] = if process.isAlive then None else Some(process.exitValue())
  override def close(): Unit =
    process.descendants().forEach(_.destroy())
    process.destroy()

// --- elevation (§6.4 "Authorization Services") ---

@Candidate
@Backend(id = "authorization", os = Os.MacOs, priority = 150, native = true)
@ApplicationScoped
class MacElevationService extends ElevationService:
  override def probe(): Availability =
    if SystemTools.exists("/usr/bin/osascript") then Availability.Available else Availability.Unavailable("no osascript")

  override def supported: Boolean = true

  override def run(operation: ElevatedOperation): Unit =
    val result = SystemTools.run(Seq("/usr/bin/osascript", "-e", MacScripts.administrator(MacElevation.command(operation))), timeoutSeconds = 3600)
    MacElevation.check(result.exit, result.err, operation)

object MacElevation:
  /** BSD tools: options first, `--` before the paths, the target folder last. */
  def command(operation: ElevatedOperation): Seq[String] = operation match
    case ElevatedOperation.Copy(sources, directory) => Seq("/bin/cp", "-pRf", "--") ++ sources.map(_.toString) :+ directory.toString
    case ElevatedOperation.Move(sources, directory) => Seq("/bin/mv", "-f", "--") ++ sources.map(_.toString) :+ directory.toString
    case ElevatedOperation.Delete(sources)          => Seq("/bin/rm", "-R", "-f", "-x", "--") ++ sources.map(_.toString)
    case ElevatedOperation.CreateDirectory(path)    => Seq("/bin/mkdir", "--", path.toString)
    case ElevatedOperation.Rename(source, name) =>
      if name.isEmpty || name == "." || name == ".." || name.contains('/') || name.contains('\u0000') then
        throw VfsException(VfsError.InvalidName(name))
      Seq("/bin/mv", "-f", "--", source.toString, source.resolveSibling(name).toString)

  /** AppleScript error -128 is "User canceled". */
  def check(exit: Int, errors: String, operation: ElevatedOperation): Unit =
    if exit == 0 then ()
    else if errors.contains("(-128)") then throw VfsException(VfsError.AccessDenied(target(operation)))
    else throw VfsException(VfsError.IoFailure(errors.trim))

  private def target(operation: ElevatedOperation): String = operation match
    case ElevatedOperation.Copy(_, directory)    => directory.toString
    case ElevatedOperation.Move(_, directory)    => directory.toString
    case ElevatedOperation.Delete(sources)       => sources.headOption.fold("")(_.toString)
    case ElevatedOperation.CreateDirectory(path) => path.toString
    case ElevatedOperation.Rename(source, _)     => source.toString

// --- keychain (§5.2 "Schlüsselbund") ---

/** Passwords in the login keychain through `security`. Storing goes through its interactive mode on
  * standard input, so the secret never appears in the process list; it is passed as hex (`-X`).
  */
@Candidate
@Backend(id = "keychain", os = Os.MacOs, priority = 150, native = true)
@ApplicationScoped
class KeychainSecretStore extends SecretStore:
  override def probe(): Availability =
    if SystemTools.exists("/usr/bin/security") then Availability.Available else Availability.Unavailable("no security tool")

  override def supported: Boolean = true

  override def load(key: String): Option[Array[Char]] =
    val result = SystemTools.run(Seq("/usr/bin/security", "find-generic-password", "-a", key, "-s", Keychain.Service, "-w"))
    Option.when(result.ok)(result.out.stripSuffix("\n").toCharArray)

  override def store(key: String, secret: Array[Char]): Unit =
    val line = Keychain.addCommand(key, secret)
    try
      val result = SystemTools.run(Seq("/usr/bin/security", "-i"), Some(line))
      if !result.ok then throw VfsException(VfsError.IoFailure(result.err.trim))
    finally Arrays.fill(line, 0.toByte)

  override def remove(key: String): Unit =
    SystemTools.run(Seq("/usr/bin/security", "delete-generic-password", "-a", key, "-s", Keychain.Service))

object Keychain:
  val Service = "JCommander"

  /** One line for `security -i`: update or add, the secret as hexadecimal UTF-8. */
  def addCommand(key: String, secret: Array[Char]): Array[Byte] =
    if key.exists(c => c == '"' || c == '\\' || c == '\n') then throw VfsException(VfsError.InvalidName(key))
    val buffer = UTF_8.encode(java.nio.CharBuffer.wrap(secret))
    val bytes = new Array[Byte](buffer.remaining())
    buffer.get(bytes)
    val hex = HexFormat.of().formatHex(bytes).getBytes(UTF_8)
    Arrays.fill(bytes, 0.toByte)
    val prefix = s"""add-generic-password -U -a "$key" -s "$Service" -X """.getBytes(UTF_8)
    val line = prefix ++ hex ++ "\n".getBytes(UTF_8)
    Arrays.fill(hex, 0.toByte)
    line

// --- Dock (§5.2) ---

/** Progress on the Dock icon through `java.awt.Taskbar`, which macOS implements for the Dock. */
@Candidate
@Backend(id = "dock", os = Os.MacOs, priority = 150, native = true)
@ApplicationScoped
class DockIntegration extends WindowIntegration:
  override def probe(): Availability =
    try
      if !NativeImage.awtAvailable then Availability.Unavailable("no AWT in the native image on macOS")
      else if java.awt.Taskbar.isTaskbarSupported && java.awt.Taskbar.getTaskbar.isSupported(java.awt.Taskbar.Feature.PROGRESS_VALUE) then
        Availability.Available
      else Availability.Unavailable("no Dock progress")
    catch case NonFatal(e) => Availability.Unavailable(String.valueOf(e.getMessage))

  override def supported: Boolean = true

  override def setProgress(windowTitle: String, state: TaskbarState, done: Long, total: Long): Unit =
    java.awt.Taskbar.getTaskbar.setProgressValue(Dock.percent(state, done, total))

object Dock:
  /** -1 hides the bar. */
  def percent(state: TaskbarState, done: Long, total: Long): Int = state match
    case TaskbarState.None          => -1
    case TaskbarState.Indeterminate => 0
    case _ => if total > 0 then math.max(0, math.min(100, (done * 100 / total).toInt)) else 0
