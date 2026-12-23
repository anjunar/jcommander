package com.anjunar.jcommander.spi

import java.nio.ByteBuffer
import java.nio.file.Path

import com.anjunar.jcommander.domain.{Cancel, Entry, RootRef, VfsError, VfsException, VfsPath}
import com.anjunar.scalaee.reflection.annotation.reflect

enum VfsCapability:
  case Write, Rename, RandomAccess, Watch, LocalPath

enum WriteMode:
  case CreateNew, Overwrite, Append

trait ReadChannel extends AutoCloseable:
  /** Reads up to `dst.remaining()` bytes; returns `-1` on EOF. */
  def read(dst: ByteBuffer)(using Cancel): Int

  def readAllBytes(maxBytes: Int)(using Cancel): Array[Byte] =
    val out = new java.io.ByteArrayOutputStream()
    val buf = ByteBuffer.allocate(8192)
    var total = 0
    var eof   = false
    while !eof && total < maxBytes do
      summon[Cancel].check()
      buf.clear()
      val allowed = math.min(buf.capacity(), maxBytes - total)
      buf.limit(allowed)
      val n = read(buf)
      if n < 0 then eof = true
      else if n > 0 then
        out.write(buf.array(), 0, n)
        total += n
    out.toByteArray

trait WriteChannel extends AutoCloseable:
  def write(src: ByteBuffer)(using Cancel): Int

  def writeAll(bytes: Array[Byte])(using Cancel): Unit =
    val buf = ByteBuffer.wrap(bytes)
    while buf.hasRemaining do
      summon[Cancel].check()
      write(buf)

/** Positioned read access for viewers and the editor (§4.5). Thread-safe for concurrent reads. */
trait RandomReadChannel extends AutoCloseable:
  def size: Long

  /** Reads up to `dst.remaining()` bytes starting at `position`; returns `-1` at or past EOF. */
  def read(position: Long, dst: ByteBuffer)(using Cancel): Int

/** Blocking, UI-free, cancellable file-system provider SPI (§4.2). */
@reflect
trait VfsProvider:
  def scheme: String
  def open(root: RootRef)(using Cancel): VfsSession

  /** Container providers (archives, §4.4): whether a file with this name and these first bytes
    * (up to 512) can be entered as a folder. `entry.open` then navigates to
    * `Location(RootRef.Archive(file), VfsPath.Root)`.
    */
  def detectsContainer(name: String, head: Array[Byte]): Boolean = false

trait VfsSession extends AutoCloseable:
  def capabilities: Set[VfsCapability]

  /** Positioned reads when the provider offers [[VfsCapability.RandomAccess]]; otherwise `None` and
    * the core falls back to a temporary local copy (§4.5).
    */
  def openRandom(path: VfsPath)(using Cancel): Option[RandomReadChannel] = None

  /** Start folder of the session (remote home directory); `None` means the root. */
  def home(using Cancel): Option[VfsPath] = None

  /** Makes buffered changes durable (archives rewrite their container here). Engines call it when
    * a job that wrote into this session ends.
    */
  def sync()(using Cancel): Unit = ()

  /** Streams directory contents in batches so huge folders render their first batch immediately (§4.2). */
  def list(dir: VfsPath)(using Cancel): Iterator[Seq[Entry]]

  def stat(path: VfsPath)(using Cancel): Entry

  def read(path: VfsPath)(using Cancel): ReadChannel

  def write(path: VfsPath, mode: WriteMode)(using Cancel): WriteChannel

  def createDirectory(path: VfsPath)(using Cancel): Unit

  def rename(from: VfsPath, to: VfsPath)(using Cancel): Unit

  def delete(path: VfsPath)(using Cancel): Unit

  def localPath(path: VfsPath): Option[Path]

  def operationPath(path: VfsPath)(using Cancel): VfsPath = path

  def operationEntry(path: VfsPath)(using Cancel): Entry = stat(path)

  /** The entries of a folder as `operationEntry` describes them, for scanning whole trees: a provider answers
    * from the listing instead of looking at every entry again.
    */
  def operationEntries(dir: VfsPath)(using Cancel): Vector[Entry] = list(dir).flatten.toVector

  def readForCopy(path: VfsPath)(using Cancel): ReadChannel = read(path)

  def preserveCopyMetadata(path: VfsPath, source: Entry)(using Cancel): Unit = ()

  def commitCopy(from: VfsPath, to: VfsPath, replace: Boolean)(using Cancel): Unit =
    if replace then throw VfsException(VfsError.Unsupported("replace"))
    rename(from, to)

  def tryMove(from: VfsPath, to: VfsPath)(using Cancel): Boolean =
    if !capabilities.contains(VfsCapability.Rename) then false
    else
      rename(from, to)
      true

  def createLink(path: VfsPath, target: String)(using Cancel): Unit =
    throw VfsException(VfsError.Unsupported("copy link"))
