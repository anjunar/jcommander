package com.anjunar.jcommander.vfs.archive

import java.io.{ByteArrayInputStream, FilterInputStream, InputStream, OutputStream}
import java.nio.file.{Files, Path}
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.{SevenZArchiveEntry, SevenZFile, SevenZMethod, SevenZOutputFile}

import com.anjunar.jcommander.domain.{Cancel, EntryKind, VfsError, VfsException}
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** 7z read and write access (Apache Commons Compress, XZ for Java for LZMA). `SevenZFile` is not
  * thread-safe, so concurrent reads borrow instances from a small pool. Writing rewrites the whole
  * archive with LZMA2 as one solid block; 7z cannot copy entries raw, so unchanged ones are unpacked
  * and packed again. Archives with encrypted entries stay read-only.
  */
@ApplicationScoped
class SevenZipArchiveBackend extends ArchiveBackend:
  override val id: String              = "7z"
  override val priority: Int           = 100
  override val extensions: Seq[String] = Seq("7z")

  override def accepts(name: String, head: Array[Byte]): Boolean =
    ArchiveSignatures.extensionOf(name, extensions) match
      case Some(_) => head.isEmpty || ArchiveSignatures.isSevenZip(head)
      case None    => ArchiveSignatures.isSevenZip(head) // six-byte signature: unambiguous

  override def matchesSignature(head: Array[Byte]): Boolean = ArchiveSignatures.isSevenZip(head)

  override def open(file: Path)(using Cancel): ArchiveHandle =
    summon[Cancel].check()
    if SevenZipArchiveBackend.isEmpty(file) then new EmptyHandle else new SevenZipHandle(file)

  private final class Instance7z(val file: SevenZFile):
    val entries: Vector[SevenZArchiveEntry] = file.getEntries.asScala.toVector

  /** A new archive: no entries yet, as `archive.pack` creates it (or a zero-byte file). */
  private final class EmptyHandle extends ArchiveHandle:
    override def items(using Cancel): Iterator[ArchiveItem] = Iterator.empty
    override def open(item: ArchiveItem)(using Cancel): InputStream = throw VfsException(VfsError.NotFound(item.name))
    override def canWrite: Boolean = true
    override def rewrite(target: Path, plan: Seq[PlannedEntry])(using Cancel): Unit =
      SevenZipArchiveBackend.write(target, plan, (item, _) => open(item))
    override def close(): Unit = ()

  private final class SevenZipHandle(path: Path) extends ArchiveHandle:
    private val pool   = new ConcurrentLinkedQueue[Instance7z]()
    private val closed = new AtomicBoolean(false)
    private val first  = create()
    pool.add(first)

    private def create(): Instance7z =
      try new Instance7z(SevenZFile.builder().setPath(path).get())
      catch case _: PasswordRequiredException => throw VfsException(VfsError.Unsupported("encrypted 7z archive"))

    private def giveBack(instance: Instance7z): Unit =
      if closed.get() then instance.file.close()
      else pool.add(instance)

    private def encrypted(e: SevenZArchiveEntry): Boolean =
      try e.getContentMethods.asScala.exists(_.getMethod == SevenZMethod.AES256SHA256)
      catch case NonFatal(_) => false

    override def items(using Cancel): Iterator[ArchiveItem] =
      first.entries.iterator.zipWithIndex.flatMap { (e, idx) =>
        summon[Cancel].check()
        if e.isAntiItem || e.getName == null then None
        else
          val attrs = if e.getHasWindowsAttributes then e.getWindowsAttributes else 0
          // p7zip stores Unix permissions in the high word when bit 0x8000 is set.
          val unix = if (attrs & 0x8000) != 0 then Some((attrs >>> 16) & 0xfff) else None
          Some(
            ArchiveItem(
              id = idx,
              name = e.getName,
              kind = if e.isDirectory then EntryKind.Directory else EntryKind.File,
              size = if e.isDirectory then None else Some(e.getSize),
              modified = if e.getHasLastModifiedDate then Some(e.getLastModifiedTime.toInstant) else None,
              hidden = (attrs & 0x02) != 0,
              readOnly = (attrs & 0x01) != 0,
              unixMode = unix,
              encrypted = encrypted(e)
            )
          )
      }

    override def open(item: ArchiveItem)(using Cancel): InputStream =
      val instance = Option(pool.poll()).getOrElse(create())
      try
        val e = instance.entries.lift(item.id).getOrElse(throw VfsException(VfsError.NotFound(item.name)))
        if !e.hasStream then
          giveBack(instance)
          new ByteArrayInputStream(Array.emptyByteArray)
        else
          val in =
            try instance.file.getInputStream(e)
            catch case _: PasswordRequiredException => throw VfsException(VfsError.Unsupported("encrypted 7z entry"))
          new FilterInputStream(in):
            private val returned = new AtomicBoolean(false)
            override def close(): Unit =
              if returned.compareAndSet(false, true) then
                // The stream belongs to the instance; drop the instance if closing fails.
                try
                  super.close()
                  giveBack(instance)
                catch case NonFatal(_) => instance.file.close()
      catch
        case t: Throwable =>
          try instance.file.close()
          catch case NonFatal(_) => ()
          throw t

    // Without the password an encrypted entry cannot be packed again.
    override def canWrite: Boolean = !first.entries.exists(encrypted)

    override def rewrite(target: Path, plan: Seq[PlannedEntry])(using Cancel): Unit =
      SevenZipArchiveBackend.write(target, plan, (item, entry) => {
        entry.setHasWindowsAttributes(first.entries(item.id).getHasWindowsAttributes)
        entry.setWindowsAttributes(first.entries(item.id).getWindowsAttributes)
        open(item)
      })

    override def close(): Unit =
      if closed.compareAndSet(false, true) then
        var next = pool.poll()
        while next != null do
          try next.file.close()
          catch case NonFatal(_) => ()
          next = pool.poll()

