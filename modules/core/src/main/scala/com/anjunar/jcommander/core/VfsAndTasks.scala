package com.anjunar.jcommander.core

import java.io.IOException
import java.nio.file.*
import java.util.concurrent.{CompletableFuture, ExecutionException, Executors, TimeUnit, TimeoutException}
import scala.collection.mutable
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.{AppThread, VfsProvider, VfsSession}
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.Instance
import com.anjunar.scalaee.reflection.annotation.reflect

/** AppThread-dispatched bus for coarse VFS mutations (§6.5). */
@reflect
trait VfsChangeBus:
  def publish(event: VfsChanged): Unit
  def subscribe(listener: VfsChanged => Unit): AutoCloseable

@ApplicationScoped
class DefaultVfsChangeBus(appThread: AppThread) extends VfsChangeBus:
  private val listeners = mutable.ArrayBuffer.empty[VfsChanged => Unit]

  override def publish(event: VfsChanged): Unit =
    appThread.runOrEnqueue { () =>
      val snapshot = listeners.synchronized(listeners.toVector)
      snapshot.foreach(_(event))
    }

  override def subscribe(listener: VfsChanged => Unit): AutoCloseable =
    listeners.synchronized { listeners += listener }
    () => listeners.synchronized { listeners -= listener; () }

/** A session kept open for longer than one call (viewer, editor); closing releases it. */
trait SessionLease extends AutoCloseable:
  def session: VfsSession

/** Reference-counted VFS session manager sharing open sessions across tabs and tasks (§4.3). Sessions
  * that nobody uses are closed after an idle time, so an archive is indexed once while it is in use
  * and a remote connection lives as long as something needs it.
  */
@reflect
trait MountManager:
  def withSession[A](root: RootRef)(use: VfsSession => A)(using Cancel): A
  def lease(root: RootRef)(using Cancel): SessionLease = throw VfsException(VfsError.Unsupported("lease"))
  def provider(scheme: String): Option[VfsProvider] = None
  def providers: Seq[VfsProvider] = Nil
  def close(): Unit

