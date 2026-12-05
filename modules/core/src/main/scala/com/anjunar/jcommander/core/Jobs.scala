package com.anjunar.jcommander.core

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

final class OperationJob private[core] (val request: OperationRequest):
  private[core] val stateProperty = Property(JobState.Queued)
  private[core] val progressProperty = Property(OperationProgress())
  private[core] val errorProperty = Property(Option.empty[VfsError])
  private[core] val token = new CancelToken
  private[core] val pauseLock = new AnyRef
  private[core] var paused = false
  private[core] var resumeTo = JobState.Running

  val state: ReadOnlyProperty[JobState] = stateProperty
  val progress: ReadOnlyProperty[OperationProgress] = progressProperty
  val error: ReadOnlyProperty[Option[VfsError]] = errorProperty

@reflect
trait JobManager:
  def jobs: ReadOnlyListProperty[OperationJob]
  def active: ReadOnlyProperty[Boolean]
  def enqueue(request: OperationRequest, engine: OperationEngine): Unit
  def togglePause(job: OperationJob): Unit
  def cancel(job: OperationJob): Unit
  def cancelAll(): Unit
  def dismissFinished(): Unit
  def close(): Unit

@reflect
trait OperationService:
  def submit(request: OperationRequest): Unit

@ApplicationScoped
class DefaultOperationService(engines: Instance[OperationEngine], jobs: JobManager, interaction: Interaction)
    extends OperationService:
  override def submit(request: OperationRequest): Unit =
    engines.iterator.flatMap(engine => engine.supports(request).map(_ -> engine)).maxByOption(_._1) match
      case Some((_, engine)) => jobs.enqueue(request, engine)
      case None => interaction.showError(Message.of("dialog.error.title"), VfsError.Unsupported(request.commandId).toMessage)

@ApplicationScoped
class DefaultJobManager(appThread: AppThread, interaction: Interaction, changes: VfsChangeBus) extends JobManager:
  private val list = ListProperty[OperationJob]()
  private val worker = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("jcommander-job").factory())
  private val live = java.util.concurrent.ConcurrentHashMap.newKeySet[OperationJob]()

  override val jobs: ReadOnlyListProperty[OperationJob] = list
  override val active: ReadOnlyProperty[Boolean] = computed { list().asSeq.exists(_.state().active) }

  override def enqueue(request: OperationRequest, engine: OperationEngine): Unit =
    val job = new OperationJob(request)
    live.add(job)
    list.add(job)
    worker.execute(() => run(job, engine))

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

  override def cancel(job: OperationJob): Unit =
    if job.state.get.active then
      requestCancellation(job)
      if job.state.get == JobState.Queued then job.stateProperty.set(JobState.Cancelled)

  private def requestCancellation(job: OperationJob): Unit =
    job.token.cancel()
    job.pauseLock.synchronized(job.pauseLock.notifyAll())

  override def cancelAll(): Unit = list.snapshot.foreach(cancel)

  override def dismissFinished(): Unit = list.setAll(list.snapshot.filter(_.state.get.active))

  private def run(job: OperationJob, engine: OperationEngine): Unit =
    val touched = mutable.LinkedHashMap.empty[Location, VfsChanged]
    val control = new JobControl(job)
    var latest = OperationProgress()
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
        appThread.execute(() => job.progressProperty.set(snapshot))

    val (status, error) =
      try
        control.checkpoint()
        phase(JobState.Scanning)
        engine.run(job.request, {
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
        }, control)
        control.check()
        JobState.Finished -> None
      catch
        case _: InterruptedException => JobState.Cancelled -> None
        case e: VfsException if e.error == VfsError.Cancelled => JobState.Cancelled -> None
        case e: VfsException => JobState.Failed -> Some(e.error)
        case NonFatal(e) => JobState.Failed -> Some(VfsError.IoFailure(Option(e.getMessage).getOrElse(e.getClass.getSimpleName)))
    val notifications = touched.valuesIterator.toVector
    live.remove(job)
    appThread.execute { () =>
      Property.batch {
        job.progressProperty.set(latest)
        job.errorProperty.set(error)
        job.stateProperty.set(status)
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
