package com.anjunar.jcommander.platform.windows

import java.io.{IOException, InputStream, InterruptedIOException, OutputStream}
import java.lang.foreign.{Arena, MemorySegment}
import java.lang.foreign.ValueLayout.{JAVA_BYTE, JAVA_INT}
import java.util.Objects
import java.util.concurrent.{CompletableFuture, ExecutionException, Executor}
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import scala.util.Using

import com.anjunar.jcommander.spi.Pty

/** A shell on a ConPTY pseudo console (`jcn_pty_*`). Output and input are UTF-8 with VT sequences.
  *
  * Downcalls that wait (read, write, close) run on platform threads (§5.5): a virtual thread hands
  * them to `offload` and parks instead of pinning its carrier. Each native call holds the read
  * lock; `close` kills the tree, then takes the write lock so the handle is freed only when no
  * call is in flight (reads return within [[pollMillis]]).
  */
private[windows] final class WindowsPty(bindings: WindowsBindings, handle: MemorySegment, offload: Executor) extends Pty:
  import WindowsFunction.*

  private val pollMillis = 200
  private val lock = new ReentrantReadWriteLock()
  private val closed = new AtomicBoolean(false)
  private val arena = Arena.ofShared()
  private val readBuffer = arena.allocate(16384)
  private val readCount = arena.allocate(JAVA_INT)
  @volatile private var finished: Option[Int] = None

  override val output: InputStream = new InputStream:
    private val single = new Array[Byte](1)

    override def read(): Int =
      if read(single, 0, 1) == -1 then -1 else single(0) & 0xff

    override def read(bytes: Array[Byte], offset: Int, length: Int): Int =
      Objects.checkFromIndexSize(offset, length, bytes.length)
      if length == 0 then 0 else onPlatformThread(readSome(bytes, offset, length))

    override def close(): Unit = WindowsPty.this.close()

  override val input: OutputStream = new OutputStream:
    override def write(value: Int): Unit = write(Array(value.toByte), 0, 1)

    override def write(bytes: Array[Byte], offset: Int, length: Int): Unit =
      Objects.checkFromIndexSize(offset, length, bytes.length)
      if length > 0 then onPlatformThread(writeAll(bytes, offset, length))

    override def close(): Unit = WindowsPty.this.close()

  override def interactive: Boolean = true

  override def resize(columns: Int, rows: Int): Unit =
    whileOpen(()) {
      bindings.invoke(PtyResize, handle, Int.box(columns.max(1)), Int.box(rows.max(1)))
      ()
    }

  override def isAlive: Boolean = exitCode.isEmpty && !closed.get()

  override def exitCode: Option[Int] =
    finished.orElse(whileOpen(finished)(queryExit()))

  override def close(): Unit =
    if closed.compareAndSet(false, true) then
      bindings.invokeVoid(PtyKill, handle) // wakes blocked readers
      onPlatformThread {
        val exclusive = lock.writeLock()
        exclusive.lock()
        try
          if finished.isEmpty then finished = queryExit()
          bindings.invokeVoid(PtyClose, handle)
          arena.close()
        finally exclusive.unlock()
      }

  private def readSome(bytes: Array[Byte], offset: Int, length: Int): Int = output.synchronized {
    var result = 0
    while result == 0 do
      if Thread.interrupted() then throw new InterruptedIOException("Terminal read interrupted")
      result = whileOpen(-1) {
        val wanted = length.min(readBuffer.byteSize().toInt)
        bindings.invoke(PtyRead, handle, readBuffer, Int.box(wanted), Int.box(pollMillis), readCount) match
          case 0 =>
            val count = readCount.get(JAVA_INT, 0)
            if count > 0 then MemorySegment.copy(readBuffer, JAVA_BYTE, 0L, bytes, offset, count)
            count
          case 38 => -1 // ERROR_HANDLE_EOF: the shell has ended
          case status => throw new IOException(s"ConPTY read failed (Win32 $status)")
      }
    result
  }

  private def writeAll(bytes: Array[Byte], offset: Int, length: Int): Unit =
    val status = whileOpen(-1) {
      Using.resource(Arena.ofConfined()) { local =>
        val data = local.allocate(length.toLong)
        MemorySegment.copy(bytes, offset, data, JAVA_BYTE, 0L, length)
        bindings.invoke(PtyWrite, handle, data, Int.box(length))
      }
    }
    if status == -1 then throw new IOException("Terminal closed")
    if status != 0 then throw new IOException(s"ConPTY write failed (Win32 $status)")

  private def queryExit(): Option[Int] = Using.resource(Arena.ofConfined()) { local =>
    val alive = local.allocate(JAVA_INT)
    val code = local.allocate(JAVA_INT)
    val status = bindings.invoke(PtyStatus, handle, alive, code)
    Option.when(status == 0 && alive.get(JAVA_INT, 0) == 0)(code.get(JAVA_INT, 0)).map { exit =>
      finished = Some(exit)
      exit
    }
  }

  private def whileOpen[A](whenClosed: A)(call: => A): A =
    val shared = lock.readLock()
    shared.lock()
    try if closed.get() then whenClosed else call
    finally shared.unlock()

  private def onPlatformThread[A](call: => A): A =
    if !Thread.currentThread().isVirtual then call
    else
      val pending = CompletableFuture.supplyAsync(() => call, offload)
      try pending.get()
      catch
        case _: InterruptedException =>
          Thread.currentThread().interrupt()
          throw new InterruptedIOException("Terminal call interrupted")
        case failed: ExecutionException => throw failed.getCause
