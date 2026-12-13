package com.anjunar.jcommander.vfs.smb

import java.time.Instant
import scala.collection.mutable

import com.anjunar.jcommander.domain.Cancel

/** An SMB server in memory with the answers of a Windows share: missing parents, collisions, folders that are not
  * empty. `failNext` lets the next share operations fail as the network or the server would.
  */
private[smb] final class MemorySmbServer(shareNames: String*) extends SmbServer:
  private sealed trait Node:
    var modified: Instant
  private final class Dir(var modified: Instant = Instant.parse("2026-01-01T00:00:00Z")) extends Node:
    val children = mutable.TreeMap.empty[String, Node]
  private final class Data(var bytes: Array[Byte] = Array.emptyByteArray, var modified: Instant = Instant.now()) extends Node

  private val roots = mutable.Map.from(shareNames.map(_ -> new Dir()))

  val failNext  = mutable.Queue.empty[SmbStatus]
  @volatile var resets = 0
  @volatile var closed = false

  override def share(name: String)(using Cancel): SmbShare = synchronized {
    roots.get(name) match
      case Some(root) => new MemoryShare(root)
      case None       => throw new SmbFailure(SmbStatus.NotFound, s"no share $name")
  }

  override def reset(): Unit = synchronized(resets += 1)

  override def close(): Unit = synchronized { closed = true }

  def fileBytes(share: String, path: String): Option[Array[Byte]] = synchronized {
    find(roots(share), path).collect { case d: Data => d.bytes.clone() }
  }

  private def parts(path: String): Vector[String] = path.split('\\').toVector.filter(_.nonEmpty)

  private def find(root: Dir, path: String): Option[Node] =
    parts(path).foldLeft(Option[Node](root)) {
      case (Some(d: Dir), name) => d.children.get(name)
      case _                    => None
    }

  private final class MemoryShare(root: Dir) extends SmbShare:
    private def fail(status: SmbStatus, path: String) = throw new SmbFailure(status, s"$status: $path")

    private def step(): Unit = MemorySmbServer.this.synchronized {
      if failNext.nonEmpty then
        val status = failNext.dequeue()
        fail(status, "injected")
    }

    private def node(path: String): Node = find(root, path).getOrElse(fail(SmbStatus.NotFound, path))

    private def parentOf(path: String): (Dir, String) =
      val all = parts(path)
      if all.isEmpty then fail(SmbStatus.InvalidName, path)
      find(root, all.init.mkString("\\")) match
        case Some(d: Dir) => (d, all.last)
        case Some(_)      => fail(SmbStatus.NotDirectory, path)
        case None         => fail(SmbStatus.NotFound, path)

    private def infoOf(name: String, n: Node): SmbInfo = n match
      case d: Dir  => SmbInfo(name, directory = true, 0L, Some(d.modified))
      case f: Data => SmbInfo(name, directory = false, f.bytes.length.toLong, Some(f.modified), hidden = name.startsWith("."))

    override def list(dir: String): Vector[SmbInfo] = MemorySmbServer.this.synchronized {
      step()
      node(dir) match
        case d: Dir => d.children.toVector.map((name, n) => infoOf(name, n))
        case _      => fail(SmbStatus.NotDirectory, dir)
    }

    override def info(path: String): SmbInfo = MemorySmbServer.this.synchronized {
      step()
      infoOf(parts(path).lastOption.getOrElse(""), node(path))
    }

    override def open(path: String, mode: SmbOpen): SmbFile = MemorySmbServer.this.synchronized {
      step()
      val (parent, name) = parentOf(path)
      val data = (parent.children.get(name), mode) match
        case (Some(_: Dir), _)                 => fail(SmbStatus.Exists, path)
        case (Some(_), SmbOpen.CreateNew)      => fail(SmbStatus.Exists, path)
        case (None, SmbOpen.Read)              => fail(SmbStatus.NotFound, path)
        case (Some(d: Data), SmbOpen.Overwrite) =>
          d.bytes = Array.emptyByteArray
          d
        case (Some(d: Data), _) => d
        case (None, _) =>
          val created = new Data()
          parent.children(name) = created
          created
      new SmbFile:
        override def size: Long = MemorySmbServer.this.synchronized(data.bytes.length.toLong)
        override def read(position: Long, buffer: Array[Byte], offset: Int, length: Int): Int = MemorySmbServer.this.synchronized {
          step()
          if position >= data.bytes.length then -1
          else
            val n = math.min(length.toLong, data.bytes.length - position).toInt
            System.arraycopy(data.bytes, position.toInt, buffer, offset, n)
            n
        }
        override def write(position: Long, buffer: Array[Byte], offset: Int, length: Int): Unit = MemorySmbServer.this.synchronized {
          step()
          val end = position.toInt + length
          if end > data.bytes.length then data.bytes = java.util.Arrays.copyOf(data.bytes, end)
          System.arraycopy(buffer, offset, data.bytes, position.toInt, length)
          data.modified = Instant.now()
        }
        override def close(): Unit = ()
    }

    override def mkdir(path: String): Unit = MemorySmbServer.this.synchronized {
      step()
      val (parent, name) = parentOf(path)
      if parent.children.contains(name) then fail(SmbStatus.Exists, path)
      parent.children(name) = new Dir(Instant.now())
    }

    override def rename(from: String, to: String, replace: Boolean): Unit = MemorySmbServer.this.synchronized {
      step()
      val (fromParent, fromName) = parentOf(from)
      val moving                 = fromParent.children.getOrElse(fromName, fail(SmbStatus.NotFound, from))
      val (toParent, toName)     = parentOf(to)
      toParent.children.get(toName) match
        case Some(_) if !replace  => fail(SmbStatus.Exists, to)
        case Some(_: Dir)         => fail(SmbStatus.AccessDenied, to)
        case _                    => ()
      fromParent.children.remove(fromName)
      toParent.children(toName) = moving
    }

    override def deleteFile(path: String): Unit = MemorySmbServer.this.synchronized {
      step()
      val (parent, name) = parentOf(path)
      parent.children.get(name) match
        case Some(_: Data) => parent.children.remove(name)
        case Some(_)       => fail(SmbStatus.AccessDenied, path)
        case None          => fail(SmbStatus.NotFound, path)
    }

    override def deleteDirectory(path: String): Unit = MemorySmbServer.this.synchronized {
      step()
      val (parent, name) = parentOf(path)
      parent.children.get(name) match
        case Some(d: Dir) if d.children.nonEmpty => fail(SmbStatus.NotEmpty, path)
        case Some(_: Dir)                        => parent.children.remove(name)
        case Some(_)                             => fail(SmbStatus.NotDirectory, path)
        case None                                => fail(SmbStatus.NotFound, path)
    }

    override def setModified(path: String, time: Instant): Unit = MemorySmbServer.this.synchronized {
      step()
      node(path).modified = time
    }
