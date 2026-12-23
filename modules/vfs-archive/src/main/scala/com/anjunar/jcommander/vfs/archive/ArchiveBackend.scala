package com.anjunar.jcommander.vfs.archive

import java.io.InputStream
import java.nio.charset.StandardCharsets.US_ASCII
import java.nio.file.Path
import java.time.Instant
import java.util.Locale

import com.anjunar.jcommander.domain.{Cancel, EntryKind, VfsError, VfsException}
import com.anjunar.jcommander.spi.RandomReadChannel
import com.anjunar.scalaee.reflection.annotation.reflect

/** One archive format behind the `archive` provider (§4.4). Several beans are injected as
  * `Instance[ArchiveBackend]`; among those whose [[accepts]] is true the one with the highest
  * [[priority]] opens the container.
  *
  * Backends only report raw entry names. Normalization, the Zip-Slip check and implied directories
  * are the provider's job (§12.6).
  */
@reflect
trait ArchiveBackend:
  /** Stable identifier, e.g. `zip`. */
  def id: String

  /** Higher wins when several backends accept the same container. */
  def priority: Int

  /** Lower-case name suffixes without the leading dot, e.g. `zip`, `tar.gz`. */
  def extensions: Seq[String]

  /** Detection for `detectsContainer`: a known extension confirmed by the magic bytes in `head`
    * (up to 512 bytes), or an unambiguous signature alone. An empty `head` (unknown content) is
    * accepted on the extension alone.
    */
  def accepts(name: String, head: Array[Byte]): Boolean

  /** Whether `head` carries this format's signature, regardless of the name. Used as a lenient
    * fallback when a container is opened that no backend accepts by name (typed URI).
    */
  def matchesSignature(head: Array[Byte]): Boolean

  /** Opens the archive at `file`; the handle stays open for the session's lifetime. */
  def open(file: Path)(using Cancel): ArchiveHandle

  /** Like the other `open`, for formats that can be decrypted: `passwords` are for the archive and, as
    * long as the handle is open, for its entries.
    */
  def open(file: Path, passwords: ArchivePasswords)(using Cancel): ArchiveHandle = open(file)

/** The passwords of one archive: those that opened it before, and those the user enters. */
trait ArchivePasswords:
  /** Runs `attempt` with passwords until one is right (`Some`).
    *
    * @param entry the entry that needs it, or nothing if it is the archive itself
    * @throws VfsException if the user cancels or keeps entering wrong ones, or if nobody can be asked
    */
  def unlock[A](entry: Option[String])(attempt: String => Option[A])(using Cancel): A

object ArchivePasswords:
  /** Knows none and asks nobody. */
  val None: ArchivePasswords = new ArchivePasswords:
    override def unlock[A](entry: Option[String])(attempt: String => Option[A])(using Cancel): A = throw missing(entry)

  def missing(entry: Option[String]): VfsException =
    VfsException(VfsError.Unsupported(entry.fold("password of the archive")(name => s"password of $name")))

/** An opened archive. `items` is read once per session to build the index; `open` and
  * `openRandom` may be called concurrently from several threads.
  */
trait ArchiveHandle extends AutoCloseable:
  /** Raw entries in archive order; `ArchiveItem.id` identifies them for `open`. */
  def items(using Cancel): Iterator[ArchiveItem]

  /** Streams the content of a file item. */
  def open(item: ArchiveItem)(using Cancel): InputStream

  /** Positioned reads where cheap (stored entries, ISO, plain tar); `None` otherwise. */
  def openRandom(item: ArchiveItem)(using Cancel): Option[RandomReadChannel] = None

  /** Whether some entries of this format can be read with `openRandom`. */
  def randomAccess: Boolean = false

  /** Whether `open` can read encrypted entries, given a password. */
  def decrypts: Boolean = false

  /** Whether [[rewrite]] is implemented for this archive. */
  def canWrite: Boolean = false

  /** Writes a complete new archive with the planned entries to `target` (a fresh file next to
    * the container). `Original` contents are copied from this handle.
    */
  def rewrite(target: Path, plan: Seq[PlannedEntry])(using Cancel): Unit =
    throw VfsException(VfsError.Unsupported("write archive"))

