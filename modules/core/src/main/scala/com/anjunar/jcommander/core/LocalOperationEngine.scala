package com.anjunar.jcommander.core

import com.anjunar.jcommander.domain.{Location, OperationRequest, RootRef}
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.Instance
import com.anjunar.scalaee.reflection.annotation.reflect

@reflect
trait FileOperationPlan:
  def runWith(
      request: OperationRequest,
      emit: OperationEvent => Unit,
      control: OperationControl,
      transfer: Option[LocalFileTransfer]
  ): Unit

/** Dispatches local transfers through the configured platform primitives on the job thread. */
@ApplicationScoped
class LocalOperationEngine(
    plan: FileOperationPlan,
    selector: BackendSelector,
    @Candidate transfers: Instance[LocalFileTransfer]
) extends OperationEngine:
  override def supports(request: OperationRequest): Option[Int] = request match
    case OperationRequest.Transfer(sources, directory, _, _) =>
      Option.when(isLocal(directory) && sources.nonEmpty && sources.forall(isLocal))(100)
    case OperationRequest.Sync(copies, removals, _) =>
      val places = copies.flatMap((from, to) => Seq(from, to)) ++ removals
      Option.when(places.nonEmpty && places.forall(isLocal))(100)
    case _ => None

  override def run(request: OperationRequest, emit: OperationEvent => Unit, control: OperationControl): Unit =
    val transfer = selector.choose("fileOperations", transfers)
    plan.runWith(request, emit, control, Option.when(transfer.accelerated)(transfer))

  /** Whether local copies run through a native backend of the platform (diagnostics, smoke test). */
  def accelerated: Boolean = selector.choose("fileOperations", transfers).accelerated

  private def isLocal(location: Location): Boolean = location.root == RootRef.Local
