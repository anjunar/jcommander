package com.anjunar.jcommander.vfs.archive

import java.io.{FilterInputStream, InputStream}
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.{Charset, StandardCharsets}
import java.nio.file.{Files, Path, StandardOpenOption}
import java.nio.file.attribute.FileTime
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import org.apache.commons.compress.archivers.zip.{UnicodePathExtraField, Zip64Mode, ZipArchiveEntry, ZipArchiveOutputStream, ZipFile}

import com.anjunar.jcommander.domain.{Cancel, EntryKind, VfsError, VfsException}
import com.anjunar.jcommander.spi.RandomReadChannel
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** ZIP read and write (Apache Commons Compress). Stored entries offer positioned reads; writing
  * rewrites the archive, copying unchanged entries raw (no recompression). Archives with encrypted
  * entries are read-only.
  */
@ApplicationScoped
class ZipArchiveBackend extends ArchiveBackend:
  override val id: String              = "zip"
  override val priority: Int           = 100
  override val extensions: Seq[String] = Seq("zip")

  override def accepts(name: String, head: Array[Byte]): Boolean =
    ArchiveSignatures.extensionOf(name, extensions).isDefined && (head.isEmpty || ArchiveSignatures.isZip(head))

  override def matchesSignature(head: Array[Byte]): Boolean = ArchiveSignatures.isZip(head)

  override def open(file: Path)(using Cancel): ArchiveHandle = open(file, ArchivePasswords.None)

  override def open(file: Path, passwords: ArchivePasswords)(using Cancel): ArchiveHandle =
    summon[Cancel].check()
    // A zero-byte file is an empty archive (it becomes a real one on the first sync).
    if Files.size(file) == 0 then new ZipHandle(file, None, passwords)
    else new ZipHandle(file, Some(ZipArchiveBackend.openZip(file)), passwords)

  private final class ZipHandle(file: Path, zip: Option[ZipFile], passwords: ArchivePasswords) extends ArchiveHandle:
    private val entries: Vector[ZipArchiveEntry] =
      zip.fold(Vector.empty)(_.getEntries.asScala.toVector)

    /** The passwords that opened an entry. Mostly there is only one. */
    private val unlocked = new AtomicReference(Vector.empty[Array[Byte]])

    private var channelRef: FileChannel | Null = null

    /** Shared channel for positioned reads of stored entries, opened on first use. */
    private def channel: FileChannel = synchronized {
      if channelRef == null then channelRef = FileChannel.open(file, StandardOpenOption.READ)
      channelRef.nn
    }

    override def items(using Cancel): Iterator[ArchiveItem] =
      entries.iterator.zipWithIndex.map { (e, idx) =>
        summon[Cancel].check()
        val unix      = e.getPlatform == ZipArchiveEntry.PLATFORM_UNIX
        val dosAttrs  = if unix then 0L else e.getExternalAttributes
        val symlink   = e.isUnixSymlink && !e.isDirectory
        val kind      = if e.isDirectory then EntryKind.Directory else if symlink then EntryKind.Symlink else EntryKind.File
        val linkTarget =
          if symlink then (try Option(zip.get.getUnixSymlink(e)) catch case NonFatal(_) => None) else None
        ArchiveItem(
          id = idx,
          name = e.getName,
          kind = kind,
          size = if e.isDirectory || e.getSize < 0 then None else Some(e.getSize),
          modified = Option(e.getLastModifiedTime).map(_.toInstant),
          linkTarget = linkTarget,
          hidden = (dosAttrs & 0x02) != 0,
          readOnly = (dosAttrs & 0x01) != 0,
          unixMode = if unix && e.getUnixMode != 0 then Some(e.getUnixMode & 0xfff) else None,
          encrypted = e.getGeneralPurposeBit.usesEncryption()
        )
      }

    private def entry(item: ArchiveItem): ZipArchiveEntry =
      entries.lift(item.id).getOrElse(throw VfsException(VfsError.NotFound(item.name)))

    override def open(item: ArchiveItem)(using Cancel): InputStream =
      val e = entry(item)
      if e.getGeneralPurposeBit.usesEncryption() then openEncrypted(e)
      else if !zip.get.canReadEntryData(e) then
        throw VfsException(VfsError.Unsupported(s"zip compression method ${ZipDecryption.methodName(e.getMethod)}"))
      else zip.get.getInputStream(e)

    private def openEncrypted(e: ZipArchiveEntry)(using Cancel): InputStream =
      val decryption = new ZipDecryption(e, checkBytes(e), () => zip.get.getRawInputStream(e))
      val password = unlocked.get.find(decryption.accepts(_, known = true)).getOrElse {
        passwords.unlock(Some(e.getName)) { text =>
          val fitting = ZipDecryption.encodings(text).find(decryption.accepts(_, known = false))
          fitting.foreach(bytes => unlocked.updateAndGet(_ :+ bytes))
          fitting
        }
      }
      decryption.open(password)

    /** ZipCrypto repeats the highest byte of the checksum, or of the time if the checksum was not known yet. */
    private def checkBytes(e: ZipArchiveEntry): Set[Int] =
      val crc = (e.getCrc >>> 24).toInt & 0xff
      if !e.getGeneralPurposeBit.usesDataDescriptor() then Set(crc)
      else
        val time = ByteBuffer.allocate(1)
        channel.read(time, e.getLocalHeaderOffset + 11)
        Set(crc, time.get(0) & 0xff)

    override def openRandom(item: ArchiveItem)(using Cancel): Option[RandomReadChannel] =
      val e = entry(item)
      val stored = e.getMethod == java.util.zip.ZipEntry.STORED && !e.getGeneralPurposeBit.usesEncryption() &&
        e.getDataOffset >= 0 && e.isStreamContiguous && e.getCompressedSize >= 0
      if !stored then None
      else Some(new ArchiveIo.ExtentRandomChannel(channel, ArchiveIo.Extents.single(e.getDataOffset, e.getCompressedSize), item.name))

    override def randomAccess: Boolean = true

    // Raw copies would lose the encryption flag, and new entries would lie next to them unencrypted.
    override def canWrite: Boolean = !entries.exists(_.getGeneralPurposeBit.usesEncryption())

    override def rewrite(target: Path, plan: Seq[PlannedEntry])(using Cancel): Unit =
      val out = new ZipArchiveOutputStream(target.toFile)
      try
        out.setUseZip64(Zip64Mode.AsNeeded)
        out.setEncoding("UTF-8")
        out.setUseLanguageEncodingFlag(true)
        plan.foreach { planned =>
          summon[Cancel].check()
          planned.content match
            case PlannedContent.Directory =>
              val e = new ZipArchiveEntry(planned.name + "/")
              planned.modified.foreach(t => e.setLastModifiedTime(FileTime.from(t)))
              out.putArchiveEntry(e)
              out.closeArchiveEntry()
            case PlannedContent.Original(item) =>
              val source = entry(item)
              val copy   = new CopiedZipEntry(source, planned.name)
              planned.modified.filter(t => !item.modified.contains(t)).foreach(t => copy.setLastModifiedTime(FileTime.from(t)))
              val raw = new CancellingInputStream(zip.get.getRawInputStream(source))
              try out.addRawArchiveEntry(copy, raw)
              finally raw.close()
            case PlannedContent.Spooled(spooled, _) =>
              val e = new ZipArchiveEntry(planned.name)
              e.setMethod(java.util.zip.ZipEntry.DEFLATED)
              planned.modified.foreach(t => e.setLastModifiedTime(FileTime.from(t)))
              out.putArchiveEntry(e)
              val in = Files.newInputStream(spooled)
              try ArchiveIo.copy(in, out)
              finally in.close()
              out.closeArchiveEntry()
        }
        out.finish()
      finally out.close()

    override def close(): Unit =
      try zip.foreach(_.close())
      finally
        synchronized {
          if channelRef != null then channelRef.nn.close()
          channelRef = null
        }

