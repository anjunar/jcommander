package com.anjunar.jcommander.spi.testkit

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue

import scala.collection.mutable

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*

/** Deterministic `AppThread` for headless tests (§3, §14): the thread that created it is the
  * Property-Graph owner thread, and background threads enqueue callbacks drained by `runAll()`.
  */
final class ManualAppThread(val ownerThread: Thread = Thread.currentThread()) extends AppThread:
  private val queue = new ConcurrentLinkedQueue[() => Unit]()

  override def isAppThread: Boolean =
    Thread.currentThread() eq ownerThread

  override def execute(task: () => Unit): Unit =
    queue.add(task)

  def pendingCount: Int = queue.size()

  def runAll(maxSteps: Int = 10000): Int =
    require(isAppThread, s"ManualAppThread.runAll must run on owner thread '${ownerThread.getName}'")
    var ran  = 0
    var next = queue.poll()
    while next != null && ran < maxSteps do
      next()
      ran += 1
      next = queue.poll()
    ran

/** Programmable `Interaction` test double recording shown messages and answering from queues. */
final class ScriptedInteraction extends Interaction:
  val errors: mutable.ArrayBuffer[(Message, Message)] = mutable.ArrayBuffer.empty
  val infos: mutable.ArrayBuffer[(Message, Message)]  = mutable.ArrayBuffer.empty
  val operationQuestions: mutable.ArrayBuffer[OperationQuestion] = mutable.ArrayBuffer.empty
  val operationAnswers: mutable.Queue[OperationDecision] = mutable.Queue.empty

  var nextConfirm: Boolean                       = true
  var nextText: Option[String]                   = None
  var nextVolume: Option[Location]               = None
  var nextFavorite: Option[FavoriteChoice]       = None
  var nextSettings: Option[SettingsEdit]         = None

  override def showError(title: Message, detail: Message): Unit =
    errors += (title -> detail)

  override def showInfo(title: Message, detail: Message): Unit =
    infos += (title -> detail)

  override def confirm(title: Message, prompt: Message): Boolean =
    nextConfirm

  override def askText(title: Message, prompt: Message, initial: String): Option[String] =
    nextText

  override def chooseVolume(title: Message, volumes: Seq[VolumeInfo]): Option[Location] =
    nextVolume.orElse(volumes.headOption.map(_.location))

  /** The servers the last root picker offered; `nextRootChoice` answers it when set. */
  var offeredServers: Seq[ServerInfo]    = Nil
  var nextRootChoice: Option[RootChoice] = None

  override def chooseRoot(
      panelId: String,
      current: Option[Location],
      volumes: Seq[VolumeInfo],
      servers: Seq[ServerInfo]
  ): Option[RootChoice] =
    offeredServers = servers
    nextRootChoice.orElse(super.chooseRoot(panelId, current, volumes, servers))

  override def chooseFavorite(favorites: Seq[(String, Location)]): Option[FavoriteChoice] =
    nextFavorite

  override def editSettings(current: SettingsEdit): Option[SettingsEdit] =
    nextSettings

  override def decideOperation(question: OperationQuestion): OperationDecision =
    operationQuestions += question
    operationAnswers.dequeueFirst(_ => true).getOrElse(OperationDecision(OperationAction.Abort))

  val hostKeyQuestions: mutable.ArrayBuffer[HostKeyQuestion] = mutable.ArrayBuffer.empty
  var nextHostKey: HostKeyDecision                          = HostKeyDecision.Reject
  val secretRequests: mutable.ArrayBuffer[SecretRequest]    = mutable.ArrayBuffer.empty
  val secretAnswers: mutable.Queue[SecretAnswer]            = mutable.Queue.empty

  override def trustHostKey(question: HostKeyQuestion): HostKeyDecision = synchronized {
    hostKeyQuestions += question
    nextHostKey
  }

  override def askSecret(request: SecretRequest): Option[SecretAnswer] = synchronized {
    secretRequests += request
    secretAnswers.dequeueFirst(_ => true)
  }

