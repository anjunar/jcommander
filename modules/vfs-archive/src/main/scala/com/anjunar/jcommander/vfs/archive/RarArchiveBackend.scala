package com.anjunar.jcommander.vfs.archive

import java.io.InputStream
import java.nio.file.Path

import com.anjunar.jcommander.domain.{Cancel, EntryKind, VfsError, VfsException}
import com.anjunar.jcommander.rar.{RarArchive, RarEntry, RarException, RarLink, RarProblem}
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** Read access to RAR 1.3 to 7 via the `rar` module, including solid and multi-volume archives. The
  * other volumes are looked up next to the opened file.
  *
  * The reader writes into an `OutputStream`, so reads run it on a virtual thread behind a pipe.
  */
@ApplicationScoped
class RarArchiveBackend extends ArchiveBackend:
  override val id: String              = "rar"
  override val priority: Int           = 100
  override val extensions: Seq[String] = Seq("rar")

  override def accepts(name: String, head: Array[Byte]): Boolean =
    ArchiveSignatures.extensionOf(name, extensions) match
      case Some(_) => head.isEmpty || RarArchive.isRar(head)
      case None    => ArchiveSignatures.isRar(head)

  override def matchesSignature(head: Array[Byte]): Boolean = ArchiveSignatures.isRar(head)

  override def open(file: Path)(using Cancel): ArchiveHandle =
    summon[Cancel].check()
    new RarHandle(RarArchiveBackend.translate(RarArchive.open(file)))

  private final class RarHandle(archive: RarArchive) extends ArchiveHandle:

    override def items(using Cancel): Iterator[ArchiveItem] =
      archive.entries.iterator.zipWithIndex.map { (entry, id) =>
        summon[Cancel].check()
        val (kind, hardLink) = entry.link match
          case Some(RarLink.Symbolic(_)) => (EntryKind.Symlink, false)
          case Some(_)                   => (EntryKind.File, true)
          case None                      => (if entry.isDirectory then EntryKind.Directory else EntryKind.File, false)
        ArchiveItem(
          id = id,
          name = entry.name,
          kind = kind,
          size = if kind == EntryKind.File then entry.size else None,
          modified = entry.modified,
          linkTarget = entry.link.map(_.target),
          hardLink = hardLink,
          hidden = (entry.dosAttributes & 0x02) != 0,
          readOnly = (entry.dosAttributes & 0x01) != 0,
          unixMode = entry.unixMode.map(_ & 0xfff),
          encrypted = entry.isEncrypted
        )
      }

    override def open(item: ArchiveItem)(using cancel: Cancel): InputStream =
      val entry = archive.entries.lift(item.id).getOrElse(throw VfsException(VfsError.NotFound(item.name)))
      ArchiveIo.pipe("rar") { out =>
        RarArchiveBackend.translate(archive.extract(entry, out, () => cancel.check()))
      }

    override def close(): Unit = ()

object RarArchiveBackend:
  private def translate[A](body: => A): A =
    try body
    catch
      case e: RarException =>
        throw e.problem match
          case RarProblem.PasswordRequired => VfsException(VfsError.Unsupported("encrypted RAR archive"), e)
          case RarProblem.Unsupported      => VfsException(VfsError.Unsupported(ArchiveIo.detail("rar", e)), e)
          case _                           => VfsException(VfsError.IoFailure(ArchiveIo.detail("rar", e)), e)
