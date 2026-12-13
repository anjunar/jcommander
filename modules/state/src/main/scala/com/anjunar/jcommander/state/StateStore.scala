package com.anjunar.jcommander.state

import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.channels.{FileChannel, FileLock, OverlappingFileLockException}
import java.nio.file.{AtomicMoveNotSupportedException, Files, Path, Paths, StandardCopyOption, StandardOpenOption}
import java.util.Locale
import java.util.concurrent.{Executors, ScheduledFuture, TimeUnit}
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.{Location, Message, PlatformMode}
import com.anjunar.jcommander.spi.AppThread
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.reflection.annotation.reflect

/** Immutable command-line / startup configuration snapshot (§12.7). */
final case class StartupConfig(
    configFileOverride: Option[Path] = None,
    forcePortable: Boolean = false,
    initialLocations: Seq[Location] = Nil
):
  def configPath: Path = configFileOverride.getOrElse(StartupConfig.defaultConfigPath())

object StartupConfig:
  def readConfig(path: Path): Either[IOException, Option[String]] =
    try Right(Some(Files.readString(path, UTF_8)))
    catch
      case _: java.nio.file.NoSuchFileException => Right(None)
      case error: IOException                   => Left(error)

  @volatile private var currentValue: StartupConfig = StartupConfig()

  def current: StartupConfig = currentValue

  def install(config: StartupConfig): Unit =
    currentValue = config

  def parseArgs(args: Seq[String]): StartupConfig =
    var configOverride = Option.empty[Path]
    var portable       = false
    val locations      = Vector.newBuilder[Location]
    var i              = 0
    while i < args.length do
      args(i) match
        case "--portable" =>
          portable = true
          i += 1
        case "--config" if i + 1 < args.length =>
          configOverride = Some(Paths.get(args(i + 1)).toAbsolutePath.normalize())
          i += 2
        case raw if !raw.startsWith("--") =>
          val loc =
            if raw.contains("://") || raw.startsWith("archive:") then
              Location.parseUri(raw).getOrElse(Location.fromLocalPath(Paths.get(raw)))
            else
              Location.fromLocalPath(Paths.get(raw))
          locations += loc
          i += 1
        case _ =>
          i += 1
    StartupConfig(configOverride, portable, locations.result())

  def defaultConfigPath(): Path =
    val os   = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
    val home = Paths.get(System.getProperty("user.home", ".")).toAbsolutePath.normalize()
    if os.startsWith("windows") then
      val appData = Option(System.getenv("APPDATA"))
        .filter(_.nonEmpty)
        .map(Paths.get(_))
        .getOrElse(home.resolve("AppData").resolve("Roaming"))
      appData.resolve("JCommander").resolve("config.json")
    else if os.startsWith("mac") || os.startsWith("darwin") then
      home.resolve("Library").resolve("Application Support").resolve("JCommander").resolve("config.json")
    else
      val xdg = Option(System.getenv("XDG_CONFIG_HOME"))
        .filter(_.nonEmpty)
        .map(Paths.get(_))
        .getOrElse(home.resolve(".config"))
      xdg.resolve("jcommander").resolve("config.json")

/** Ownership of the session file among several running instances (§17 Nr. 6): the first instance
  * holds an exclusive lock on `config.json.lock` and is the only one that writes the session.
  * Later instances read the same session and leave it alone. The operating system frees the lock
  * when the process ends, even after a crash.
  */
final class SessionLock private (channel: FileChannel, lock: FileLock) extends AutoCloseable:
  override def close(): Unit =
    try lock.release()
    finally channel.close()