/** Thread-safe in-memory [[VfsProvider]] for core & presentation tests (§3, §14). */
final class MemoryVfsProvider(
    override val scheme: String = "file",
    val batchSize: Int = 64
) extends VfsProvider:

  private sealed trait NodeData:
    def modified: Instant
    def hidden: Boolean

  private final case class DirNode(
      children: mutable.LinkedHashMap[String, NodeData] = mutable.LinkedHashMap.empty,
      var modified: Instant = Instant.EPOCH,
      var hidden: Boolean = false
  ) extends NodeData

  private final case class FileNode(
      var bytes: Array[Byte],
      var modified: Instant = Instant.EPOCH,
      var hidden: Boolean = false
  ) extends NodeData

  private val lock = new AnyRef
  private val root = DirNode()

  def putDirectory(path: VfsPath, hidden: Boolean = false, modified: Instant = Instant.now()): Unit =
    lock.synchronized {
      var cur = root
      for seg <- path.segments do
        cur = cur.children.get(seg) match
          case Some(d: DirNode) => d
          case Some(_)          => throw VfsException(VfsError.NotDirectory(path.toString))
          case None             =>
            val created = DirNode(modified = modified)
            cur.children.put(seg, created)
            created
      cur.hidden = hidden
      cur.modified = modified
    }

  def putText(path: VfsPath, content: String, hidden: Boolean = false, modified: Instant = Instant.now()): Unit =
    putBytes(path, content.getBytes(UTF_8), hidden, modified)

  def putBytes(path: VfsPath, data: Array[Byte], hidden: Boolean = false, modified: Instant = Instant.now()): Unit =
    require(path.nonEmpty, "Cannot write file bytes at root path")
    lock.synchronized {
      path.parent.foreach(p => if p.nonEmpty then putDirectory(p, modified = modified))
      val dir  = resolveDir(path.parent.getOrElse(VfsPath.Root))
      val name = path.name.get
      dir.children.get(name) match
        case Some(_: DirNode) => throw VfsException(VfsError.AlreadyExists(path.toString))
        case _                => dir.children.put(name, FileNode(data.clone(), modified, hidden))
    }

  private def resolveNode(path: VfsPath): NodeData =
    var cur: NodeData = root
    for seg <- path.segments do
      cur match
        case d: DirNode =>
          cur = d.children.getOrElse(seg, throw VfsException(VfsError.NotFound(path.toString)))
        case _ =>
          throw VfsException(VfsError.NotDirectory(path.toString))
    cur

  private def resolveDir(path: VfsPath): DirNode =
    resolveNode(path) match
      case d: DirNode => d
      case _          => throw VfsException(VfsError.NotDirectory(path.toString))

  private def toEntry(name: String, node: NodeData): Entry = node match
    case d: DirNode =>
      val hidden = d.hidden || name.startsWith(".")
      Entry(name, EntryKind.Directory, None, Some(d.modified), EntryAttributes(hidden = hidden))
    case f: FileNode =>
      val hidden = f.hidden || name.startsWith(".")
      Entry(name, EntryKind.File, Some(f.bytes.length.toLong), Some(f.modified), EntryAttributes(hidden = hidden))

  private def validateSingleName(name: String): Unit =
    if name == null || name.isEmpty || name == "." || name == ".." || name.contains('/') || name.contains('\\') then
      throw VfsException(VfsError.InvalidName(String.valueOf(name)))

  override def open(rootRef: RootRef)(using Cancel): VfsSession =
    summon[Cancel].check()
    new VfsSession:
      override val capabilities: Set[VfsCapability] =
        Set(VfsCapability.Write, VfsCapability.Rename, VfsCapability.RandomAccess)

      override def list(dir: VfsPath)(using Cancel): Iterator[Seq[Entry]] =
        summon[Cancel].check()
        val all = lock.synchronized {
          val d = resolveDir(dir)
          d.children.iterator.map((n, nd) => toEntry(n, nd)).toVector
        }
        if all.isEmpty then Iterator.empty
        else
          all.grouped(math.max(1, batchSize)).map { chunk =>
            summon[Cancel].check()
            chunk
          }

      override def stat(path: VfsPath)(using Cancel): Entry =
        summon[Cancel].check()
        lock.synchronized {
          val node = resolveNode(path)
          toEntry(path.name.getOrElse("/"), node)
        }

      override def read(path: VfsPath)(using Cancel): ReadChannel =
        summon[Cancel].check()
        val snapshot = lock.synchronized {
          resolveNode(path) match
            case f: FileNode => f.bytes.clone()
            case _           => throw VfsException(VfsError.NotFound(path.toString))
        }
        new ReadChannel:
          private var pos    = 0
          private var closed = false
          override def read(dst: ByteBuffer)(using Cancel): Int =
            summon[Cancel].check()
            if closed then throw VfsException(VfsError.IoFailure("Channel closed"))
            if pos >= snapshot.length then -1
            else
              val n = math.min(dst.remaining(), snapshot.length - pos)
              dst.put(snapshot, pos, n)
              pos += n
              n
          override def close(): Unit = closed = true

      override def write(path: VfsPath, mode: WriteMode)(using Cancel): WriteChannel =
        summon[Cancel].check()
        if path.isEmpty then throw VfsException(VfsError.InvalidName("/"))
        val parentPath = path.parent.getOrElse(VfsPath.Root)
        val fileName   = path.name.get
        validateSingleName(fileName)
        val initial = lock.synchronized {
          val parentDir = resolveDir(parentPath)
          parentDir.children.get(fileName) match
            case Some(_: DirNode) =>
              throw VfsException(VfsError.AlreadyExists(path.toString))
            case Some(existing: FileNode) =>
              mode match
                case WriteMode.CreateNew => throw VfsException(VfsError.AlreadyExists(path.toString))
                case WriteMode.Overwrite => Array.emptyByteArray
                case WriteMode.Append    => existing.bytes.clone()
            case None =>
              Array.emptyByteArray
        }
        new WriteChannel:
          private val out    = new java.io.ByteArrayOutputStream()
          out.writeBytes(initial)
          private var closed = false
          override def write(src: ByteBuffer)(using Cancel): Int =
            summon[Cancel].check()
            if closed then throw VfsException(VfsError.IoFailure("Channel closed"))
            val n   = src.remaining()
            val arr = new Array[Byte](n)
            src.get(arr)
            out.writeBytes(arr)
            n
          override def close(): Unit =
            if !closed then
              closed = true
              lock.synchronized {
                val parentDir = resolveDir(parentPath)
                parentDir.children.put(fileName, FileNode(out.toByteArray, Instant.now()))
              }

      override def createDirectory(path: VfsPath)(using Cancel): Unit =
        summon[Cancel].check()
        if path.isEmpty then throw VfsException(VfsError.AlreadyExists("/"))
        val parentPath = path.parent.getOrElse(VfsPath.Root)
        val name       = path.name.get
        validateSingleName(name)
        lock.synchronized {
          val parentDir = resolveDir(parentPath)
          if parentDir.children.contains(name) then
            throw VfsException(VfsError.AlreadyExists(path.toString))
          parentDir.children.put(name, DirNode(modified = Instant.now()))
        }

      override def rename(from: VfsPath, to: VfsPath)(using Cancel): Unit =
        summon[Cancel].check()
        if from.isEmpty || to.isEmpty then throw VfsException(VfsError.InvalidName("/"))
        lock.synchronized {
          val srcDir  = resolveDir(from.parent.getOrElse(VfsPath.Root))
          val dstDir  = resolveDir(to.parent.getOrElse(VfsPath.Root))
          val srcName = from.name.get
          val dstName = to.name.get
          validateSingleName(dstName)
          val node = srcDir.children.getOrElse(srcName, throw VfsException(VfsError.NotFound(from.toString)))
          if (srcDir eq dstDir) && srcName == dstName then ()
          else if dstDir.children.contains(dstName) then
            throw VfsException(VfsError.AlreadyExists(to.toString))
          else
            srcDir.children.remove(srcName)
            dstDir.children.put(dstName, node)
        }

      // A finished copy replaces an existing file in one step, like a rename over it.
      override def commitCopy(from: VfsPath, to: VfsPath, replace: Boolean)(using Cancel): Unit =
        lock.synchronized {
          if replace && to.nonEmpty then
            val dstDir = resolveDir(to.parent.getOrElse(VfsPath.Root))
            dstDir.children.get(to.name.get) match
              case Some(_: DirNode) => throw VfsException(VfsError.AlreadyExists(to.toString))
              case _                => dstDir.children.remove(to.name.get)
          rename(from, to)
        }

      override def delete(path: VfsPath)(using Cancel): Unit =
        summon[Cancel].check()
        if path.isEmpty then throw VfsException(VfsError.AccessDenied("/"))
        lock.synchronized {
          val parentDir = resolveDir(path.parent.getOrElse(VfsPath.Root))
          val name      = path.name.get
          parentDir.children.get(name) match
            case None =>
              throw VfsException(VfsError.NotFound(path.toString))
            case Some(d: DirNode) if d.children.nonEmpty =>
              throw VfsException(VfsError.DirectoryNotEmpty(path.toString))
            case Some(_) =>
              parentDir.children.remove(name)
        }

      override def localPath(path: VfsPath): Option[Path] = None

      override def openRandom(path: VfsPath)(using Cancel): Option[RandomReadChannel] =
        summon[Cancel].check()
        val snapshot = lock.synchronized {
          resolveNode(path) match
            case f: FileNode => f.bytes.clone()
            case _           => throw VfsException(VfsError.NotFound(path.toString))
        }
        Some(new RandomReadChannel:
          override def size: Long = snapshot.length.toLong
          override def read(position: Long, dst: ByteBuffer)(using Cancel): Int =
            if position >= snapshot.length then -1
            else
              val n = math.min(dst.remaining().toLong, snapshot.length - position).toInt
              dst.put(snapshot, position.toInt, n)
              n
          override def close(): Unit = ()
        )

      override def close(): Unit = ()