@ApplicationScoped
class DefaultMountManager(providerBeans: Instance[VfsProvider]) extends MountManager:

  private final class MountedSession(val session: VfsSession):
    var refCount: Int   = 0
    var closed: Boolean = false
    var idleSince: Long = System.nanoTime()

  private val lock    = new AnyRef
  private val mounted = mutable.HashMap.empty[RootRef, MountedSession]

  /** Roots that a thread is opening. That takes place outside of the lock, since it can take long and may
    * ask the user for a password.
    */
  private val opening = mutable.HashMap.empty[RootRef, CompletableFuture[MountedSession]]

  private lazy val providerByScheme: Map[String, VfsProvider] =
    providerBeans.iterator.map(p => p.scheme -> p).toMap

  @volatile private var sweeper: Option[java.util.concurrent.ScheduledExecutorService] = None

  override def provider(scheme: String): Option[VfsProvider] = providerByScheme.get(scheme)
  override def providers: Seq[VfsProvider] = providerByScheme.values.toVector

  override def withSession[A](root: RootRef)(use: VfsSession => A)(using Cancel): A =
    summon[Cancel].check()
    val entry = acquire(root)
    try use(entry.session)
    finally release(root, entry)

  override def lease(root: RootRef)(using Cancel): SessionLease =
    summon[Cancel].check()
    val entry = acquire(root)
    new SessionLease:
      private val released = new java.util.concurrent.atomic.AtomicBoolean(false)
      override def session: VfsSession = entry.session
      override def close(): Unit = if released.compareAndSet(false, true) then release(root, entry)

  private def acquire(root: RootRef)(using Cancel): MountedSession =
    val next = lock.synchronized {
      mounted.get(root) match
        case Some(existing) if !existing.closed =>
          existing.refCount += 1
          Left(existing)
        case _ =>
          opening.get(root) match
            case Some(other) => Right(other -> false)
            case None =>
              val own = new CompletableFuture[MountedSession]
              opening.put(root, own)
              Right(own -> true)
    }
    next match
      case Left(existing)      => existing
      case Right((own, true))  => mount(root, own)
      case Right((other, _))   =>
        awaitOpened(other)
        acquire(root)

  private def mount(root: RootRef, own: CompletableFuture[MountedSession])(using cancel: Cancel): MountedSession =
    try
      val provider = providerByScheme.getOrElse(
        root.scheme,
        throw VfsException(VfsError.Unsupported(s"scheme '${root.scheme}'"))
      )
      val fresh = new MountedSession(provider.open(root))
      fresh.refCount = 1
      lock.synchronized {
        mounted.put(root, fresh)
        opening.remove(root)
        ensureSweeper()
      }
      own.complete(fresh)
      fresh
    catch
      case error: Throwable =>
        lock.synchronized(opening.remove(root))
        // Whoever waits shares the failure, unless it only concerns this caller.
        if cancel.isCancelled || !cancel.attended then own.complete(null) else own.completeExceptionally(error)
        throw error

  /** Waits until another thread has opened a root or given up. */
  private def awaitOpened(other: CompletableFuture[MountedSession])(using Cancel): Unit =
    var waiting = true
    while waiting do
      summon[Cancel].check()
      try
        other.get(100, TimeUnit.MILLISECONDS)
        waiting = false
      catch
        case _: TimeoutException   => ()
        case e: ExecutionException => throw e.getCause

  private def release(root: RootRef, entry: MountedSession): Unit =
    var toClose: Option[VfsSession] = None
    lock.synchronized {
      entry.refCount = math.max(0, entry.refCount - 1)
      if entry.refCount == 0 then entry.idleSince = System.nanoTime()
      if entry.closed && entry.refCount == 0 then
        if mounted.get(root).contains(entry) then mounted.remove(root)
        toClose = Some(entry.session)
    }
    toClose.foreach(closeQuietly)

  private def ensureSweeper(): Unit =
    if sweeper.isEmpty then
      val executor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable =>
        val thread = new Thread(runnable, "jcommander-mount-sweeper")
        thread.setDaemon(true)
        thread
      }
      executor.scheduleWithFixedDelay(() => sweepIdle(), 30, 30, java.util.concurrent.TimeUnit.SECONDS)
      sweeper = Some(executor)

  /** Closes sessions unused for [[DefaultMountManager.IdleNanos]]; local folders stay (they are free). */
  private[core] def sweepIdle(now: Long = System.nanoTime()): Unit =
    val idle = lock.synchronized {
      val expired = mounted.toVector.collect {
        case (root, entry) if entry.refCount == 0 && root != RootRef.Local && now - entry.idleSince >= DefaultMountManager.IdleNanos =>
          root -> entry
      }
      expired.foreach { (root, entry) =>
        entry.closed = true
        mounted.remove(root)
      }
      expired.map(_._2.session)
    }
    idle.foreach(closeQuietly)

  private def closeQuietly(session: VfsSession): Unit =
    try
      given Cancel = Cancel.Uncancelled
      session.sync()
    catch case NonFatal(_) => ()
    try session.close()
    catch case NonFatal(_) => ()

  override def close(): Unit =
    sweeper.foreach(_.shutdownNow())
    sweeper = None
    val sessions = lock.synchronized {
      val all = mounted.valuesIterator.filter(_.refCount == 0).map(_.session).toVector
      mounted.valuesIterator.foreach(_.closed = true)
      mounted.clear()
      all
    }
    sessions.foreach(closeQuietly)

object DefaultMountManager:
  val IdleNanos: Long = 120L * 1_000_000_000L

/** Application VFS facade translating technical failures into [[VfsError]] (§4.2, §12.4). */
@reflect
trait Vfs:
  def listBatches(location: Location)(onBatch: Seq[Entry] => Unit)(using Cancel): Unit
  def listAll(location: Location)(using Cancel): Vector[Entry]
  def stat(location: Location)(using Cancel): Entry
  def localPath(location: Location): Option[Path]

