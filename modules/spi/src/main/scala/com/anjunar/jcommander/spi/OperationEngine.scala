package com.anjunar.jcommander.spi

import com.anjunar.jcommander.domain.*
import com.anjunar.scalaee.reflection.annotation.reflect

enum OperationEvent:
  case Scanned(items: Long, bytes: Long)
  case Progress(value: OperationProgress)
  case Changed(event: VfsChanged)

trait OperationControl extends Cancel:
  def isPaused: Boolean = false
  def checkpoint(): Unit
  def decide(question: OperationQuestion): OperationDecision

@reflect
trait OperationEngine:
  def supports(request: OperationRequest): Option[Int]
  def run(request: OperationRequest, emit: OperationEvent => Unit, control: OperationControl): Unit
