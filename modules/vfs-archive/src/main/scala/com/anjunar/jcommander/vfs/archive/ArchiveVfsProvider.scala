package com.anjunar.jcommander.vfs.archive

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import scala.collection.mutable
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.Instance

/** `archive` provider (§4.4) for `RootRef.Archive(container)`. The container is reached through
  * [[ContainerAccess]], so archives inside archives or on SFTP need no special handling. Formats
  * sit behind [[ArchiveBackend]]s chosen by priority; the Zip-Slip check and implied directories
  * live here, once, for all formats (§12.6).
  *
  * Writable formats (ZIP, 7z, RAR 5, tar, tar.gz) buffer changes in the session and rewrite the container on
  * `sync()` and on `close()`; containers that are temporary copies (nested or remote) stay
  * read-only.
  */
@ApplicationScoped
class ArchiveVfsProvider(
    containers: ContainerAccess,
    directories: AppDirectories,
    backendInstances: Instance[ArchiveBackend],
    interaction: Interaction
) extends VfsProvider:

  private var fixedBackends: Seq[ArchiveBackend] | Null = null

  /** Without CDI (tests, tools): an explicit backend list, e.g. [[ArchiveBackends.defaults]]. */
  def this(containers: ContainerAccess, directories: AppDirectories, backends: Seq[ArchiveBackend], interaction: Interaction) =
    this(containers, directories, null.asInstanceOf[Instance[ArchiveBackend]], interaction)
    fixedBackends = backends

  override val scheme: String = ArchiveVfsProvider.Scheme

  private lazy val backends: Vector[ArchiveBackend] =
    val all =
      if fixedBackends != null then fixedBackends.nn.toVector
      else if backendInstances == null then Vector.empty
      else backendInstances.iterator.toVector
    all.sortBy(b => -b.priority)

  override def detectsContainer(name: String, head: Array[Byte]): Boolean =
    val safeHead = Option(head).getOrElse(Array.emptyByteArray)
    backends.exists(b => try b.accepts(name, safeHead) catch case NonFatal(_) => false)

  /** Backend for a container: the highest priority among those accepting name and head; when none
    * does, the highest priority among signature matches (URIs typed by hand).
    */
  private[archive] def chooseBackend(name: String, head: Array[Byte]): Option[ArchiveBackend] =
    backends.find(_.accepts(name, head)).orElse(backends.find(_.matchesSignature(head)))

  /** The passwords of the archives opened so far. They are kept until the application ends, since a
    * session is closed whenever nobody uses it for a while, and never stored.
    */
  private val passwords = new ConcurrentHashMap[Location, ArchivePasswords]

  private def passwordsOf(container: Location): ArchivePasswords =
    passwords.computeIfAbsent(container, _ => new PromptedPasswords(container.name, interaction))

  override def open(root: RootRef)(using Cancel): VfsSession =
    summon[Cancel].check()
    root match
      case RootRef.Archive(container) =>
        val local = containers.openLocal(container)
        try
          summon[Cancel].check()
          val name = container.name
          val head = ArchiveIo.mapErrors(name)(ArchiveIo.readHead(local.path))
          val backend = chooseBackend(name, head).getOrElse(
            throw VfsException(VfsError.Unsupported(s"archive format of $name"))
          )
          val generation = openGeneration(backend, local.path, name, passwordsOf(container))
          val root       = buildIndex(generation, name)
          new ArchiveSession(container, local, backend, generation, root)
        catch
          case e: Throwable =>
            try local.close()
            catch case NonFatal(_) => ()
            throw e
      case other =>
        throw VfsException(VfsError.Unsupported(s"ArchiveVfsProvider cannot open $other"))

  /** An opened archive handle shared by the session and its open channels; closed with the last. */
  private final class Generation(val handle: ArchiveHandle):
    private var refs = 1

    def acquire(): Unit = synchronized { refs += 1 }

    def release(): Unit =
      val last = synchronized {
        refs -= 1
        refs == 0
      }
      if last then
        try handle.close()
        catch case NonFatal(_) => ()

  private def openGeneration(backend: ArchiveBackend, file: Path, name: String, passwords: ArchivePasswords)(using Cancel): Generation =
    new Generation(ArchiveIo.mapErrors(name)(backend.open(file, passwords)))

  private def buildIndex(gen: Generation, name: String)(using Cancel): DirNode =
    try ArchiveIo.mapErrors(name)(ArchiveIndex.build(gen.handle.items).root)
    catch
      case e: Throwable =>
        gen.release()
        throw e

  private final class ArchiveSession(
      container: Location,
      local: LocalFile,
      backend: ArchiveBackend,
      initialGeneration: Generation,
      initialRoot: DirNode
  ) extends VfsSession:
    private val lock        = new AnyRef
    private val displayName = container.name
    private var generation  = initialGeneration
    private var root        = initialRoot
    private var dirty       = false
    private var closed      = false
    private var spoolDir    = Option.empty[Path]

    private val writable: Boolean =
      generation.handle.canWrite && !local.temporary && {
        val file = local.path
        Files.isWritable(file) && Option(file.toAbsolutePath.getParent).exists(Files.isWritable(_))
      }

    override val capabilities: Set[VfsCapability] =
      val random = if generation.handle.randomAccess then Set(VfsCapability.RandomAccess) else Set.empty
      if writable then random ++ Set(VfsCapability.Write, VfsCapability.Rename) else random

    private def mapped[A](body: => A): A = ArchiveIo.mapErrors(displayName)(body)

    private def target(path: VfsPath): String = s"$displayName!$path"

    // --- lookup ---------------------------------------------------------------------------

    private def ensureOpen(): Unit =
      if closed then throw VfsException(VfsError.IoFailure(s"$displayName: session closed"))

    private def node(path: VfsPath): Node =
      ensureOpen()
      ArchiveIndex.lookup(root, path.segments).getOrElse(throw VfsException(VfsError.NotFound(target(path))))

    private def directory(path: VfsPath): DirNode =
      node(path) match
        case d: DirNode => d
        case _          => throw VfsException(VfsError.NotDirectory(target(path)))

    private def toEntry(name: String, n: Node): Entry = n match
      case d: DirNode =>
        Entry(name, EntryKind.Directory, None, d.modified, EntryAttributes(hidden = d.hidden || name.startsWith(".")))
      case f: FileNode =>
        val attrs = f.attributes.copy(hidden = f.attributes.hidden || name.startsWith("."))
        Entry(name, f.kind, Some(f.size), f.modified, attrs, f.linkTarget)

    /** Follows symbolic links inside the archive (relative to the link, never out of it). */
    private def resolveFile(path: VfsPath): FileNode =
      var current = path
      var hops    = 0
      var result  = Option.empty[FileNode]
      while result.isEmpty do
        node(current) match
          case f: FileNode if f.kind == EntryKind.Symlink =>
            hops += 1
            val next = f.linkTarget.filter(_ => hops <= 8).flatMap { link =>
              if link.startsWith("/") || link.startsWith("\\") then None
              else
                val base = current.parent.getOrElse(VfsPath.Root).segments
                val combined = (base ++ link.replace('\\', '/').split('/').toVector).filter(s => s.nonEmpty && s != ".")
                val stack    = mutable.ArrayBuffer.empty[String]
                var escaped  = false
                combined.foreach {
                  case ".." => if stack.isEmpty then escaped = true else stack.remove(stack.length - 1)
                  case seg  => stack += seg
                }
                if escaped then None else Some(VfsPath(stack.toVector))
            }
            current = next.getOrElse(throw VfsException(VfsError.NotFound(target(path))))
          case f: FileNode => result = Some(f)
          case _: DirNode  => throw VfsException(VfsError.NotFound(target(path)))
      result.get

    // --- reading --------------------------------------------------------------------------

    override def list(dir: VfsPath)(using Cancel): Iterator[Seq[Entry]] =
      summon[Cancel].check()
      val entries = lock.synchronized {
        directory(dir).children.iterator.map((name, n) => toEntry(name, n)).toVector
      }
      entries.grouped(ArchiveVfsProvider.BatchSize).map { batch =>
        summon[Cancel].check()
        batch
      }

    override def stat(path: VfsPath)(using Cancel): Entry =
      summon[Cancel].check()
      lock.synchronized {
        if path.isEmpty then
          ensureOpen()
          Entry(displayName, EntryKind.Directory, None, root.modified)
        else toEntry(path.name.get, node(path))
      }

    override def read(path: VfsPath)(using Cancel): ReadChannel =
      summon[Cancel].check()
      val (content, gen) = lock.synchronized {
        val file = resolveFile(path)
        file.content match
          case NodeContent.Original(item) =>
            generation.acquire()
            (file.content, Some(generation))
          case spooled => (spooled, None)
      }
      content match
        case NodeContent.Spooled(file) =>
          val in = mapped(Files.newInputStream(file))
          new ArchiveIo.StreamReadChannel(in, target(path))
        case NodeContent.Original(item) =>
          val g = gen.get
          try
            if item.encrypted && !g.handle.decrypts then throw VfsException(VfsError.Unsupported(s"encrypted entry ${target(path)}"))
            val in = mapped(g.handle.open(item))
            new ArchiveIo.StreamReadChannel(in, target(path), () => g.release())
          catch
            case e: Throwable =>
              g.release()
              throw e

    override def openRandom(path: VfsPath)(using Cancel): Option[RandomReadChannel] =
      summon[Cancel].check()
      val (content, gen) = lock.synchronized {
        val file = resolveFile(path)
        file.content match
          case NodeContent.Original(_) =>
            generation.acquire()
            (file.content, Some(generation))
          case spooled => (spooled, None)
      }
      content match
        case NodeContent.Spooled(file) =>
          Some(new ArchiveIo.FileRandomChannel(file, target(path)))
        case NodeContent.Original(item) =>
          val g = gen.get
          val channel =
            try if item.encrypted then None else mapped(g.handle.openRandom(item))
            catch
              case e: Throwable =>
                g.release()
                throw e
          channel match
            case None =>
              g.release()
              None
            case Some(ch) =>
              Some(new RandomReadChannel:
                private var released = false
                override def size: Long = ch.size
                override def read(position: Long, dst: ByteBuffer)(using Cancel): Int = ch.read(position, dst)
                override def close(): Unit =
                  try ch.close()
                  finally
                    synchronized {
                      if !released then
                        released = true
                        g.release()
                    }
              )

    override def localPath(path: VfsPath): Option[Path] = None

    // --- writing --------------------------------------------------------------------------

    private def requireWritable(operation: String): Unit =
      if !writable then throw VfsException(VfsError.Unsupported(s"$operation in ${displayName}"))

    private def checkName(path: VfsPath): String =
      val name = path.name.getOrElse(throw VfsException(VfsError.InvalidName("/")))
      if !ArchivePaths.validName(name) then throw VfsException(VfsError.InvalidName(name))
      name

    private def parentOf(path: VfsPath): DirNode =
      directory(path.parent.getOrElse(VfsPath.Root))

    private def newSpoolFile(): Path =
      val dir = spoolDir.getOrElse {
        val created = mapped(Files.createTempDirectory(directories.cacheDirectory, "jc-archive-"))
        spoolDir = Some(created)
        created
      }
      mapped(Files.createTempFile(dir, "w-", ".bin"))

    private def discard(n: Node): Unit = n match
      case f: FileNode =>
        f.content match
          case NodeContent.Spooled(file) =>
            try Files.deleteIfExists(file)
            catch case NonFatal(_) => ()
          case _ => ()
      case d: DirNode => d.children.valuesIterator.foreach(discard)

    override def write(path: VfsPath, mode: WriteMode)(using Cancel): WriteChannel =
      summon[Cancel].check()
      requireWritable("write")
      val name = checkName(path)
      val (spool, initial) = lock.synchronized {
        val parent = parentOf(path)
        val existing = parent.children.get(name) match
          case Some(_: DirNode) => throw VfsException(VfsError.AlreadyExists(target(path)))
          case Some(_: FileNode) if mode == WriteMode.CreateNew =>
            throw VfsException(VfsError.AlreadyExists(target(path)))
          case other => other
        val initial: Option[(NodeContent, Option[Generation])] = (mode, existing) match
          case (WriteMode.Append, Some(f: FileNode)) =>
            f.content match
              case NodeContent.Original(_) =>
                generation.acquire()
                Some((f.content, Some(generation)))
              case spooled => Some((spooled, None))
          case _ => None
        (newSpoolFile(), initial)
      }
      try
        initial.foreach { (content, gen) =>
          try
            val in = content match
              case NodeContent.Spooled(file)  => mapped(Files.newInputStream(file))
              case NodeContent.Original(item) => mapped(gen.get.handle.open(item))
            try
              val out = mapped(Files.newOutputStream(spool))
              try mapped(ArchiveIo.copy(in, out))
              finally out.close()
            finally in.close()
          finally gen.foreach(_.release())
        }
        val ch = mapped(FileChannel.open(spool, StandardOpenOption.WRITE, StandardOpenOption.APPEND))
        new SpoolWriteChannel(path, name, mode, spool, ch)
      catch
        case e: Throwable =>
          try Files.deleteIfExists(spool)
          catch case NonFatal(_) => ()
          throw e

    private final class SpoolWriteChannel(path: VfsPath, name: String, mode: WriteMode, spool: Path, ch: FileChannel)
        extends WriteChannel:
      private var done = false

      override def write(src: ByteBuffer)(using Cancel): Int =
        summon[Cancel].check()
        if done then throw VfsException(VfsError.IoFailure(s"${target(path)}: channel closed"))
        mapped(ch.write(src))

      override def close(): Unit =
        if !done then
          done = true
          val size =
            try mapped(ch.size())
            finally ch.close()
          lock.synchronized {
            try
              ensureOpen()
              val parent = parentOf(path)
              parent.children.get(name) match
                case Some(_: DirNode) => throw VfsException(VfsError.AlreadyExists(target(path)))
                case Some(old: FileNode) =>
                  if mode == WriteMode.CreateNew then throw VfsException(VfsError.AlreadyExists(target(path)))
                  discard(old)
                case None => ()
              parent.children.put(
                name,
                new FileNode(Some(Instant.now()), size, NodeContent.Spooled(spool), EntryKind.File, None, EntryAttributes())
              )
              dirty = true
            catch
              case e: Throwable =>
                try Files.deleteIfExists(spool)
                catch case NonFatal(_) => ()
                throw e
          }

    override def createDirectory(path: VfsPath)(using Cancel): Unit =
      summon[Cancel].check()
      requireWritable("create directory")
      if path.isEmpty then throw VfsException(VfsError.AlreadyExists(target(path)))
      val name = checkName(path)
      lock.synchronized {
        val parent = parentOf(path)
        if parent.children.contains(name) then throw VfsException(VfsError.AlreadyExists(target(path)))
        parent.children.put(name, new DirNode(Some(Instant.now())))
        dirty = true
      }

    override def rename(from: VfsPath, to: VfsPath)(using Cancel): Unit =
      summon[Cancel].check()
      requireWritable("rename")
      if from.isEmpty || to.isEmpty then throw VfsException(VfsError.InvalidName("/"))
      val newName = checkName(to)
      lock.synchronized {
        val srcParent = parentOf(from)
        val srcName   = from.name.get
        val moving    = srcParent.children.getOrElse(srcName, throw VfsException(VfsError.NotFound(target(from))))
        if from != to then
          if moving.isInstanceOf[DirNode] && to.startsWith(from) then
            throw VfsException(VfsError.WithinSource(target(to)))
          val dstParent = parentOf(to)
          if dstParent.children.contains(newName) then throw VfsException(VfsError.AlreadyExists(target(to)))
          srcParent.children.remove(srcName)
          dstParent.children.put(newName, moving)
          dirty = true
      }

    override def delete(path: VfsPath)(using Cancel): Unit =
      summon[Cancel].check()
      requireWritable("delete")
      if path.isEmpty then throw VfsException(VfsError.AccessDenied(target(path)))
      lock.synchronized {
        val parent = parentOf(path)
        val name   = path.name.get
        parent.children.get(name) match
          case None => throw VfsException(VfsError.NotFound(target(path)))
          case Some(d: DirNode) if d.children.nonEmpty =>
            throw VfsException(VfsError.DirectoryNotEmpty(target(path)))
          case Some(n) =>
            parent.children.remove(name)
            discard(n)
            dirty = true
      }

    override def commitCopy(from: VfsPath, to: VfsPath, replace: Boolean)(using Cancel): Unit =
      summon[Cancel].check()
      requireWritable("rename")
      if from.isEmpty || to.isEmpty then throw VfsException(VfsError.InvalidName("/"))
      lock.synchronized {
        if replace && from != to then
          val dstParent = parentOf(to)
          dstParent.children.get(checkName(to)) match
            case Some(_: DirNode)   => throw VfsException(VfsError.AlreadyExists(target(to)))
            case Some(f: FileNode) =>
              if !parentOf(from).children.contains(from.name.get) then throw VfsException(VfsError.NotFound(target(from)))
              dstParent.children.remove(to.name.get)
              discard(f)
              dirty = true
            case None => ()
        rename(from, to)
      }

    override def preserveCopyMetadata(path: VfsPath, source: Entry)(using Cancel): Unit =
      if writable then
        lock.synchronized {
          source.modified.foreach { time =>
            node(path).modified = Some(time)
            dirty = true
          }
        }

    // --- durability -----------------------------------------------------------------------

    /** Collects the tree in pre-order: every directory before its contents. */
    private def plan(): Vector[PlannedEntry] =
      val out = Vector.newBuilder[PlannedEntry]
      def walk(prefix: String, dir: DirNode): Unit =
        dir.children.foreach { (name, n) =>
          val full = if prefix.isEmpty then name else s"$prefix/$name"
          n match
            case d: DirNode =>
              out += PlannedEntry(full, d.modified, PlannedContent.Directory)
              walk(full, d)
            case f: FileNode =>
              f.content match
                case NodeContent.Original(item) => out += PlannedEntry(full, f.modified, PlannedContent.Original(item))
                case NodeContent.Spooled(file)  => out += PlannedEntry(full, f.modified, PlannedContent.Spooled(file, f.size))
        }
      walk("", root)
      out.result()

    override def sync()(using Cancel): Unit =
      lock.synchronized {
        if dirty && !closed then
          summon[Cancel].check()
          val entries = plan()
          val file    = local.path.toAbsolutePath
          val tmp     = file.resolveSibling(s".${file.getFileName}.${UUID.randomUUID().toString.take(8)}.jctmp")
          try
            mapped(generation.handle.rewrite(tmp, entries))
            mapped(ArchiveVfsProvider.replace(tmp, file))
          catch
            case e: Throwable =>
              try Files.deleteIfExists(tmp)
              catch case NonFatal(_) => ()
              throw e
          // The container now holds everything: index the new file and drop the buffers.
          val previous = generation
          val fresh    = openGeneration(backend, local.path, displayName, passwordsOf(container))(using Cancel.Uncancelled)
          root = buildIndex(fresh, displayName)(using Cancel.Uncancelled)
          generation = fresh
          previous.release()
          dirty = false
          entries.foreach {
            case PlannedEntry(_, _, PlannedContent.Spooled(spooled, _)) =>
              try Files.deleteIfExists(spooled)
              catch case NonFatal(_) => ()
            case _ => ()
          }
      }

    override def close(): Unit =
      val failure =
        try
          if writable then sync()(using Cancel.Uncancelled)
          None
        catch case NonFatal(e) => Some(e)
      lock.synchronized {
        if !closed then
          closed = true
          generation.release()
          spoolDir.foreach(ArchiveIo.deleteTree)
          try local.close()
          catch case NonFatal(_) => ()
      }
      failure.foreach(e => throw e)

object ArchiveVfsProvider:
  val Scheme: String = "archive"

  /** Entries per `list` batch (§4.2). */
  val BatchSize: Int = 256

  /** Replaces `target` with `fresh`. Windows refuses to replace a file that open channels still
    * read; then the old file is moved aside first (allowed, since NIO opens with share-delete) and
    * removed afterwards; readers keep seeing the old content.
    */
  private[archive] def replace(fresh: Path, target: Path): Unit =
    try Files.move(fresh, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    catch
      case _: AtomicMoveNotSupportedException =>
        Files.move(fresh, target, StandardCopyOption.REPLACE_EXISTING)
      case _: IOException if Files.exists(target) =>
        val aside = target.resolveSibling(s".${target.getFileName}.${UUID.randomUUID().toString.take(8)}.jcold")
        Files.move(target, aside, StandardCopyOption.ATOMIC_MOVE)
        try Files.move(fresh, target, StandardCopyOption.ATOMIC_MOVE)
        catch
          case e: Throwable =>
            Files.move(aside, target, StandardCopyOption.ATOMIC_MOVE)
            throw e
        try Files.deleteIfExists(aside)
        catch case NonFatal(_) => aside.toFile.deleteOnExit()