/** Copy of an entry under a new name, keeping method, sizes, CRC, attributes and extra fields. */
private final class CopiedZipEntry(source: ZipArchiveEntry, name: String) extends ZipArchiveEntry(source):
  if name != source.getName then
    setName(name)
    // The Unicode path field still names the old path.
    if getExtraField(UnicodePathExtraField.UPATH_ID) != null then removeExtraField(UnicodePathExtraField.UPATH_ID)

/** Checks for cancellation while a library copies from the stream. */
private final class CancellingInputStream(in: InputStream)(using Cancel) extends FilterInputStream(in):
  override def read(): Int =
    summon[Cancel].check()
    super.read()

  override def read(b: Array[Byte], off: Int, len: Int): Int =
    summon[Cancel].check()
    super.read(b, off, len)

object ZipArchiveBackend:
  /** Opens with UTF-8; when names without the UTF-8 flag do not decode, falls back to IBM437, the
    * historical default of ZIP tools on Windows.
    */
  private[archive] def openZip(file: Path): ZipFile =
    val replacement = 0xfffd.toChar
    val utf8        = ZipFile.builder().setPath(file).setCharset(StandardCharsets.UTF_8).get()
    val broken = utf8.getEntries.asScala.exists { e =>
      !e.getGeneralPurposeBit.usesUTF8ForNames() && e.getName.indexOf(replacement) >= 0
    }
    if !broken || !Charset.isSupported("IBM437") then utf8
    else
      utf8.close()
      ZipFile.builder().setPath(file).setCharset(Charset.forName("IBM437")).get()
