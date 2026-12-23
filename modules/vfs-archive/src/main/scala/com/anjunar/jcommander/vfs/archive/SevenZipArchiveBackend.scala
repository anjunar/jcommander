package com.anjunar.jcommander.vfs.archive

import java.io.{ByteArrayInputStream, FilterInputStream, IOException, InputStream, OutputStream}
import java.nio.file.{Files, Path}
import java.nio.file.attribute.FileTime
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue}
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

  override def open(file: Path)(using Cancel): ArchiveHandle = open(file, ArchivePasswords.None)

  override def open(file: Path, passwords: ArchivePasswords)(using Cancel): ArchiveHandle =
    summon[Cancel].check()
    if SevenZipArchiveBackend.isEmpty(file) then new EmptyHandle
    else
      try new SevenZipHandle(file, new Instance7z(file, None), SevenZipLayout.read(file), passwords)
      catch
        case _: PasswordRequiredException =>
          val opened = passwords.unlock(None)(password => SevenZipArchiveBackend.unlessWrong(new Instance7z(file, Some(password))))
          new SevenZipHandle(file, opened, None, passwords)

  private final class Instance7z(path: Path, val password: Option[String]):
    val file: SevenZFile =
      val builder = SevenZFile.builder().setPath(path)
      password.foreach(p => builder.setPassword(p.toCharArray))
      builder.get()

    val entries: Vector[SevenZArchiveEntry] = file.getEntries.asScala.toVector

  /** A new archive: no entries yet, as `archive.pack` creates it (or a zero-byte file). */
  private final class EmptyHandle extends ArchiveHandle:
    override def items(using Cancel): Iterator[ArchiveItem] = Iterator.empty
    override def open(item: ArchiveItem)(using Cancel): InputStream = throw VfsException(VfsError.NotFound(item.name))
    override def canWrite: Boolean = true
    override def rewrite(target: Path, plan: Seq[PlannedEntry])(using Cancel): Unit =
      SevenZipArchiveBackend.write(target, plan, (item, _) => open(item))
    override def close(): Unit = ()

  /** @param first  the archive, with a password if its names are encrypted
    * @param layout is missing if they are, or if the header could not be read
    */
  private final class SevenZipHandle(path: Path, first: Instance7z, layout: Option[SevenZipLayout], passwords: ArchivePasswords)
      extends ArchiveHandle:
    private val pools  = new ConcurrentHashMap[Option[String], ConcurrentLinkedQueue[Instance7z]]()
    private val closed = new AtomicBoolean(false)
    private val blocks = new ConcurrentHashMap[Int, String]()
    giveBack(first)

    private def pool(password: Option[String]): ConcurrentLinkedQueue[Instance7z] =
      pools.computeIfAbsent(password, _ => new ConcurrentLinkedQueue[Instance7z]())

    private def borrow(password: Option[String]): Instance7z =
      Option(pool(password).poll()).getOrElse(new Instance7z(path, password))

    private def giveBack(instance: Instance7z): Unit =
      if closed.get() then instance.file.close()
      else pool(instance.password).add(instance)

    private def encrypted(id: Int): Boolean =
      layout.fold(first.password.isDefined && first.entries(id).hasStream)(_.isEncrypted(id))

    /** The password for the content of an entry. The entries of one block share it. */
    private def passwordOf(item: ArchiveItem)(using Cancel): Option[String] =
      layout.filter(_.isEncrypted(item.id)).fold(first.password) { known =>
        val block = known.blockOf(item.id)
        Option(blocks.get(block)).orElse {
          val password = passwords.unlock(Some(item.name))(p => Option.when(opens(known, block, p))(p))
          blocks.put(block, password)
          Some(password)
        }
      }

    /** 7z has no check value for passwords, so the start of the block is unpacked. */
    private def opens(known: SevenZipLayout, block: Int, password: String)(using Cancel): Boolean =
      val instance = borrow(Some(password))
      val right = SevenZipArchiveBackend.unlessWrong {
        val entry = instance.entries(known.firstOf(block))
        // Damaged packed data shows at once, stored data only in the checksum at the end.
        val limit = if known.blocks(block).packed then ArchiveIo.ProbeSize else Long.MaxValue
        val read  = ArchiveIo.probe(instance.file.getInputStream(entry), limit)
        if read < math.min(entry.getSize, limit) then throw new IOException("entry is cut off")
      }.isDefined
      if right then giveBack(instance) else instance.file.close()
      right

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
              encrypted = encrypted(idx)
            )
          )
      }

    override def open(item: ArchiveItem)(using Cancel): InputStream =
      val instance = borrow(passwordOf(item))
      try
        val e = instance.entries.lift(item.id).getOrElse(throw VfsException(VfsError.NotFound(item.name)))
        if !e.hasStream then
          giveBack(instance)
          new ByteArrayInputStream(Array.emptyByteArray)
        else
          val in =
            try instance.file.getInputStream(e)
            catch case _: PasswordRequiredException => throw ArchivePasswords.missing(Some(item.name))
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

    // An encrypted entry would be packed again without encryption.
    override def canWrite: Boolean = layout.exists(!_.blocks.exists(_.encrypted))

    override def rewrite(target: Path, plan: Seq[PlannedEntry])(using Cancel): Unit =
      SevenZipArchiveBackend.write(target, plan, (item, entry) => {
        entry.setHasWindowsAttributes(first.entries(item.id).getHasWindowsAttributes)
        entry.setWindowsAttributes(first.entries(item.id).getWindowsAttributes)
        open(item)
      })

    override def close(): Unit =
      if closed.compareAndSet(false, true) then
        pools.values.forEach { pool =>
          var next = pool.poll()
          while next != null do
            try next.file.close()
            catch case NonFatal(_) => ()
            next = pool.poll()
        }

object SevenZipArchiveBackend:
  /** The result of `body`, or nothing if it fails as it does with a wrong password. */
  private def unlessWrong[A](body: => A): Option[A] =
    try Some(body)
    catch
      case e: VfsException                        => throw e
      case _: IOException | _: RuntimeException => None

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
