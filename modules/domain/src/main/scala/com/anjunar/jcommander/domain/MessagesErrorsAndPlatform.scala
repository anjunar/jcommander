package com.anjunar.jcommander.domain

import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.mutable

/** UI-neutral translatable message key + named arguments (§12.5). */
final case class Message(key: String, args: Seq[(String, Any)] = Nil)

object Message:
  def of(key: String, args: (String, Any)*): Message = Message(key, args.toVector)

/** Domain error ADT (§12.4) decoupling core and presentation from adapter exceptions. */
enum VfsError:
  case NotFound(target: String)
  case AccessDenied(target: String)
  case AlreadyExists(target: String)
  case NotDirectory(target: String)
  case DirectoryNotEmpty(target: String)
  case NoSpace(target: String)
  case InUse(target: String)
  case InvalidName(name: String)
  case SameFile(target: String)
  case WithinSource(target: String)
  case ConnectionLost(detail: String)
  case AuthFailed(detail: String)
  case Unsupported(operation: String)
  case Cancelled
  case IoFailure(detail: String)

  def toMessage: Message = this match
    case NotFound(p)          => Message.of("error.notFound", "path" -> p)
    case AccessDenied(p)      => Message.of("error.accessDenied", "path" -> p)
    case AlreadyExists(p)     => Message.of("error.alreadyExists", "path" -> p)
    case NotDirectory(p)      => Message.of("error.notDirectory", "path" -> p)
    case DirectoryNotEmpty(p) => Message.of("error.notEmpty", "path" -> p)
    case NoSpace(p)           => Message.of("error.noSpace", "path" -> p)
    case InUse(p)             => Message.of("error.inUse", "path" -> p)
    case InvalidName(n)       => Message.of("error.invalidName", "name" -> n)
    case SameFile(p)          => Message.of("error.sameFile", "path" -> p)
    case WithinSource(p)      => Message.of("error.withinSource", "path" -> p)
    case ConnectionLost(d)    => Message.of("error.connectionLost", "detail" -> d)
    case AuthFailed(d)        => Message.of("error.authFailed", "detail" -> d)
    case Unsupported(op)      => Message.of("error.unsupported", "operation" -> op)
    case Cancelled            => Message.of("error.cancelled")
    case IoFailure(d)         => Message.of("error.io", "detail" -> d)

final class VfsException(val error: VfsError, cause: Throwable | Null = null)
    extends RuntimeException(error.toString, cause)

/** Cooperative cancellation token carried by every blocking VFS call and background task (§1, §4.2). */
trait Cancel:
  def isCancelled: Boolean

  /** Whether the user started this work and expects questions, such as one for a password. */
  def attended: Boolean = true

  final def check(): Unit =
    if isCancelled then throw VfsException(VfsError.Cancelled)

object Cancel:
  /** `cancel` for work that happens along the way, like a preview, and must not ask anything. */
  def unattended(cancel: Cancel): Cancel = new Cancel:
    override def isCancelled: Boolean = cancel.isCancelled
    override def attended: Boolean    = false

  val Uncancelled: Cancel = new Cancel:
    override def isCancelled: Boolean = false

final class CancelToken extends Cancel:
  private val flag      = new AtomicBoolean(false)
  private val callbacks = mutable.ArrayBuffer.empty[() => Unit]

  override def isCancelled: Boolean = flag.get()

  def cancel(): Unit =
    if flag.compareAndSet(false, true) then
      val snapshot = callbacks.synchronized {
        val copy = callbacks.toVector
        callbacks.clear()
        copy
      }
      snapshot.foreach { cb =>
        try cb()
        catch case _: Throwable => ()
      }

  def onCancel(cb: () => Unit): AutoCloseable =
    if flag.get() then
      cb()
      () => ()
    else
      var immediate = false
      callbacks.synchronized {
        if flag.get() then immediate = true
        else callbacks += cb
      }
      if immediate then
        cb()
        () => ()
      else () => callbacks.synchronized { callbacks -= cb; () }

/** Platform backend selection mode (§5.1). */
enum PlatformMode:
  case Auto, Portable, Strict

  def id: String = this match
    case Auto     => "auto"
    case Portable => "portable"
    case Strict   => "strict"

  def allows(isNative: Boolean): Boolean = this match
    case Portable => !isNative
    case Auto     => true
    case Strict   => true

object PlatformMode:
  def fromId(id: String): PlatformMode = id.toLowerCase(Locale.ROOT) match
    case "portable" => Portable
    case "strict"   => Strict
    case _          => Auto

enum VolumeKind:
  case Home, Fixed, Removable, Network, Optical, Other

/** VFS change notification payload (§6.5). */
enum ChangeKind:
  case Created, Modified, Deleted, Refreshed

final case class VfsChanged(location: Location, kind: ChangeKind)
