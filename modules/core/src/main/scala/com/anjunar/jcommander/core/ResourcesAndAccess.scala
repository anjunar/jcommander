package com.anjunar.jcommander.core

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.util.Locale
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicReference
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.state.StateStore
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.reflection.annotation.reflect

/** Configuration next to `config.json`; temporary copies in the user's cache directory (§9.2, §12.6). */
@ApplicationScoped
class DefaultAppDirectories(stateStore: StateStore) extends AppDirectories:
  override def configDirectory: Path =
    val dir = Option(stateStore.configPath.toAbsolutePath.getParent).getOrElse(Paths.get("."))
    Files.createDirectories(dir)
    dir

  override def cacheDirectory: Path =
    val dir = DefaultAppDirectories.cacheRoot().resolve("tmp")
    Files.createDirectories(dir)
    dir

object DefaultAppDirectories:
  def cacheRoot(): Path =
    val os   = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
    val home = Paths.get(System.getProperty("user.home", "."))
    if os.startsWith("windows") then
      Option(System.getenv("LOCALAPPDATA")).filter(_.nonEmpty).map(Paths.get(_))
        .getOrElse(home.resolve("AppData").resolve("Local")).resolve("JCommander").resolve("Cache")
    else if os.startsWith("mac") then home.resolve("Library").resolve("Caches").resolve("JCommander")
    else
      Option(System.getenv("XDG_CACHE_HOME")).filter(_.nonEmpty).map(Paths.get(_))
        .getOrElse(home.resolve(".cache")).resolve("jcommander")

/** Copies a location into the cache directory when it has no local path (§4.5). */
@ApplicationScoped
class DefaultContainerAccess(mounts: MountManager, directories: AppDirectories) extends ContainerAccess:
  override def stat(location: Location)(using Cancel): Entry =
    mounts.withSession(location.root)(_.stat(location.path))

  override def openLocal(location: Location)(using Cancel): LocalFile =
    mounts.withSession(location.root) { session =>
      session.localPath(location.path).filter(Files.isRegularFile(_)) match
        case Some(local) => new LocalFile(local, temporary = false, () => ())
        case None        => LocalCopies.copy(session, location, directories.cacheDirectory)
    }

object LocalCopies:
  /** Streams one file of a session into a fresh temporary file. */
  def copy(session: VfsSession, location: Location, cache: Path, onBytes: Long => Unit = _ => ())(using Cancel): LocalFile =
    val suffix = location.name.lastIndexOf('.') match
      case i if i > 0 => location.name.substring(i).take(16)
      case _          => ".tmp"
    val target = Files.createTempFile(cache, "jc-", suffix)
    try
      val in  = session.read(location.path)
      val out = FileChannel.open(target, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
      try
        val buffer = ByteBuffer.allocate(64 * 1024)
        var total  = 0L
        var eof    = false
        while !eof do
          summon[Cancel].check()
          buffer.clear()
          val n = in.read(buffer)
          if n < 0 then eof = true
          else if n > 0 then
            buffer.flip()
            while buffer.hasRemaining do out.write(buffer)
            total += n
            onBytes(total)
      finally
        try in.close() finally out.close()
      new LocalFile(target, temporary = true, () => Files.deleteIfExists(target))
    catch
      case NonFatal(e) =>
        Files.deleteIfExists(target)
        throw e

/** Remote profiles from the state tree, read on the App thread and published as a snapshot so
  * provider threads never touch the property graph (§3 rules, §12.3).
  */
@reflect
trait RemoteProfileDirectory extends RemoteProfiles:
  def refresh(): Unit

@ApplicationScoped
class StateRemoteProfiles(stateStore: StateStore, appThread: AppThread) extends RemoteProfileDirectory:
  private val snapshot = new AtomicReference[Map[String, RemoteEndpoint]](Map.empty)
  @volatile private var subscribed = false

  override def refresh(): Unit =
    appThread.runOrEnqueue { () =>
      val profiles = stateStore.state.remotes.snapshot.map { p =>
        p.id -> RemoteEndpoint(
          p.id,
          p.host,
          p.port,
          p.user,
          RemoteAuth.fromId(p.auth),
          Option(p.keyFile).filter(_.nonEmpty),
          Option(p.directory).filter(_.nonEmpty),
          protocol = RemoteCommands.protocolOf(p),
          tls = p.tls,
          region = Option(p.region).map(_.trim).filter(_.nonEmpty)
        )
      }.toMap
      snapshot.set(profiles)
      if !subscribed then
        subscribed = true
        stateStore.state.remotes.onChange(_ => refresh())
    }

  override def find(id: String): Option[RemoteEndpoint] =
    if !subscribed then
      if appThread.isAppThread then refresh()
      else
        // The first lookup usually comes from the thread that connects: the profiles are read on the
        // App thread once, and from then on every change refreshes the snapshot.
        val read = new CountDownLatch(1)
        appThread.execute(() => try refresh() finally read.countDown())
        read.await(10, TimeUnit.SECONDS)
    snapshot.get.get(id)
