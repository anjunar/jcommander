package com.anjunar.jcommander.core

import java.time.Instant
import java.util.concurrent.{CompletableFuture, Executors, TimeUnit, TimeoutException}
import scala.collection.mutable
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.Instance
import com.anjunar.scalaee.property.{ListProperty, Property, ReadOnlyListProperty, ReadOnlyProperty, computed}
import com.anjunar.scalaee.reflection.annotation.reflect

enum JobState:
  case Queued, Scanning, Running, Paused, Waiting, Finished, Cancelled, Failed

  def active: Boolean = this match
    case Finished | Cancelled | Failed => false
    case _ => true

/** A visible job of the job strip (§6.1, §10): a file operation or a search. Properties change on
  * the `AppThread`.
  */
trait Job:
  def state: ReadOnlyProperty[JobState]
  def error: ReadOnlyProperty[Option[VfsError]]

  /** Asks a job the manager does not run itself to stop. */
  private[core] def stop(): Unit = ()

/** What a file operation did that `edit.undo` can take back: entries that now stand whole somewhere else
  * (`from` → `to`), and entries now in the trash, with the time they went there.
  */
final case class OperationOutcome(
    relocated: Vector[(Location, Location)] = Vector.empty,
    trashed: Vector[(Location, Instant)] = Vector.empty
):
  def isEmpty: Boolean = relocated.isEmpty && trashed.isEmpty

final class OperationJob private[core] (val request: OperationRequest) extends Job:
  private[core] val stateProperty = Property(JobState.Queued)
  private[core] val progressProperty = Property(OperationProgress())
  private[core] val countedProperty = Property(OperationCount())
  private[core] val errorProperty = Property(Option.empty[VfsError])
  private[core] val token = new CancelToken
  private[core] val pauseLock = new AnyRef
  private[core] var paused = false
  private[core] var resumeTo = JobState.Running
  @volatile private[core] var outcomeValue = OperationOutcome()

  val state: ReadOnlyProperty[JobState] = stateProperty
  val progress: ReadOnlyProperty[OperationProgress] = progressProperty
  val error: ReadOnlyProperty[Option[VfsError]] = errorProperty

  /** What the scan has found so far; `progress` has no totals before it is over. */
  val counted: ReadOnlyProperty[OperationCount] = countedProperty

  /** What the job did that can be taken back, also when it was cancelled or failed half-way; set when it ended. */
  def outcome: OperationOutcome = outcomeValue

@reflect
trait JobManager:
  /** Jobs of the job strip: file operations it runs and jobs others run and show here (searches). */
  def jobs: ReadOnlyListProperty[Job]

  /** Whether a file operation is still active; quitting would lose its work. */
  def active: ReadOnlyProperty[Boolean]
  def enqueue(request: OperationRequest, engine: OperationEngine): Unit

  /** Shows a job that runs elsewhere; on the `AppThread`. */
  def show(job: Job): Unit

  /** Removes a shown job from the strip; on the `AppThread`. */
  def hide(job: Job): Unit
  def togglePause(job: OperationJob): Unit
  def cancel(job: Job): Unit
  def cancelAll(): Unit
  def dismissFinished(): Unit

  /** Called on the `AppThread` when a file operation ended, before its changes reach the change bus. */
  def onFinished(listener: OperationJob => Unit): AutoCloseable
  def close(): Unit

@reflect
trait OperationService:
  def submit(request: OperationRequest): Unit

  /** Like `submit`; `succeeded` runs on the `AppThread` once the operation finished without error,
    * before its changes reach the change bus. */
  def submitThen(request: OperationRequest)(succeeded: () => Unit): Unit = submit(request)

