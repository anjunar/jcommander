package com.anjunar.jcommander.core

import java.io.IOException
import java.nio.file.*
import java.util.concurrent.Executors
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

/** Reference-counted VFS session manager sharing open sessions across tabs and tasks (§4.3). */
@reflect
trait MountManager:
  def withSession[A](root: RootRef)(use: VfsSession => A)(using Cancel): A
  def close(): Unit

@ApplicationScoped
class DefaultMountManager(providers: Instance[VfsProvider]) extends MountManager:

  private final class MountedSession(val session: VfsSession):
    var refCount: Int  = 0
    var closed: Boolean = false

  private val lock    = new AnyRef
  private val mounted = mutable.HashMap.empty[RootRef, MountedSession]

  private lazy val providerByScheme: Map[String, VfsProvider] =
    providers.iterator.map(p => p.scheme -> p).toMap

  override def withSession[A](root: RootRef)(use: VfsSession => A)(using Cancel): A =
    summon[Cancel].check()
    val entry = acquire(root)
    try use(entry.session)
    finally release(root, entry)

  private def acquire(root: RootRef)(using Cancel): MountedSession =
    lock.synchronized {
      mounted.get(root) match
        case Some(existing) if !existing.closed =>
          existing.refCount += 1
          existing
        case _ =>
          val provider = providerByScheme.getOrElse(
            root.scheme,
            throw VfsException(VfsError.Unsupported(s"scheme '${root.scheme}'"))
          )
          val session = provider.open(root)
          val fresh   = new MountedSession(session)
          fresh.refCount = 1
          mounted.put(root, fresh)
          fresh
    }

  private def release(root: RootRef, entry: MountedSession): Unit =
    var toClose: Option[VfsSession] = None
    lock.synchronized {
      entry.refCount = math.max(0, entry.refCount - 1)
      // Keep local/remote session cached until MountManager.close() unless already marked closed
      if entry.closed && entry.refCount == 0 then
        mounted.remove(root)
        toClose = Some(entry.session)
    }
    toClose.foreach { s =>
      try s.close()
      catch case NonFatal(_) => ()
    }

  override def close(): Unit =
    val sessions = lock.synchronized {
      val all = mounted.valuesIterator.map(_.session).toVector
      mounted.valuesIterator.foreach(_.closed = true)
      mounted.clear()
      all
    }
    sessions.foreach { s =>
      try s.close()
      catch case NonFatal(_) => ()
    }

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