@ApplicationScoped
class DefaultVfs(mounts: MountManager) extends Vfs:

  override def listBatches(location: Location)(onBatch: Seq[Entry] => Unit)(using Cancel): Unit =
    translateErrors(location) {
      mounts.withSession(location.root) { session =>
        val iter = session.list(location.path)
        while iter.hasNext do
          summon[Cancel].check()
          val chunk = iter.next()
          if chunk.nonEmpty then onBatch(chunk)
      }
    }

  override def listAll(location: Location)(using Cancel): Vector[Entry] =
    val b = Vector.newBuilder[Entry]
    listBatches(location)(chunk => b ++= chunk)
    b.result()

  override def stat(location: Location)(using Cancel): Entry =
    translateErrors(location) {
      mounts.withSession(location.root)(_.stat(location.path))
    }

  override def localPath(location: Location): Option[Path] =
    given Cancel = Cancel.Uncancelled
    try mounts.withSession(location.root)(_.localPath(location.path))
    catch case NonFatal(_) => Location.toLocalPath(location)

  private def translateErrors[A](loc: Location)(body: => A): A =
    try body
    catch
      case e: VfsException              => throw e
      case _: NoSuchFileException       => throw VfsException(VfsError.NotFound(loc.displayString))
      case _: NotDirectoryException     => throw VfsException(VfsError.NotDirectory(loc.displayString))
      case _: AccessDeniedException     => throw VfsException(VfsError.AccessDenied(loc.displayString))
      case _: FileAlreadyExistsException => throw VfsException(VfsError.AlreadyExists(loc.displayString))
      case _: DirectoryNotEmptyException => throw VfsException(VfsError.DirectoryNotEmpty(loc.displayString))
      case _: InvalidPathException      => throw VfsException(VfsError.InvalidName(loc.displayString))
      case e: IOException =>
        throw VfsException(VfsError.IoFailure(Option(e.getMessage).getOrElse(e.getClass.getSimpleName)), e)

/** Cancellable virtual-thread task runner for short-lived view work (§6.1, §12.3).
  * Never invokes callbacks on `AppThread` after cancellation.
  */
@reflect
trait Tasks:
  def run[A](work: Cancel => A)(onComplete: Either[VfsError, A] => Unit): CancelToken
  def runReporting[P, A](work: (Cancel, P => Unit) => A)(
      onProgress: P => Unit,
      onComplete: Either[VfsError, A] => Unit
  ): CancelToken
  def close(): Unit

@ApplicationScoped
class VirtualThreadTasks(appThread: AppThread) extends Tasks:
  private val executor = Executors.newVirtualThreadPerTaskExecutor()

  override def run[A](work: Cancel => A)(onComplete: Either[VfsError, A] => Unit): CancelToken =
    runReporting[Nothing, A]((cancel, _) => work(cancel))(_ => (), onComplete)

  override def runReporting[P, A](work: (Cancel, P => Unit) => A)(
      onProgress: P => Unit,
      onComplete: Either[VfsError, A] => Unit
  ): CancelToken =
    val token = new CancelToken
    def deliver(action: => Unit): Unit =
      if !token.isCancelled then
        appThread.execute { () =>
          if !token.isCancelled then action
        }
    executor.execute { () =>
      if !token.isCancelled then
        val outcome: Either[VfsError, A] =
          try Right(work(token, progress => deliver(onProgress(progress))))
          catch
            case e: VfsException => Left(e.error)
            case _: InterruptedException => Left(VfsError.Cancelled)
            case NonFatal(t) =>
              Left(VfsError.IoFailure(Option(t.getMessage).getOrElse(t.getClass.getSimpleName)))
        deliver(onComplete(outcome))
    }
    token

  override def close(): Unit =
    executor.shutdownNow()