object SevenZipArchiveBackend:
  /** The 32-byte start header 7-Zip writes for an archive without entries (no next header), or no bytes at all. */
  def isEmpty(file: Path): Boolean =
    val size = Files.size(file)
    size == 0 || size == 32 && {
      val head = ArchiveIo.readHead(file, 32)
      ArchiveSignatures.isSevenZip(head) && (12 until 32).forall(head(_) == 0)
    }

  /** Writes `plan` as a new archive to `target`; `original` opens the content of an entry kept from the
    * archive and may copy its attributes to the new entry.
    */
  private[archive] def write(target: Path, plan: Seq[PlannedEntry], original: (ArchiveItem, SevenZArchiveEntry) => InputStream)(
      using Cancel
  ): Unit =
    val out = new SevenZOutputFile(target.toFile)
    try
      out.setContentCompression(SevenZMethod.LZMA2)
      val stream = new OutputStream:
        override def write(b: Int): Unit                          = out.write(b)
        override def write(b: Array[Byte], off: Int, len: Int): Unit = out.write(b, off, len)
      plan.foreach { planned =>
        summon[Cancel].check()
        val entry = new SevenZArchiveEntry
        entry.setName(planned.name)
        planned.modified.foreach(t => entry.setLastModifiedTime(FileTime.from(t)))
        planned.content match
          case PlannedContent.Directory =>
            entry.setDirectory(true)
            out.putArchiveEntry(entry)
            out.closeArchiveEntry()
          case PlannedContent.Original(item) =>
            val in = original(item, entry)
            try
              out.putArchiveEntry(entry)
              ArchiveIo.copy(in, stream)
            finally in.close()
            out.closeArchiveEntry()
          case PlannedContent.Spooled(file, _) =>
            out.putArchiveEntry(entry)
            val in = Files.newInputStream(file)
            try ArchiveIo.copy(in, stream)
            finally in.close()
            out.closeArchiveEntry()
      }
      out.finish()
    finally out.close()
