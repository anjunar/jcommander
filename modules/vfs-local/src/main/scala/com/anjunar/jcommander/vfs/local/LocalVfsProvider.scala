package com.anjunar.jcommander.vfs.local

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.{BasicFileAttributes, DosFileAttributes, PosixFileAttributes, PosixFilePermissions}
import java.util.Locale
import scala.collection.mutable

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** Local file-system `VfsProvider` (`scheme = "file"`) backed by `java.nio.file` (§4.4).
  * Streams directories in batches of 256 entries so large directories render immediately.
  */
@ApplicationScoped
class LocalVfsProvider extends VfsProvider:

  override val scheme: String = "file"

  private val batchChunkSize: Int = 256
  private val isWindows: Boolean =
    System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")

  override def open(root: RootRef)(using Cancel): VfsSession =
    summon[Cancel].check()
    root match
      case RootRef.Local => new LocalSession
      case other         => throw VfsException(VfsError.Unsupported(s"LocalVfsProvider cannot open $other"))

  private final class LocalSession extends VfsSession:
    override val capabilities: Set[VfsCapability] =
      Set(
        VfsCapability.Write,
        VfsCapability.Rename,
        VfsCapability.RandomAccess,
        VfsCapability.Watch,
        VfsCapability.LocalPath
      )

    private def toNioPath(path: VfsPath): Path =
      try
        path.segments match
          case Vector() =>
            if isWindows then
              Paths.get(System.getProperty("user.home", "C:\\")).getRoot
            else
              Paths.get("/")
          case Vector(drive) if VfsPath.isWindowsDrive(drive) =>
            Paths.get(s"$drive\\")
          case head +: tail if VfsPath.isWindowsDrive(head) =>
            Paths.get(s"$head\\", tail*)
          case segs =>
            if isWindows then
              val rootPrefix = Option(Paths.get(System.getProperty("user.home", "C:\\")).getRoot)
                .map(_.toString)
                .getOrElse("C:\\")
              Paths.get(rootPrefix, segs*)
            else
              Paths.get("/", segs*)
      catch
        case _: InvalidPathException =>
          throw VfsException(VfsError.InvalidName(path.toString))

    private def mapIoError[A](target: String)(body: => A): A =
      try body
      catch
        case e: VfsException               => throw e
        case _: NoSuchFileException        => throw VfsException(VfsError.NotFound(target))
        case _: NotDirectoryException      => throw VfsException(VfsError.NotDirectory(target))
        case _: AccessDeniedException      => throw VfsException(VfsError.AccessDenied(target))
        case _: FileAlreadyExistsException => throw VfsException(VfsError.AlreadyExists(target))
        case _: DirectoryNotEmptyException => throw VfsException(VfsError.DirectoryNotEmpty(target))
        case _: InvalidPathException       => throw VfsException(VfsError.InvalidName(target))
        case e: IOException =>
          throw VfsException(VfsError.IoFailure(Option(e.getMessage).getOrElse(e.getClass.getSimpleName)), e)

    private def inspectEntry(nioPath: Path): Entry =
      val basic  = Files.readAttributes(nioPath, classOf[BasicFileAttributes], NOFOLLOW_LINKS)
      val isLink = basic.isSymbolicLink
      val kind =
        if isLink then EntryKind.Symlink
        else if basic.isDirectory then EntryKind.Directory
        else if basic.isRegularFile then EntryKind.File
        else EntryKind.Other

      val dirTarget = isLink && (try Files.isDirectory(nioPath) catch case _: Throwable => false)
      val linkDest =
        if isLink then (try Some(Files.readSymbolicLink(nioPath).toString) catch case _: Throwable => None)
        else None

      val nameStr = Option(nioPath.getFileName).fold(nioPath.toString)(_.toString)

      val attrs =
        if isWindows then
          try
            val dos = Files.readAttributes(nioPath, classOf[DosFileAttributes], NOFOLLOW_LINKS)
            EntryAttributes(
              hidden = dos.isHidden || nameStr.startsWith("."),
              readOnly = dos.isReadOnly,
              system = dos.isSystem,
              archive = dos.isArchive,
              directoryTarget = dirTarget
            )
          catch
            case _: Throwable =>
              EntryAttributes(hidden = nameStr.startsWith("."), directoryTarget = dirTarget)
        else
          val hiddenFlag =
            nameStr.startsWith(".") || (try Files.isHidden(nioPath) catch case _: Throwable => false)
          val posixStr =
            try
              val posix = Files.readAttributes(nioPath, classOf[PosixFileAttributes], NOFOLLOW_LINKS)
              Some(PosixFilePermissions.toString(posix.permissions()))
            catch case _: Throwable => None
          EntryAttributes(
            hidden = hiddenFlag,
            readOnly = !Files.isWritable(nioPath),
            directoryTarget = dirTarget,
            posixPermissions = posixStr
          )

      val sizeOpt =
        if kind == EntryKind.Directory || dirTarget then None
        else Some(basic.size())

      Entry(
        name = nameStr,
        kind = kind,
        size = sizeOpt,
        modified = Option(basic.lastModifiedTime()).map(_.toInstant),
        attributes = attrs,
        linkTarget = linkDest
      )

    override def list(dir: VfsPath)(using Cancel): Iterator[Seq[Entry]] =
      val nioDir = toNioPath(dir)
      summon[Cancel].check()
      val dirStream = mapIoError(nioDir.toString) {
        if !Files.exists(nioDir, NOFOLLOW_LINKS) then
          throw VfsException(VfsError.NotFound(nioDir.toString))
        if !Files.isDirectory(nioDir) then
          throw VfsException(VfsError.NotDirectory(nioDir.toString))
        Files.newDirectoryStream(nioDir)
      }

      val cancelHook = summon[Cancel] match
        case token: CancelToken =>
          token.onCancel { () =>
            try dirStream.close()
            catch case _: Throwable => ()
          }
        case _ => (() => ()): AutoCloseable

      val rawIter = dirStream.iterator()
      new Iterator[Seq[Entry]]:
        private var finished = false
        private var prefetched = Option.empty[Seq[Entry]]

        private def closeStream(): Unit =
          if !finished then
            finished = true
            try cancelHook.close()
            catch case _: Throwable => ()
            try dirStream.close()
            catch case _: Throwable => ()

        private def fetchNextBatch(): Seq[Entry] =
          if finished then Nil
          else
            try
              summon[Cancel].check()
              val buf = mutable.ArrayBuffer.empty[Entry]
              while buf.length < batchChunkSize && rawIter.hasNext do
                summon[Cancel].check()
                val child = rawIter.next()
                try buf += inspectEntry(child)
                catch case _: NoSuchFileException | _: AccessDeniedException => ()
              if buf.isEmpty && !rawIter.hasNext then
                closeStream()
                Nil
              else
                if !rawIter.hasNext then closeStream()
                buf.toVector
            catch
              case t: Throwable =>
                closeStream()
                t match
                  case v: VfsException => throw v
                  case io: IOException =>
                    throw VfsException(VfsError.IoFailure(Option(io.getMessage).getOrElse(io.getClass.getSimpleName)), io)
                  case other => throw other

        override def hasNext: Boolean =
          if prefetched.isEmpty then prefetched = Some(fetchNextBatch())
          prefetched.exists(_.nonEmpty)

        override def next(): Seq[Entry] =
          if !hasNext then throw new NoSuchElementException("End of directory stream")
          val current = prefetched.get
          prefetched = None
          current

    override def stat(path: VfsPath)(using Cancel): Entry =
      summon[Cancel].check()
      val nio = toNioPath(path)
      mapIoError(nio.toString)(inspectEntry(nio))

    override def read(path: VfsPath)(using Cancel): ReadChannel =
      openRead(toNioPath(path), Seq(StandardOpenOption.READ))

    override def readForCopy(path: VfsPath)(using Cancel): ReadChannel =
      openRead(checkedOperationPath(path), Seq(StandardOpenOption.READ, NOFOLLOW_LINKS))

    private def openRead(nio: Path, options: Seq[OpenOption])(using Cancel): ReadChannel =
      summon[Cancel].check()
      val ch: SeekableByteChannel = mapIoError(nio.toString) {
        if Files.isDirectory(nio, NOFOLLOW_LINKS) then
          throw VfsException(VfsError.NotFound(nio.toString))
        Files.newByteChannel(nio, options*)
      }
      new ReadChannel:
        override def read(dst: ByteBuffer)(using Cancel): Int =
          summon[Cancel].check()
          mapIoError(nio.toString)(ch.read(dst))
        override def close(): Unit =
          try ch.close()
          catch case _: Throwable => ()

    override def write(path: VfsPath, mode: WriteMode)(using Cancel): WriteChannel =
      summon[Cancel].check()
      val nio = toNioPath(path)
      val options: Seq[OpenOption] = mode match
        case WriteMode.CreateNew => Seq(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        case WriteMode.Overwrite => Seq(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
        case WriteMode.Append    => Seq(StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE)
      val ch: SeekableByteChannel = mapIoError(nio.toString) {
        if Files.isDirectory(nio, NOFOLLOW_LINKS) then
          throw VfsException(VfsError.AlreadyExists(nio.toString))
        Files.newByteChannel(nio, options*)
      }
      new WriteChannel:
        override def write(src: ByteBuffer)(using Cancel): Int =
          summon[Cancel].check()
          mapIoError(nio.toString)(ch.write(src))
        override def close(): Unit =
          try ch.close()
          catch case _: Throwable => ()

    override def createDirectory(path: VfsPath)(using Cancel): Unit =
      summon[Cancel].check()
      val nio = toNioPath(path)
      mapIoError(nio.toString)(Files.createDirectory(nio))

    override def rename(from: VfsPath, to: VfsPath)(using Cancel): Unit =
      summon[Cancel].check()
      val src = toNioPath(from)
      val dst = toNioPath(to)
      mapIoError(dst.toString) {
        if !Files.exists(src, NOFOLLOW_LINKS) then
          throw VfsException(VfsError.NotFound(src.toString))
        if src != dst then Files.move(src, dst)
      }

    override def delete(path: VfsPath)(using Cancel): Unit =
      summon[Cancel].check()
      val nio = toNioPath(path)
      mapIoError(nio.toString)(Files.delete(nio))

    override def localPath(path: VfsPath): Option[Path] =
      try Some(toNioPath(path))
      catch case _: Throwable => None

    private def checkedOperationPath(path: VfsPath)(using Cancel): Path =
      summon[Cancel].check()
      val nio = toNioPath(path).toAbsolutePath.normalize()
      mapIoError(nio.toString) {
        Option(nio.getParent).foreach { parent =>
          if parent.toRealPath() != parent.toRealPath(NOFOLLOW_LINKS) then
            throw VfsException(VfsError.Unsupported("operation through a directory link"))
        }
        nio
      }

    override def operationPath(path: VfsPath)(using Cancel): VfsPath =
      val nio = checkedOperationPath(path)
      val identity = mapIoError(nio.toString) {
        if Files.exists(nio, NOFOLLOW_LINKS) then nio.toRealPath(NOFOLLOW_LINKS)
        else Option(nio.getParent).fold(nio)(_.toRealPath().resolve(nio.getFileName))
      }
      val location = Location.fromLocalPath(identity)
      if isWindows then VfsPath(location.path.segments.map(_.toLowerCase(Locale.ROOT))) else location.path

    override def operationEntry(path: VfsPath)(using Cancel): Entry =
      val nio = checkedOperationPath(path)
      mapIoError(nio.toString) {
        val entry = inspectEntry(nio)
        val redirects = entry.kind == EntryKind.Directory && Option(nio.getParent).exists { parent =>
          nio.toRealPath() != parent.toRealPath().resolve(nio.getFileName)
        }
        if redirects then entry.copy(kind = EntryKind.Symlink, attributes = entry.attributes.copy(directoryTarget = true))
        else entry
      }

    /** One directory read for all entries. `Files.walkFileTree` hands out the attributes Windows delivers with the
      * directory; asking for them per file opens every file, which takes minutes in large trees.
      */
    override def operationEntries(dir: VfsPath)(using Cancel): Vector[Entry] =
      summon[Cancel].check()
      val nio = toNioPath(dir).toAbsolutePath.normalize()
      mapIoError(nio.toString) {
        // What checkedOperationPath asks for each entry, once for the folder that holds them all.
        val real = nio.toRealPath()
        if real != nio.toRealPath(NOFOLLOW_LINKS) then
          throw VfsException(VfsError.Unsupported("operation through a directory link"))
        val found = Vector.newBuilder[Entry]
        Files.walkFileTree(nio, java.util.Set.of(), 1, new SimpleFileVisitor[Path]:
          override def visitFile(child: Path, attributes: BasicFileAttributes): FileVisitResult =
            summon[Cancel].check()
            if child == nio then throw new NotDirectoryException(nio.toString)
            try found += operationChild(child, attributes, real)
            catch case _: NoSuchFileException | _: AccessDeniedException => ()
            FileVisitResult.CONTINUE

          override def visitFileFailed(child: Path, error: IOException): FileVisitResult = error match
            case _: NoSuchFileException | _: AccessDeniedException if child != nio => FileVisitResult.CONTINUE
            case _                                                                 => throw error
        )
        found.result()
      }

    private def operationChild(child: Path, attributes: BasicFileAttributes, realParent: Path): Entry =
      val entry = attributes match
        case dos: DosFileAttributes if dos.isDirectory || dos.isRegularFile => dosEntry(child, dos)
        case _                                                              => inspectEntry(child)
      // A junction looks like a folder. If this cannot be told here, listing it fails and asks.
      val redirects = entry.kind == EntryKind.Directory &&
        (try child.toRealPath() != realParent.resolve(child.getFileName)
        catch case _: IOException => false)
      if redirects then entry.copy(kind = EntryKind.Symlink, attributes = entry.attributes.copy(directoryTarget = true))
      else entry

    /** The entry of a file or folder, from attributes already read. */
    private def dosEntry(path: Path, dos: DosFileAttributes): Entry =
      val name = path.getFileName.toString
      val kind = if dos.isDirectory then EntryKind.Directory else EntryKind.File
      Entry(
        name = name,
        kind = kind,
        size = Option.when(kind != EntryKind.Directory)(dos.size()),
        modified = Option(dos.lastModifiedTime()).map(_.toInstant),
        attributes = EntryAttributes(
          hidden = dos.isHidden || name.startsWith("."),
          readOnly = dos.isReadOnly,
          system = dos.isSystem,
          archive = dos.isArchive
        )
      )

    override def tryMove(from: VfsPath, to: VfsPath)(using Cancel): Boolean =
      val src = checkedOperationPath(from)
      val dst = checkedOperationPath(to)
      mapIoError(dst.toString) {
        if Files.getFileStore(src.getParent) != Files.getFileStore(dst.getParent) then false
        else
          Files.move(src, dst)
          true
      }

    override def commitCopy(from: VfsPath, to: VfsPath, replace: Boolean)(using Cancel): Unit =
      val src = checkedOperationPath(from)
      val dst = checkedOperationPath(to)
      mapIoError(dst.toString) {
        if replace && Files.exists(dst, NOFOLLOW_LINKS) && !Files.isRegularFile(dst, NOFOLLOW_LINKS) then
          throw VfsException(VfsError.AlreadyExists(dst.toString))
        if replace then Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING)
        else Files.move(src, dst)
      }

    override def preserveCopyMetadata(path: VfsPath, source: Entry)(using Cancel): Unit =
      source.modified.foreach { timestamp =>
        val nio = checkedOperationPath(path)
        mapIoError(nio.toString) {
          Files.setLastModifiedTime(nio, java.nio.file.attribute.FileTime.from(timestamp))
        }
      }

    override def createLink(path: VfsPath, target: String)(using Cancel): Unit =
      val nio = checkedOperationPath(path)
      mapIoError(nio.toString)(Files.createSymbolicLink(nio, Paths.get(target)))

    override def close(): Unit = ()
