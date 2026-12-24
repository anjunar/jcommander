package com.anjunar.jcommander.core

import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID
import scala.util.Using
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.domain.OperationAction.*
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

@ApplicationScoped
class StreamOperationEngine(mounts: MountManager, trash: TrashService) extends OperationEngine, FileOperationPlan:
  override def supports(request: OperationRequest): Option[Int] = Some(0)

  override def run(request: OperationRequest, emit: OperationEvent => Unit, control: OperationControl): Unit =
    runWith(request, emit, control, None)

  override def runWith(
      request: OperationRequest,
      emit: OperationEvent => Unit,
      control: OperationControl,
      transfer: Option[LocalFileTransfer]
  ): Unit =
    new Operation(emit, control, transfer).execute(request)

  private final class Operation(
      emit: OperationEvent => Unit,
      control: OperationControl,
      localTransfer: Option[LocalFileTransfer]
  ):
    private given Cancel = control
    private var progress = OperationProgress()
    private var counted = OperationCount()
    // Synchronizing has decided beforehand: a file found at the target is replaced, a folder merged.
    private var replaceFound = false

    private final case class Tree(location: Location, entry: Entry, children: Vector[Tree], complete: Boolean):
      val items: Long = 1L + children.map(_.items).sum
      val bytes: Long = entry.size.getOrElse(0L) + children.map(_.bytes).sum

    private final case class Destination(location: Location, replace: Boolean = false, merge: Boolean = false)

    def execute(request: OperationRequest): Unit = request match
      case OperationRequest.Transfer(sources, directory, move, asName) =>
        require(asName.isEmpty || sources.size == 1, "A new name requires exactly one source")
        val roots = scanRoots(sources)
        roots.foreach { tree =>
          val target = OperationRequest.child(directory, asName.getOrElse(tree.location.name))
          // A folder merged into one found there does not stand whole at the target: no way back.
          transferTo(tree, target, move).filter(dest => move && !dest.merge).foreach { dest =>
            emit(OperationEvent.Relocated(tree.location, dest.location))
          }
        }
      case OperationRequest.Rename(source, name) =>
        val parent = source.parent.getOrElse(throw VfsException(VfsError.Unsupported("rename root")))
        val target = OperationRequest.child(parent, name)
        val roots = scanRoots(Vector(source), recursive = false)
        if source != target then
          roots.foreach(tree => renameTo(tree, target).foreach(to => emit(OperationEvent.Relocated(source, to))))
      case OperationRequest.Create(directory, name, folder) =>
        val target = OperationRequest.child(directory, name)
        scanned(1L, 0L)
        if recover(target) {
            session(target) { provider =>
              provider.operationPath(target.path)
              if folder then provider.createDirectory(target.path)
              else Using.resource(provider.write(target.path, WriteMode.CreateNew))(_ => ())
            }
          }.isDefined
        then
          changed(target, ChangeKind.Created)
          completed(target)
        else skipped(target, 1)
      case OperationRequest.Remove(sources, useTrash) =>
        val roots = scanRoots(sources)
        roots.foreach { tree =>
          if useTrash then recycle(tree) else remove(tree)
        }
      case OperationRequest.Sync(copies, removals, useTrash) =>
        val wanted = copies.flatMap((from, to) => scan(from, recursive = true).map(_ -> to))
        val doomed = removals.distinct.flatMap(scan(_, recursive = true))
        scanned(
          wanted.map(_._1.items).sum + doomed.map(_.items).sum + progress.skipped,
          wanted.map(_._1.bytes).sum
        )
        replaceFound = true
        wanted.foreach((tree, target) => transfer(tree, target, move = false))
        doomed.foreach(tree => if useTrash then recycle(tree) else remove(tree))
      case OperationRequest.Relocate(moves, _) =>
        relocate(moves.filter((from, to) => from != to))
      case OperationRequest.Restore(entries) =>
        scanned(entries.size.toLong, 0L)
        entries.foreach((location, since) => restore(location, since))

    /** Renames to exact paths. A move onto the (case-insensitively) same path as an entry of the batch
      * first goes to a temporary name in its folder, so `a`↔`b` and `a`→`A` work; when its last step
      * fails, it goes back to where it was.
      */
    private def relocate(moves: Vector[(Location, Location)]): Unit =
      def folded(location: Location) = location.toUri.toLowerCase(java.util.Locale.ROOT)
      val sources = moves.map((from, _) => folded(from)).toSet
      scanned(moves.size.toLong + progress.skipped, 0L)
      val staged = moves.map { (from, to) =>
        if !sources.contains(folded(to)) then Some((from, from, to))
        else
          val parked = from.parent.map(parent => OperationRequest.child(parent, s".jcommander-${UUID.randomUUID()}"))
          parked.flatMap { temporary =>
            recover(from)(session(from)(_.rename(from.path, temporary.path))).map(_ => (from, temporary, to))
          }.orElse {
            skipped(from, 1)
            None
          }
      }
      // Direct moves first: they free the names the parked ones go to.
      val (direct, parked) = staged.flatten.partition((original, current, _) => original == current)
      (direct ++ parked).foreach { (original, current, to) =>
        val moved = scan(current, recursive = false).flatMap(tree => renameTo(tree, to))
        moved.foreach(target => emit(OperationEvent.Relocated(original, target)))
        if current != original then
          if moved.isDefined then changed(original, ChangeKind.Deleted)
          else recover(current)(session(current)(_.rename(current.path, original.path)))
      }

    private def session[A](location: Location)(body: VfsSession => A): A =
      mounts.withSession(location.root)(body)

    private def scanRoots(sources: Vector[Location], recursive: Boolean = true): Vector[Tree] =
      val unique = sources.distinct
      val roots = unique.filterNot(location => unique.exists { parent =>
        parent != location && parent.root == location.root && location.path.startsWith(parent.path)
      })
      if roots.exists(_.isRoot) then throw VfsException(VfsError.Unsupported("operate on a root directory"))
      val trees = roots.flatMap(scan(_, recursive))
      scanned(trees.map(_.items).sum + progress.skipped, trees.map(_.bytes).sum)
      trees

    private def scan(location: Location, recursive: Boolean): Option[Tree] =
      recover(location)(session(location)(_.operationEntry(location.path))) match
        case Some(entry) => grow(location, entry, recursive)
        case None =>
          skipped(location, 1)
          None

    /** The tree below `entry`. Folders are listed once and nothing is asked about a single entry again: with a
      * request per entry, large folders took minutes to scan.
      */
    private def grow(location: Location, entry: Entry, recursive: Boolean): Option[Tree] =
      control.checkpoint()
      if recursive then count(entry)
      if !recursive || entry.kind != EntryKind.Directory then Some(Tree(location, entry, Vector.empty, complete = true))
      else
        val listed = recover(location) {
          session(location) { provider =>
            provider.operationEntries(location.path).map(e => OperationRequest.child(location, e.name) -> e)
          }
        }
        listed match
          case Some(found) =>
            val children = found.flatMap((child, childEntry) => grow(child, childEntry, recursive))
            Some(Tree(location, entry, children, children.size == found.size && children.forall(_.complete)))
          case None =>
            skipped(location, 1)
            None

    private def destination(tree: Tree, proposed: Location, mergeAllowed: Boolean = true): Option[Destination] =
      var target = proposed
      while true do
        control.checkpoint()
        val source = tree.location
        val existing = recover(target) {
          validateTarget(tree, target)
          session(target) { provider =>
            try Some(provider.operationEntry(target.path))
            catch
              case e: VfsException => e.error match
                case VfsError.NotFound(_) => None
                case _ => throw e
          }
        }
        existing match
          case None => return None
          case Some(None) => return Some(Destination(target))
          case Some(Some(entry)) if replaceFound && tree.entry.kind == EntryKind.File && entry.kind == EntryKind.File =>
            return Some(Destination(target, replace = true))
          case Some(Some(entry)) if replaceFound && mergeAllowed && tree.entry.kind == EntryKind.Directory &&
              entry.kind == EntryKind.Directory =>
            return Some(Destination(target, merge = true))
          case Some(Some(entry)) =>
            val question = OperationQuestion.Conflict(source, target, tree.entry, entry, mergeAllowed)
            val answer = control.decide(question)
            answer.action match
              case Replace => return Some(Destination(target, replace = true))
              case ReplaceOlder =>
                return Option.when(tree.entry.newerThan(entry))(Destination(target, replace = true))
              case Merge => return Some(Destination(target, merge = true))
              case Rename if answer.name.exists(_ != target.name) =>
                target = OperationRequest.child(target.parent.get, answer.name.get)
              case Skip => return None
              case _ => abort()
      None

    private def validateTarget(tree: Tree, target: Location): Unit =
      val source = tree.location
      if source.root == target.root then
        session(source) { provider =>
          val from = provider.operationPath(source.path)
          val to = provider.operationPath(target.path)
          if from == to then throw VfsException(VfsError.SameFile(target.displayString))
          if tree.entry.kind == EntryKind.Directory && to.startsWith(from) then
            throw VfsException(VfsError.WithinSource(target.displayString))
        }

    private def transfer(tree: Tree, target: Location, move: Boolean): Boolean =
      transferTo(tree, target, move).isDefined

    /** Copies or moves the entry of `tree` to `target`: where it went, `None` when it was skipped in whole or in part. */
    private def transferTo(tree: Tree, target: Location, move: Boolean): Option[Destination] =
      destination(tree, target) match
        case Some(dest) =>
          val source = tree.location
          val fastMove = move && tree.complete && !dest.replace && !dest.merge && source.root == dest.location.root
          val moved =
            if fastMove then
              recover(source)(moveOnDevice(source, dest.location))
            else Some(false)
          val done = moved match
            case Some(true) =>
              changed(source, ChangeKind.Deleted)
              changed(dest.location, ChangeKind.Created)
              completed(dest.location, tree.items, tree.bytes)
              true
            case Some(false) if tree.entry.kind == EntryKind.Directory => copyDirectory(tree, dest, move)
            case Some(false) => copyLeaf(tree, dest, move)
            case None => skipped(source, tree.items)
          Option.when(done)(dest)
        case None =>
          skipped(tree.location, tree.items)
          None

    private def moveOnDevice(source: Location, target: Location): Boolean =
      session(source) { provider =>
        val local = for
          backend <- localTransfer
          from <- provider.localPath(source.path)
          to <- provider.localPath(target.path)
        yield (backend, from, to)
        local match
          case Some((backend, from, to)) =>
            provider.operationPath(source.path)
            provider.operationPath(target.path)
            backend.moveOnDevice(from, to)
          case None => provider.tryMove(source.path, target.path)
      }

    /** Renames the entry of `tree` to `target` (or the name chosen instead): where it went, `None` when it was skipped. */
    private def renameTo(tree: Tree, target: Location): Option[Location] =
      val source = tree.location
      destination(tree, target, mergeAllowed = false) match
        case Some(to) if recover(source) {
              session(source) { provider =>
                if to.replace then provider.commitCopy(source.path, to.location.path, replace = true)
                else provider.rename(source.path, to.location.path)
              }
            }.isDefined =>
          changed(source, ChangeKind.Deleted)
          changed(to.location, if to.replace then ChangeKind.Modified else ChangeKind.Created)
          completed(to.location)
          Some(to.location)
        case _ =>
          skipped(source, 1)
          None

    private def copyDirectory(tree: Tree, dest: Destination, move: Boolean): Boolean =
      val target = dest.location
      val created = dest.merge || recover(target) {
        session(target) { provider =>
          provider.operationPath(target.path)
          provider.createDirectory(target.path)
        }
        changed(target, ChangeKind.Created)
      }.isDefined
      if !created then skipped(tree.location, tree.items)
      else
        var all = tree.complete
        tree.children.foreach { child =>
          if !transfer(child, OperationRequest.child(target, child.location.name), move) then all = false
        }
        if move && all && !deleteLeaf(tree.location) then skipped(tree.location, 1)
        else
          completed(target)
          all

    private def copyLeaf(tree: Tree, dest: Destination, move: Boolean): Boolean =
      val target = dest.location
      val copied = recover(target) {
        tree.entry.kind match
          case EntryKind.File => copyRegularFile(tree.location, tree.entry, dest)
          case EntryKind.Symlink if !dest.replace =>
            val link = tree.entry.linkTarget.getOrElse(throw VfsException(VfsError.Unsupported("copy directory link")))
            session(target)(_.createLink(target.path, link))
            0L
          case _ => throw VfsException(VfsError.Unsupported("copy special file"))
      }
      copied match
        case Some(bytes) =>
          changed(target, if dest.replace then ChangeKind.Modified else ChangeKind.Created)
          if move && !deleteLeaf(tree.location) then skipped(tree.location, 1)
          else
            completed(target, bytes = bytes)
            true
        case None => skipped(tree.location, 1)

    private def copyRegularFile(source: Location, entry: Entry, dest: Destination): Long =
      def accelerated(backend: LocalFileTransfer): Option[Long] =
        session(source) { in =>
          session(dest.location) { out =>
            val directory = OperationRequest.child(dest.location.parent.get, s".jcommander-${UUID.randomUUID()}.part")
            val staged = directory / "data"
            for
              from <- in.localPath(source.path)
              staging <- out.localPath(staged.path)
            yield
              in.operationPath(source.path)
              out.operationPath(directory.path)
              out.createDirectory(directory.path)
              val cleanup: AutoCloseable = () =>
                try backend.discardCopy(staging)
                finally out.delete(directory.path)(using Cancel.Uncancelled)
              Using.resource(cleanup) { _ =>
                val bytes = backend.copyToNew(from, staging, reportBytes(dest.location), control)
                control.checkpoint()
                out.commitCopy(staged.path, dest.location.path, dest.replace)
                bytes
              }
          }
        }
      val local = try localTransfer.flatMap(accelerated)
      catch
        case error: VfsException if error.getSuppressed.isEmpty =>
          error.error match
            case VfsError.Unsupported(_) => None
            case _                      => throw error
      local.getOrElse(copyStream(source, entry, dest))

    private def reportBytes(target: Location)(bytes: Long): Unit =
      emit(OperationEvent.Progress(progress.copy(bytesDone = progress.bytesDone + bytes, current = Some(target))))

    private def copyStream(source: Location, entry: Entry, dest: Destination): Long =
      val target = dest.location
      val temporary = OperationRequest.child(target.parent.get, s".jcommander-${UUID.randomUUID()}.part")
      session(target) { out =>
        var staging = false
        try
          out.operationPath(temporary.path)
          val bytes = session(source) { in =>
            Using.resource(in.readForCopy(source.path)) { reader =>
              Using.resource(out.write(temporary.path, WriteMode.CreateNew)) { writer =>
                staging = true
                val buffer = ByteBuffer.allocate(128 * 1024)
                var written = 0L
                var count = reader.read(buffer)
                while count >= 0 do
                  control.checkpoint()
                  buffer.flip()
                  while buffer.hasRemaining do written += writer.write(buffer)
                  reportBytes(target)(written)
                  buffer.clear()
                  count = reader.read(buffer)
                written
              }
            }
          }
          out.preserveCopyMetadata(temporary.path, entry)
          control.checkpoint()
          out.commitCopy(temporary.path, target.path, dest.replace)
          staging = false
          bytes
        finally
          if staging then out.delete(temporary.path)(using Cancel.Uncancelled)
      }

    private def recycle(tree: Tree): Unit =
      val location = tree.location
      var at = Instant.now()
      if tree.complete && recover(location) {
          session(location) { provider =>
            provider.operationPath(location.path)
            val local = provider.localPath(location.path)
              .getOrElse(throw VfsException(VfsError.Unsupported("trash")))
            at = Instant.now()
            trash.moveToTrash(local, reportTrash(tree))
          }
        }.isDefined
      then
        changed(location, ChangeKind.Deleted)
        emit(OperationEvent.Trashed(location, at))
        completed(location, tree.items, tree.bytes)
      else skipped(location, tree.items)

    private def reportTrash(tree: Tree)(step: TrashProgress): Unit =
      val checked = step match
        case TrashProgress.Checking(entries) => entries.min(tree.items)
        case TrashProgress.Moving            => tree.items
      emit(OperationEvent.Progress(progress.copy(
        itemsDone = progress.itemsDone + checked,
        current = Some(tree.location),
        trash = Some(step)
      )))

    /** Takes `location` back out of the trash: the newest entry of it trashed at `since` or later. */
    private def restore(location: Location, since: Instant): Unit =
      val restored = recover(location) {
        session(location) { provider =>
          val local = provider.localPath(location.path).getOrElse(throw VfsException(VfsError.Unsupported("trash")))
          if !trash.restore(local, since) then throw VfsException(VfsError.NotFound(location.displayString))
        }
      }
      if restored.isDefined then
        changed(location, ChangeKind.Created)
        completed(location)
      else skipped(location, 1)

    private def remove(tree: Tree): Boolean =
      var all = tree.complete
      tree.children.foreach { child =>
        if !remove(child) then all = false
      }
      if all && deleteLeaf(tree.location) then
        completed(tree.location, bytes = tree.entry.size.getOrElse(0L))
        true
      else skipped(tree.location, 1)

    private def deleteLeaf(location: Location): Boolean =
      recover(location) {
        session(location) { provider =>
          provider.operationPath(location.path)
          provider.delete(location.path)
        }
        changed(location, ChangeKind.Deleted)
      }.isDefined

    private def recover[A](location: Location)(work: => A): Option[A] =
      while true do
        control.checkpoint()
        val outcome =
          try Right(work)
          catch
            case e: VfsException if e.error == VfsError.Cancelled => throw e
            case e: VfsException => Left(e.error)
            case NonFatal(e) => Left(VfsError.IoFailure(Option(e.getMessage).getOrElse(e.getClass.getSimpleName)))
        outcome match
          case Right(value) => return Some(value)
          case Left(error) =>
            control.decide(OperationQuestion.Failure(location, error)).action match
              case Retry => ()
              case Skip  => return None
              case _     => abort()
      None

    private def abort(): Nothing = throw VfsException(VfsError.Cancelled)

    private def count(entry: Entry): Unit =
      counted =
        if entry.kind == EntryKind.Directory then counted.copy(folders = counted.folders + 1)
        else counted.copy(files = counted.files + 1, bytes = counted.bytes + entry.size.getOrElse(0L))
      emit(OperationEvent.Scanning(counted))

    private def scanned(items: Long, bytes: Long): Unit =
      progress = progress.copy(totalItems = items, totalBytes = bytes)
      emit(OperationEvent.Scanned(items, bytes))

    private def completed(location: Location, items: Long = 1L, bytes: Long = 0L): Unit =
      progress = progress.copy(
        itemsDone = progress.itemsDone + items,
        bytesDone = progress.bytesDone + bytes,
        current = Some(location)
      )
      emit(OperationEvent.Progress(progress))

    private def skipped(location: Location, items: Long): Boolean =
      progress = progress.copy(skipped = progress.skipped + items, current = Some(location))
      emit(OperationEvent.Progress(progress))
      false

    private def changed(location: Location, kind: ChangeKind): Unit =
      emit(OperationEvent.Changed(VfsChanged(location, kind)))