/** A raw archive entry as reported by a backend.
  *
  * @param name       stored name, unvalidated; a trailing `/` marks a directory as well
  * @param linkTarget symbolic link target, or for `hardLink` the name of the linked entry
  * @param unixMode   permission bits (`0777` mask and higher) when the archive records them
  */
final case class ArchiveItem(
    id: Int,
    name: String,
    kind: EntryKind,
    size: Option[Long],
    modified: Option[Instant],
    linkTarget: Option[String] = None,
    hardLink: Boolean = false,
    hidden: Boolean = false,
    readOnly: Boolean = false,
    unixMode: Option[Int] = None,
    encrypted: Boolean = false
)

/** Content of an entry in a rewrite plan. */
enum PlannedContent:
  case Directory
  case Original(item: ArchiveItem)
  case Spooled(file: Path, size: Long)

/** One entry of a rewrite plan; `name` is normalized (`a/b/c`, no leading or trailing slash). */
final case class PlannedEntry(name: String, modified: Option[Instant], content: PlannedContent)

/** The built-in backends, for use without CDI (tests, tools). */
object ArchiveBackends:
  def defaults: Seq[ArchiveBackend] =
    Seq(
      new ZipArchiveBackend,
      new TarArchiveBackend,
      new SevenZipArchiveBackend,
      new RarArchiveBackend,
      new IsoArchiveBackend
    )

/** Magic bytes and name helpers shared by the backends. */
object ArchiveSignatures:
  private val zipLocal  = Array[Byte]('P', 'K', 3, 4)
  private val zipEmpty  = Array[Byte]('P', 'K', 5, 6)
  private val zipSpan   = Array[Byte]('P', 'K', 7, 8)
  private val sevenZip  = Array[Byte]('7', 'z', 0xbc.toByte, 0xaf.toByte, 0x27, 0x1c)
  private val rar       = Array[Byte]('R', 'a', 'r', '!', 0x1a, 0x07)
  private val gzip      = Array[Byte](0x1f, 0x8b.toByte)
  private val bzip2     = Array[Byte]('B', 'Z', 'h')
  private val xz        = Array[Byte](0xfd.toByte, '7', 'z', 'X', 'Z', 0)

  def startsWith(head: Array[Byte], magic: Array[Byte], offset: Int = 0): Boolean =
    head.length >= offset + magic.length && magic.indices.forall(i => head(offset + i) == magic(i))

  def isZip(head: Array[Byte]): Boolean =
    startsWith(head, zipLocal) || startsWith(head, zipEmpty) || startsWith(head, zipSpan)

  def isSevenZip(head: Array[Byte]): Boolean = startsWith(head, sevenZip)

  /** RAR 1.5 and later. */
  def isRar(head: Array[Byte]): Boolean = startsWith(head, rar)

  def isGzip(head: Array[Byte]): Boolean = startsWith(head, gzip)

  def isBzip2(head: Array[Byte]): Boolean = startsWith(head, bzip2)

  def isXz(head: Array[Byte]): Boolean = startsWith(head, xz)

  /** A plain tar header: `ustar` magic at offset 257, or (old v7 headers) a valid checksum. */
  def isTar(head: Array[Byte]): Boolean =
    if head.length < 512 then false
    else if startsWith(head, "ustar".getBytes(US_ASCII), 257) then true
    else tarChecksumValid(head)

  /** An empty tar archive: it starts with the zero block that ends every tar. Only trusted
    * together with a tar extension, since any zero-filled file looks the same.
    */
  def isEmptyTar(head: Array[Byte]): Boolean =
    head.length >= 512 && (0 until 512).forall(i => head(i) == 0)

  private def tarChecksumValid(head: Array[Byte]): Boolean =
    val field = new String(head, 148, 8, US_ASCII).trim.takeWhile(c => c >= '0' && c <= '7')
    if field.isEmpty || head(0) == 0 then false
    else
      val stored = java.lang.Long.parseLong(field, 8)
      var sum    = 0L
      var i      = 0
      while i < 512 do
        sum += (if i >= 148 && i < 156 then 32 else head(i) & 0xff)
        i += 1
      sum == stored

  /** Matching extension (longest first), lower-case, or `None`. */
  def extensionOf(name: String, extensions: Seq[String]): Option[String] =
    val lower = Option(name).getOrElse("").toLowerCase(Locale.ROOT)
    extensions.sortBy(-_.length).find(ext => lower.endsWith("." + ext) && lower.length > ext.length + 1)
