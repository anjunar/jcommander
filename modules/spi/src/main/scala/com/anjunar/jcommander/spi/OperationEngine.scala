package com.anjunar.jcommander.spi

import java.time.Instant

import com.anjunar.jcommander.domain.*
import com.anjunar.scalaee.reflection.annotation.reflect

enum OperationEvent:
  /** The scan goes on: what it has found so far. */
  case Scanning(count: OperationCount)

  /** The scan is over: the totals of the operation. */
  case Scanned(items: Long, bytes: Long)
  case Progress(value: OperationProgress)
  case Changed(event: VfsChanged)

  /** An entry of the request now stands, whole, at `to`: moved or renamed (taken back by `edit.undo`). */
  case Relocated(from: Location, to: Location)

  /** An entry of the request went to the trash at `at` (taken back by `edit.undo` where the trash can). */
  case Trashed(location: Location, at: Instant)

trait OperationControl extends Cancel:
  def isPaused: Boolean = false
  def checkpoint(): Unit
  def decide(question: OperationQuestion): OperationDecision

@reflect
trait OperationEngine:
  def supports(request: OperationRequest): Option[Int]
  def run(request: OperationRequest, emit: OperationEvent => Unit, control: OperationControl): Unit
