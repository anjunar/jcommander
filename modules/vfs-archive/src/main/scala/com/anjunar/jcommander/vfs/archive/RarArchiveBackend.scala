package com.anjunar.jcommander.vfs.archive

import java.io.InputStream
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicReference
import scala.collection.mutable

import com.anjunar.jcommander.domain.{Cancel, EntryKind, VfsError, VfsException}
import com.anjunar.jcommander.rar.{RarArchive, RarEntry, RarException, RarLink, RarProblem, RarWriter}
import com.anjunar.jcommander.spi.{RemoteLogin, SecretKind}
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** Read access to RAR 1.3 to 7 via the `rar` module, including solid and multi-volume archives, and
  * write access to RAR 5. The other volumes are looked up next to the opened file.
  *
  * Unchanged entries keep their packed data when an archive is written again; only solid archives are
  * packed anew. What could not be written without a loss stays read-only: older formats, volumes, locked
  * archives, and those with a recovery record. So do archives with encrypted entries, since new ones
  * would lie next to them without encryption.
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

  override def open(file: Path)(using Cancel): ArchiveHandle = open(file, ArchivePasswords.None)

  override def open(file: Path, passwords: ArchivePasswords)(using Cancel): ArchiveHandle =
    summon[Cancel].check()
    if Files.size(file) == 0 then new EmptyHandle
    else new RarHandle(RarArchiveBackend.openWith(file, passwords), passwords)

  /** A file without content, which becomes an archive when it is written. */
  private final class EmptyHandle extends ArchiveHandle:
    override def items(using Cancel): Iterator[ArchiveItem] = Iterator.empty
    override def open(item: ArchiveItem)(using Cancel): InputStream = throw VfsException(VfsError.NotFound(item.name))
    override def canWrite: Boolean = true
    override def rewrite(target: Path, plan: Seq[PlannedEntry])(using Cancel): Unit =
      RarArchiveBackend.write(RarWriter.create(target), plan)()
    override def close(): Unit = ()

  private final class RarHandle(archive: RarArchive, passwords: ArchivePasswords) extends ArchiveHandle:
    /** The archive with each of the passwords that opened an entry. Mostly there is only one. */
    private val unlocked = new AtomicReference(Vector(archive))

    /** The archive with the password of `entry`. */
    private def readerOf(entry: RarEntry)(using cancel: Cancel): RarArchive =
      def fits(reader: RarArchive) = RarArchiveBackend.translate(reader.accepts(entry, () => cancel.check()))
      unlocked.get.find(fits).getOrElse {
        passwords.unlock(Some(entry.name)) { password =>
          val reader = archive.withPassword(password)
          Option.when(fits(reader)) {
            unlocked.updateAndGet(_ :+ reader)
            reader
          }
        }
      }

    override def decrypts: Boolean = true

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
      val reader = readerOf(entry)
      ArchiveIo.pipe("rar") { out =>
        RarArchiveBackend.translate(reader.extract(entry, out, () => cancel.check()))
      }

    override def canWrite: Boolean = archive.canRewrite && !archive.entries.exists(_.isEncrypted)

    override def rewrite(target: Path, plan: Seq[PlannedEntry])(using cancel: Cancel): Unit =
      // Solid archives unpack fast only in their own order. Directories come first, then what is kept.
      val ordered =
        if !archive.isSolid then plan
        else
          plan.sortBy(_.content match
            case PlannedContent.Directory      => -1
            case PlannedContent.Original(item) => item.id
            case PlannedContent.Spooled(_, _)  => Int.MaxValue
          )
      val size = plan.iterator.map(_.content).collect {
        case PlannedContent.Original(item)   => item.size.getOrElse(0L)
        case PlannedContent.Spooled(_, size) => size
      }.sum
      val directories = archive.entries.iterator.filter(_.isDirectory).map(entry => entry.name -> entry).toMap
      val written     = mutable.HashMap.empty[Int, String]
      RarArchiveBackend.write(RarArchiveBackend.translate(RarWriter.rewrite(target, archive, size)), ordered) { (writer, planned) =>
        planned.content match
          case PlannedContent.Directory =>
            directories.get(planned.name).exists { entry =>
              writer.copy(entry, planned.name, planned.modified, () => InputStream.nullInputStream())
              true
            }
          case PlannedContent.Original(item) =>
            val entry = archive.entries(item.id)
            written.get(item.id) match
              // The names of a hard link share one item.
              case Some(name) => writer.link(entry, name, planned.name, planned.modified)
              case None =>
                writer.copy(entry, planned.name, planned.modified, () => open(item), () => cancel.check())
                written(item.id) = planned.name
            true
          case PlannedContent.Spooled(_, _) => false
      }

    override def close(): Unit = archive.close()

object RarArchiveBackend:
  /** Opens an archive, with a password only if its names are encrypted. */
  private def openWith(file: Path, passwords: ArchivePasswords)(using Cancel): RarArchive =
    try RarArchive.open(file, keepOpen = true)
    catch
      case e: RarException if e.problem == RarProblem.PasswordRequired =>
        passwords.unlock(None) { password =>
          try Some(translate(RarArchive.open(file, Some(password), keepOpen = true)))
          catch case e: VfsException if e.error.isInstanceOf[VfsError.AuthFailed] => None
        }
      case e: RarException => translate(throw e)

  /** Writes `plan` with `writer` and completes the archive.
    *
    * @param original writes an entry that is taken over from an archive; `false` if it is a new one
    */
  private def write(writer: RarWriter, plan: Seq[PlannedEntry])(
      original: (RarWriter, PlannedEntry) => Boolean = (_, _) => false
  )(using cancel: Cancel): Unit =
    try
      translate {
        plan.foreach { planned =>
          cancel.check()
          if !original(writer, planned) then
            planned.content match
              case PlannedContent.Directory => writer.addDirectory(planned.name, planned.modified)
              case PlannedContent.Spooled(file, size) =>
                writer.addFile(planned.name, planned.modified, size, () => Files.newInputStream(file), () => cancel.check())
              case PlannedContent.Original(item) => throw VfsException(VfsError.NotFound(item.name))
        }
        writer.finish()
      }
    finally writer.close()

  private def translate[A](body: => A): A =
    try body
    catch
      case e: RarException =>
        throw e.problem match
          case RarProblem.PasswordRequired => VfsException(VfsError.Unsupported("password of the archive"), e)
          case RarProblem.WrongPassword    => VfsException(VfsError.AuthFailed(RemoteLogin.rejected(SecretKind.Archive)), e)
          case RarProblem.Unsupported      => VfsException(VfsError.Unsupported(ArchiveIo.detail("rar", e)), e)
          case _                           => VfsException(VfsError.IoFailure(ArchiveIo.detail("rar", e)), e)
