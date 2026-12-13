package com.anjunar.jcommander.vfs.archive

import java.io.{BufferedInputStream, BufferedOutputStream, FilterInputStream, InputStream, OutputStream}
import java.nio.channels.FileChannel
import java.nio.file.{Files, Path, StandardOpenOption}
import java.nio.file.attribute.FileTime
import scala.jdk.CollectionConverters.*

import org.apache.commons.compress.archivers.tar.{TarArchiveEntry, TarArchiveInputStream, TarArchiveOutputStream, TarConstants, TarFile}
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.{GzipCompressorInputStream, GzipCompressorOutputStream}
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream

import com.anjunar.jcommander.domain.{Cancel, EntryKind, VfsError, VfsException}
import com.anjunar.jcommander.spi.RandomReadChannel
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** tar, tar.gz, tar.bz2 and tar.xz (Apache Commons Compress, XZ for Java). Plain tar offers
  * positioned reads; compressed tar streams from the start for every entry. Plain tar and tar.gz
  * are writable (the archive is rewritten on sync).
  */
@ApplicationScoped
class TarArchiveBackend extends ArchiveBackend:
  import TarArchiveBackend.Compression

  override val id: String       = "tar"
  override val priority: Int    = 100
  override val extensions: Seq[String] =
    Seq("tar", "tar.gz", "tgz", "tar.bz2", "tbz2", "tbz", "tar.xz", "txz")

  override def accepts(name: String, head: Array[Byte]): Boolean =
    ArchiveSignatures.extensionOf(name, extensions) match
      case Some(ext) =>
        head.isEmpty || (TarArchiveBackend.compressionOfExtension(ext) match
          case Compression.Gzip  => ArchiveSignatures.isGzip(head)
          case Compression.Bzip2 => ArchiveSignatures.isBzip2(head)
          case Compression.Xz    => ArchiveSignatures.isXz(head)
          case Compression.None  =>
            ArchiveSignatures.isTar(head) || head.length < 512 || ArchiveSignatures.isEmptyTar(head))
      // Without a known extension only the unambiguous `ustar` header counts.
      case None => head.length >= 512 && ArchiveSignatures.startsWith(head, "ustar".getBytes("US-ASCII"), 257)

  override def matchesSignature(head: Array[Byte]): Boolean =
    ArchiveSignatures.isTar(head) || ArchiveSignatures.isGzip(head) || ArchiveSignatures.isBzip2(head) ||
      ArchiveSignatures.isXz(head)

  override def open(file: Path)(using Cancel): ArchiveHandle =
    summon[Cancel].check()
    val head = ArchiveIo.readHead(file, 16)
    val compression =
      if ArchiveSignatures.isGzip(head) then Compression.Gzip
      else if ArchiveSignatures.isBzip2(head) then Compression.Bzip2
      else if ArchiveSignatures.isXz(head) then Compression.Xz
      else Compression.None
    if compression == Compression.None then new PlainTarHandle(file) else new StreamTarHandle(file, compression)

  private def toItem(e: TarArchiveEntry, id: Int): Option[ArchiveItem] =
    val kind =
      if e.isDirectory then Some(EntryKind.Directory)
      else if e.isSymbolicLink then Some(EntryKind.Symlink)
      else if e.isLink || e.isFile then Some(EntryKind.File)
      else None // devices, FIFOs
    kind.map { k =>
      ArchiveItem(
        id = id,
        name = e.getName,
        kind = k,
        size = if k == EntryKind.Directory || e.isLink then None else Some(e.getSize),
        modified = Option(e.getLastModifiedTime).map(_.toInstant),
        linkTarget = if e.isSymbolicLink || e.isLink then Option(e.getLinkName).filter(_.nonEmpty) else None,
        hardLink = e.isLink,
        unixMode = Some(e.getMode & 0xfff)
      )
    }

  /** Shared write path: directories, then the original entries in archive order, then new files. */
  private def writeTar(
      target: Path,
      gzip: Boolean,
      plan: Seq[PlannedEntry],
      originals: ((Int, TarArchiveEntry, InputStream) => Unit) => Unit
  )(using Cancel): Unit =
    val byId = plan.collect { case p @ PlannedEntry(_, _, PlannedContent.Original(item)) => item.id -> p }
      .groupMap(_._1)(_._2)
    val file: OutputStream = new BufferedOutputStream(Files.newOutputStream(target), ArchiveIo.BufferSize)
    val compressed         = if gzip then new GzipCompressorOutputStream(file) else file
    val out                = new TarArchiveOutputStream(compressed, "UTF-8")
    try
      out.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
      out.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
      out.setAddPaxHeadersForNonAsciiNames(true)
      plan.foreach {
        case PlannedEntry(name, modified, PlannedContent.Directory) =>
          summon[Cancel].check()
          val e = new TarArchiveEntry(name + "/")
          modified.foreach(t => e.setModTime(FileTime.from(t)))
          out.putArchiveEntry(e)
          out.closeArchiveEntry()
        case _ => ()
      }
      originals { (id, source, in) =>
        byId.get(id).foreach { targets =>
          summon[Cancel].check()
          val first = targets.head
          val e =
            if source.isSymbolicLink then
              val link = new TarArchiveEntry(first.name, TarConstants.LF_SYMLINK)
              link.setLinkName(source.getLinkName)
              link
            else
              val regular = new TarArchiveEntry(first.name)
              regular.setSize(source.getSize)
              regular
          e.setMode(source.getMode)
          e.setUserId(source.getLongUserId)
          e.setGroupId(source.getLongGroupId)
          e.setUserName(source.getUserName)
          e.setGroupName(source.getGroupName)
          e.setModTime(first.modified.map(FileTime.from).getOrElse(source.getLastModifiedTime))
          out.putArchiveEntry(e)
          if !source.isSymbolicLink then ArchiveIo.copy(in, out)
          out.closeArchiveEntry()
          // Further names for the same data (former hard links) become hard links again.
          targets.tail.foreach { other =>
            val link = new TarArchiveEntry(other.name, TarConstants.LF_LINK)
            link.setLinkName(first.name)
            link.setMode(source.getMode)
            other.modified.foreach(t => link.setModTime(FileTime.from(t)))
            out.putArchiveEntry(link)
            out.closeArchiveEntry()
          }
        }
      }
      plan.foreach {
        case PlannedEntry(name, modified, PlannedContent.Spooled(spooled, _)) =>
          summon[Cancel].check()
          val e = new TarArchiveEntry(name)
          e.setSize(Files.size(spooled))
          e.setMode(TarArchiveEntry.DEFAULT_FILE_MODE)
          modified.foreach(t => e.setModTime(FileTime.from(t)))
          out.putArchiveEntry(e)
          val in = Files.newInputStream(spooled)
          try ArchiveIo.copy(in, out)
          finally in.close()
          out.closeArchiveEntry()
        case _ => ()
      }
      out.finish()
    finally out.close()

  /** Uncompressed tar: indexed once with data offsets, read with positioned reads. */
  private final class PlainTarHandle(file: Path) extends ArchiveHandle:
    private val entries: Vector[TarArchiveEntry] =
      if Files.size(file) == 0 then Vector.empty
      else
        val tar = new TarFile(file)
        try tar.getEntries.asScala.toVector
        finally tar.close()
    private val channel = FileChannel.open(file, StandardOpenOption.READ)

    private def contiguous(e: TarArchiveEntry): Boolean =
      e.isStreamContiguous && !e.isSparse && e.getDataOffset >= 0

    private def entry(item: ArchiveItem): TarArchiveEntry =
      entries.lift(item.id).getOrElse(throw VfsException(VfsError.NotFound(item.name)))

    override def items(using Cancel): Iterator[ArchiveItem] =
      entries.iterator.zipWithIndex.flatMap { (e, idx) =>
        summon[Cancel].check()
        toItem(e, idx)
      }

    override def open(item: ArchiveItem)(using Cancel): InputStream =
      val e = entry(item)
      if contiguous(e) then new ArchiveIo.ExtentInputStream(channel, ArchiveIo.Extents.single(e.getDataOffset, e.getSize))
      else
        // Sparse entries: a private TarFile reassembles them.
        val tar = new TarFile(file)
        try
          val own = tar.getEntries.get(item.id)
          new FilterInputStream(tar.getInputStream(own)):
            override def close(): Unit =
              try super.close()
              finally tar.close()
        catch
          case e: Throwable =>
            tar.close()
            throw e

    override def openRandom(item: ArchiveItem)(using Cancel): Option[RandomReadChannel] =
      val e = entry(item)
      if !contiguous(e) || !e.isFile then None
      else Some(new ArchiveIo.ExtentRandomChannel(channel, ArchiveIo.Extents.single(e.getDataOffset, e.getSize), item.name))

    override def randomAccess: Boolean = true
    override def canWrite: Boolean     = true

    override def rewrite(target: Path, plan: Seq[PlannedEntry])(using Cancel): Unit =
      writeTar(target, gzip = false, plan, visit =>
        entries.iterator.zipWithIndex.foreach { (e, idx) =>
          summon[Cancel].check()
          val in = if e.isFile && !e.isLink then open(toItem(e, idx).get) else InputStream.nullInputStream()
          try visit(idx, e, in)
          finally in.close()
        }
      )

    override def close(): Unit = channel.close()

  /** Compressed tar: every access decompresses from the start. */
  private final class StreamTarHandle(file: Path, compression: Compression) extends ArchiveHandle:

    private def openStream(): TarArchiveInputStream =
      val raw = new BufferedInputStream(Files.newInputStream(file), ArchiveIo.BufferSize)
      try
        val decompressed: InputStream = compression match
          case Compression.Gzip =>
            GzipCompressorInputStream.builder().setInputStream(raw).setDecompressConcatenated(true).get()
          case Compression.Bzip2 => new BZip2CompressorInputStream(raw, true)
          case Compression.Xz =>
            XZCompressorInputStream.builder().setInputStream(raw).setDecompressConcatenated(true).get()
          case Compression.None  => raw
        new TarArchiveInputStream(decompressed, "UTF-8")
      catch
        case e: Throwable =>
          raw.close()
          throw e

    /** Visits every entry with its ordinal; stops early when `visit` returns `false`. */
    private def scan(visit: (Int, TarArchiveEntry, TarArchiveInputStream) => Boolean)(using Cancel): Unit =
      val in = openStream()
      try
        var idx   = 0
        var going = true
        var e     = in.getNextEntry
        while going && e != null do
          summon[Cancel].check()
          going = visit(idx, e, in)
          idx += 1
          if going then e = in.getNextEntry
      finally in.close()

    override def items(using Cancel): Iterator[ArchiveItem] =
      val out = Vector.newBuilder[ArchiveItem]
      scan { (idx, e, _) =>
        toItem(e, idx).foreach(out += _)
        true
      }
      out.result().iterator

    override def open(item: ArchiveItem)(using Cancel): InputStream =
      val in = openStream()
      try
        var idx = 0
        var e   = in.getNextEntry
        while e != null && idx < item.id do
          summon[Cancel].check()
          idx += 1
          e = in.getNextEntry
        if e == null then throw VfsException(VfsError.NotFound(item.name))
        in
      catch
        case t: Throwable =>
          in.close()
          throw t

    override def canWrite: Boolean = compression == Compression.Gzip

    override def rewrite(target: Path, plan: Seq[PlannedEntry])(using Cancel): Unit =
      if !canWrite then throw VfsException(VfsError.Unsupported("write compressed tar"))
      writeTar(target, gzip = true, plan, visit =>
        scan { (idx, e, in) =>
          visit(idx, e, in)
          true
        }
      )

    override def close(): Unit = ()

object TarArchiveBackend:
  enum Compression:
    case None, Gzip, Bzip2, Xz

  private[archive] def compressionOfExtension(ext: String): Compression = ext match
    case "tar.gz" | "tgz"                => Compression.Gzip
    case "tar.bz2" | "tbz2" | "tbz"      => Compression.Bzip2
    case "tar.xz" | "txz"                => Compression.Xz
    case _                               => Compression.None