@ApplicationScoped
class DefaultOperationService(engines: Instance[OperationEngine], jobs: JobManager, interaction: Interaction)
    extends OperationService:
  override def submit(request: OperationRequest): Unit = enqueue(request, None)

  override def submitThen(request: OperationRequest)(succeeded: () => Unit): Unit = enqueue(request, Some(succeeded))

  private def enqueue(request: OperationRequest, succeeded: Option[() => Unit]): Unit =
    engines.iterator.flatMap(engine => engine.supports(request).map(_ -> engine)).maxByOption(_._1) match
      case Some((_, engine)) =>
        succeeded.foreach { callback =>
          lazy val watch: AutoCloseable = jobs.onFinished { job =>
            if job.request eq request then
              watch.close()
              if job.state.get == JobState.Finished then callback()
          }
          watch
        }
        jobs.enqueue(request, engine)
      case None => interaction.showError(Message.of("dialog.error.title"), VfsError.Unsupported(request.commandId).toMessage)

@ApplicationScoped
class DefaultJobManager(appThread: AppThread, interaction: Interaction, changes: VfsChangeBus) extends JobManager:
  private val list = ListProperty[Job]()
  private val worker = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("jcommander-job").factory())
  private val live = java.util.concurrent.ConcurrentHashMap.newKeySet[OperationJob]()
  private val finishedListeners = mutable.ArrayBuffer.empty[OperationJob => Unit]

  override val jobs: ReadOnlyListProperty[Job] = list
  override val active: ReadOnlyProperty[Boolean] = computed {
    list().asSeq.exists {
      case job: OperationJob => job.state().active
      case _                 => false
    }
  }

  override def enqueue(request: OperationRequest, engine: OperationEngine): Unit =
    val job = new OperationJob(request)
    live.add(job)
    list.add(job)
    worker.execute(() => run(job, engine))

  override def show(job: Job): Unit =
    if !list.snapshot.exists(_ eq job) then list.add(job)

  override def hide(job: Job): Unit =
    val index = list.snapshot.indexWhere(_ eq job)
    if index >= 0 then list.removeAt(index)

  override def onFinished(listener: OperationJob => Unit): AutoCloseable =
    finishedListeners += listener
    () => finishedListeners -= listener

  override def togglePause(job: OperationJob): Unit = job.pauseLock.synchronized {
    job.state.get match
      case JobState.Scanning | JobState.Running =>
        job.resumeTo = job.state.get
        job.paused = true
        job.stateProperty.set(JobState.Paused)
      case JobState.Paused =>
        job.paused = false
        job.stateProperty.set(job.resumeTo)
        job.pauseLock.notifyAll()
      case _ => ()
  }

  override def cancel(job: Job): Unit =
    if job.state.get.active then
      job match
        case operation: OperationJob =>
          requestCancellation(operation)
          if operation.state.get == JobState.Queued then operation.stateProperty.set(JobState.Cancelled)
        case other => other.stop()

  private def requestCancellation(job: OperationJob): Unit =
    job.token.cancel()
    job.pauseLock.synchronized(job.pauseLock.notifyAll())

  override def cancelAll(): Unit = list.snapshot.foreach(cancel)

  override def dismissFinished(): Unit = list.setAll(list.snapshot.filter(_.state.get.active))

  private def run(job: OperationJob, engine: OperationEngine): Unit =
    val touched = mutable.LinkedHashMap.empty[Location, VfsChanged]
    val relocated = Vector.newBuilder[(Location, Location)]
    val trashed = Vector.newBuilder[(Location, Instant)]
    val control = new JobControl(job)
    var latest = OperationProgress()
    var counted = OperationCount()
    var lastPublish = 0L

    def phase(state: JobState): Unit = appThread.execute { () =>
      if !job.token.isCancelled then
        if job.state.get == JobState.Paused then job.resumeTo = state
        else job.stateProperty.set(state)
    }

    def publishProgress(force: Boolean): Unit =
      val now = System.nanoTime()
      if force || now - lastPublish >= 80_000_000L then
        lastPublish = now
        val snapshot = latest
        val found = counted
        appThread.execute { () =>
          Property.batch {
            job.countedProperty.set(found)
            job.progressProperty.set(snapshot)
          }
        }

    val (status, error) =
      try
        control.checkpoint()
        phase(JobState.Scanning)
        engine.run(job.request, {
          case OperationEvent.Scanning(count) =>
            counted = count
            publishProgress(force = false)
          case OperationEvent.Scanned(items, bytes) =>
            latest = latest.copy(totalItems = items, totalBytes = bytes)
            publishProgress(force = true)
            phase(JobState.Running)
          case OperationEvent.Progress(value) =>
            latest = value
            publishProgress(force = false)
          case OperationEvent.Changed(event) =>
            val directory = event.location.parent.getOrElse(event.location)
            touched.update(directory, event)
          case OperationEvent.Relocated(from, to) => relocated += from -> to
          case OperationEvent.Trashed(location, at) => trashed += location -> at
        }, control)
        control.check()
        JobState.Finished -> None
      catch
        case _: InterruptedException => JobState.Cancelled -> None
        case e: VfsException if e.error == VfsError.Cancelled => JobState.Cancelled -> None
        case e: VfsException => JobState.Failed -> Some(e.error)
        case NonFatal(e) => JobState.Failed -> Some(VfsError.IoFailure(Option(e.getMessage).getOrElse(e.getClass.getSimpleName)))
    val notifications = touched.valuesIterator.toVector
    job.outcomeValue = OperationOutcome(relocated.result(), trashed.result())
    live.remove(job)
    appThread.execute { () =>
      Property.batch {
        job.countedProperty.set(counted)
        job.progressProperty.set(latest)
        job.errorProperty.set(error)
        job.stateProperty.set(status)
      }
      finishedListeners.toVector.foreach { listener =>
        try listener(job)
        catch case NonFatal(_) => ()
      }
      notifications.foreach(changes.publish)
    }

  override def close(): Unit =
    live.forEach(requestCancellation)
    worker.shutdown()
    if !worker.awaitTermination(7, TimeUnit.SECONDS) then worker.shutdownNow()

  private final class JobControl(job: OperationJob) extends OperationControl:
    private val memory = new DecisionMemory
    override def isCancelled: Boolean = job.token.isCancelled
    override def isPaused: Boolean = job.pauseLock.synchronized(job.paused)

    override def checkpoint(): Unit =
      job.pauseLock.synchronized {
        while job.paused && !isCancelled do job.pauseLock.wait()
      }
      check()

    override def decide(question: OperationQuestion): OperationDecision =
      checkpoint()
      memory.find(question).getOrElse {
        val reply = new CompletableFuture[OperationDecision]()
        appThread.execute { () =>
          if !isCancelled then
            val previous = job.state.get
            job.stateProperty.set(JobState.Waiting)
            try reply.complete(interaction.decideOperation(question))
            catch case NonFatal(error) => reply.completeExceptionally(error)
            finally if job.state.get == JobState.Waiting then job.stateProperty.set(previous)
        }
        val answer = await(reply)
        val checked = if question.actions.contains(answer.action) then answer else OperationDecision(OperationAction.Abort)
        memory.remember(question, checked)
        checked
      }

    private def await(reply: CompletableFuture[OperationDecision]): OperationDecision =
      while true do
        check()
        try return reply.get(150, TimeUnit.MILLISECONDS)
        catch case _: TimeoutException => ()
      throw new IllegalStateException("Unreachable")

private final class DecisionMemory:
  private val saved = mutable.ArrayBuffer.empty[(String, Option[String], OperationDecision)]

  def find(question: OperationQuestion): Option[OperationDecision] =
    val (group, kind) = classify(question)
    saved.reverseIterator.collectFirst {
      case (`group`, scope, decision) if scope.forall(_ == kind) && question.actions.contains(decision.action) => decision
    }

  def remember(question: OperationQuestion, decision: OperationDecision): Unit =
    val reusable = Set(OperationAction.Skip, OperationAction.Replace, OperationAction.ReplaceOlder, OperationAction.Merge)
    if decision.scope != DecisionScope.Entry && reusable.contains(decision.action) then
      val (group, kind) = classify(question)
      val matchKind = Option.when(decision.scope == DecisionScope.Similar)(kind)
      saved += ((group, matchKind, decision))

  private def classify(question: OperationQuestion): (String, String) = question match
    case OperationQuestion.Conflict(_, _, incoming, existing, _) =>
      "conflict" -> s"${incoming.kind}:${existing.kind}"
    case OperationQuestion.Failure(_, error) =>
      "failure" -> error.productPrefix
