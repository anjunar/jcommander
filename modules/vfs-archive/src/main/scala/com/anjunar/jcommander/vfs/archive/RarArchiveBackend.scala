package com.anjunar.jcommander.vfs.archive

import java.io.InputStream
import java.nio.file.Path
import scala.jdk.CollectionConverters.*

import com.github.junrar.Archive
import com.github.junrar.exception.{RarException, UnsupportedRarEncryptedException, UnsupportedRarV5Exception}
import com.github.junrar.rarfile.FileHeader

import com.anjunar.jcommander.domain.{Cancel, EntryKind, VfsError, VfsException}
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** RAR 1.5–4 read access via junrar. RAR 5 is not supported by junrar and reports
  * `VfsError.Unsupported("RAR5")`; such files are not detected as containers.
  *
  * junrar extracts into an `OutputStream` only, so reads run the extraction on a virtual thread
  * behind a pipe. Solid archives extract the preceding entries first.
  */
@ApplicationScoped
class RarArchiveBackend extends ArchiveBackend:
  override val id: String              = "rar"
  override val priority: Int           = 100
  override val extensions: Seq[String] = Seq("rar")

  override def accepts(name: String, head: Array[Byte]): Boolean =
    ArchiveSignatures.extensionOf(name, extensions) match
      case Some(_) => head.isEmpty || (ArchiveSignatures.isRar(head) && !ArchiveSignatures.isRar5(head))
      case None    => ArchiveSignatures.isRar(head) && !ArchiveSignatures.isRar5(head)

  // Includes RAR 5, so that opening one by URI reports "unsupported" instead of "unknown format".
  override def matchesSignature(head: Array[Byte]): Boolean = ArchiveSignatures.isRar(head)

  override def open(file: Path)(using Cancel): ArchiveHandle =
    summon[Cancel].check()
    if ArchiveSignatures.isRar5(ArchiveIo.readHead(file, 8)) then throw VfsException(VfsError.Unsupported("RAR5"))
    val archive = RarArchiveBackend.openArchive(file)
    try
      if archive.isEncrypted then throw VfsException(VfsError.Unsupported("encrypted RAR archive"))
      val headers = archive.getFileHeaders.asScala.toVector
      new RarHandle(file, headers, archive.getMainHeader != null && archive.getMainHeader.isSolid)
    finally archive.close()

  private final class RarHandle(file: Path, headers: Vector[FileHeader], solid: Boolean) extends ArchiveHandle:

    override def items(using Cancel): Iterator[ArchiveItem] =
      headers.iterator.zipWithIndex.map { (h, idx) =>
        summon[Cancel].check()
        val attrs = h.getFileAttr
        ArchiveItem(
          id = idx,
          name = h.getFileName,
          kind = if h.isDirectory then EntryKind.Directory else EntryKind.File,
          size = if h.isDirectory then None else Some(h.getFullUnpackSize),
          modified = Option(h.getLastModifiedTime).map(_.toInstant),
          hidden = (attrs & 0x02) != 0,
          readOnly = (attrs & 0x01) != 0,
          encrypted = h.isEncrypted
        )
      }

    override def open(item: ArchiveItem)(using Cancel): InputStream =
      if item.id < 0 || item.id >= headers.length then throw VfsException(VfsError.NotFound(item.name))
      ArchiveIo.pipe("rar") { out =>
        val archive = RarArchiveBackend.openArchive(file)
        try
          val own = archive.getFileHeaders
          if solid then
            var i = 0
            while i < item.id do
              val h = own.get(i)
              if !h.isDirectory then RarArchiveBackend.translate(archive.extractFile(h, ArchiveIo.Discard))
              i += 1
          RarArchiveBackend.translate(archive.extractFile(own.get(item.id), out))
        finally archive.close()
      }

    override def close(): Unit = ()

object RarArchiveBackend:
  private[archive] def openArchive(file: Path): Archive =
    translate(new Archive(file.toFile))

  private[archive] def translate[A](body: => A): A =
    try body
    catch
      case _: UnsupportedRarV5Exception       => throw VfsException(VfsError.Unsupported("RAR5"))
      case _: UnsupportedRarEncryptedException => throw VfsException(VfsError.Unsupported("encrypted RAR archive"))
      case e: RarException                    => throw VfsException(VfsError.IoFailure(ArchiveIo.detail("rar", e)), e)