object SessionLock:
  /** The lock file next to `config`. */
  def fileOf(config: Path): Path = config.resolveSibling(config.getFileName.toString + ".lock")

  /** `Right(Some(lock))` for the owner, `Right(None)` when another instance owns the session,
    * `Left` when no lock can be taken at all (read-only folder): then the store behaves as before.
    */
  def acquire(config: Path): Either[IOException, Option[SessionLock]] =
    try
      Option(config.getParent).foreach(Files.createDirectories(_))
      val channel = FileChannel.open(fileOf(config), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
      val lock =
        try channel.tryLock()
        catch case _: OverlappingFileLockException => null
      if lock == null then
        channel.close()
        Right(None)
      else Right(Some(new SessionLock(channel, lock)))
    catch case error: IOException => Left(error)

/** Manages the single [[AppState]] tree, loading/merging `config.json`, isolating corrupt files,
  * and writing atomically with `.bak` rotation and debounced auto-save (§9.2, §12.7).
  */
@reflect
trait StateStore:
  def state: AppState
  def configPath: Path
  def effectivePlatformMode: PlatformMode
  def backendOverrides: Map[String, String]
  def startupWarning: Option[Message]
  def initializeOnAppThread(): Unit
  def initializeFrom(config: Either[IOException, Option[String]]): Unit
  def scheduleSave(): Unit
  def saveNow(): Unit
  def queueFinalSave(): Unit
  def close(): Unit

@ApplicationScoped
class DefaultStateStore(
    codec: StateCodec,
    appThread: AppThread
) extends StateStore:

  private val appState = new AppState
  private val ioPool   = Executors.newSingleThreadScheduledExecutor { r =>
    val t = new Thread(r, "jcommander-state-io")
    t.setDaemon(true)
    t
  }

  private val writeLock                                   = new AnyRef
  private val scheduleLock                                = new AnyRef
  private val logger                                      = System.getLogger(getClass.getName)
  @volatile private var initialized                       = false
  @volatile private var modeSnapshot: PlatformMode        = PlatformMode.Auto
  @volatile private var overridesSnapshot: Map[String, String] = Map.empty
  @volatile private var warningMsg: Option[Message]       = None
  @volatile private var pendingDebounce: ScheduledFuture[?] | Null = null
  @volatile private var finishing = false
  @volatile private var sessionLock: Option[SessionLock] = None
  private var maySave = true

  override def state: AppState = appState

  override def configPath: Path = StartupConfig.current.configPath

  override def effectivePlatformMode: PlatformMode = modeSnapshot

  override def backendOverrides: Map[String, String] = overridesSnapshot

  override def startupWarning: Option[Message] = warningMsg

  override def initializeOnAppThread(): Unit =
    initializeFrom(StartupConfig.readConfig(configPath))

  override def initializeFrom(config: Either[IOException, Option[String]]): Unit =
    require(appThread.isAppThread, "StateStore.initializeOnAppThread must run on AppThread")
    if !initialized then
      config match
        case Right(Some(raw)) =>
          try codec.merge(raw, appState)
          catch
            case NonFatal(_) =>
              val file = configPath
              val aside = file.resolveSibling(file.getFileName.toString + ".corrupt")
              try
                Files.move(file, aside, StandardCopyOption.REPLACE_EXISTING)
                warningMsg = Some(Message.of("state.corruptConfig", "path" -> aside.toString))
              catch case error: IOException => reportReadFailure(error)
        case Right(None) => ()
        case Left(error) => reportReadFailure(error)

      val startup = StartupConfig.current
      modeSnapshot =
        if startup.forcePortable then PlatformMode.Portable
        else PlatformMode.fromId(appState.settings.get.platform.get.mode.get)
      overridesSnapshot = appState.settings.get.platform.get.backends.snapshot.toMap
      SessionLock.acquire(configPath) match
        case Right(Some(lock)) => sessionLock = Some(lock)
        case Right(None) =>
          maySave = false
          if warningMsg.isEmpty then warningMsg = Some(Message.of("state.secondInstance"))
        case Left(_) => () // No lock possible: saving reports its own errors as before.
      initialized = true

  private def reportReadFailure(error: IOException): Unit =
    maySave = false
    warningMsg = Some(Message.of("error.io", "detail" -> error.toString))

  override def scheduleSave(): Unit =
    val _ = scheduleLock.synchronized {
      if initialized && maySave && !finishing && !ioPool.isShutdown then
        if pendingDebounce != null then pendingDebounce.cancel(false)
        pendingDebounce = ioPool.schedule(
          new Runnable:
            override def run(): Unit =
              appThread.runOrEnqueue { () =>
                if !finishing && !ioPool.isShutdown then
                  val snapshot = codec.write(appState)
                  scheduleLock.synchronized {
                    if !finishing && !ioPool.isShutdown then enqueueSnapshot(snapshot)
                  }
              }
          ,
          450L,
          TimeUnit.MILLISECONDS
        )
    }

  override def queueFinalSave(): Unit =
    require(appThread.isAppThread, "StateStore.queueFinalSave must run on AppThread")
    val snapshot = Option.when(initialized && maySave && !finishing)(codec.write(appState))
    scheduleLock.synchronized {
      finishing = true
      if pendingDebounce != null then pendingDebounce.cancel(false)
      if !ioPool.isShutdown then snapshot.foreach(enqueueSnapshot)
    }

  private def enqueueSnapshot(snapshot: String): Unit =
    val target = configPath
    ioPool.execute { () =>
      try writeAtomically(target, snapshot)
      catch case NonFatal(error) => logger.log(System.Logger.Level.ERROR, s"Could not save $target", error)
    }

  override def saveNow(): Unit =
    if initialized && maySave then
      val snapshotJson =
        if appThread.isAppThread then codec.write(appState)
        else
          var captured = ""
          val latch    = new java.util.concurrent.CountDownLatch(1)
          appThread.runOrEnqueue { () =>
            try captured = codec.write(appState)
            finally latch.countDown()
          }
          latch.await(5L, TimeUnit.SECONDS)
          captured
      if snapshotJson.nonEmpty then writeAtomically(configPath, snapshotJson)

  private def writeAtomically(target: Path, content: String): Unit =
    writeLock.synchronized {
      val parent = target.getParent
      if parent != null then Files.createDirectories(parent)
      val tmp = target.resolveSibling(target.getFileName.toString + ".tmp")
      val bak = target.resolveSibling(target.getFileName.toString + ".bak")
      Files.writeString(tmp, content, UTF_8)
      if Files.isRegularFile(target) then
        try Files.copy(target, bak, StandardCopyOption.REPLACE_EXISTING)
        catch case _: Throwable => ()
      try Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      catch
        case _: AtomicMoveNotSupportedException =>
          Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
    }

  override def close(): Unit =
    scheduleLock.synchronized {
      if pendingDebounce != null then
        pendingDebounce.cancel(false)
        pendingDebounce = null
      ioPool.shutdown()
    }
    if !appThread.isAppThread then
      ioPool.awaitTermination(5L, TimeUnit.SECONDS)
    // A final save still running is an atomic rename: releasing now cannot tear the file.
    releaseSession()

  private def releaseSession(): Unit =
    sessionLock.foreach { lock =>
      try lock.close()
      catch case NonFatal(_) => ()
    }
    sessionLock = None
