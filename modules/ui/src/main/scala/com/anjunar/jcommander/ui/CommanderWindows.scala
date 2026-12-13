package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.component.AbstractComponent
import scala.collection.mutable

import com.anjunar.scalaee.cdi.inject.Singleton

/** The open commander windows (§7.1): owners of viewer, editor and further windows. The most
  * recently focused window owns what opens next.
  */
@Singleton
class CommanderWindows:
  private val open = mutable.ArrayBuffer.empty[AbstractComponent]
  private var focused = Option.empty[AbstractComponent]

  def register(window: AbstractComponent): AutoCloseable =
    open += window
    if focused.isEmpty then focused = Some(window)
    () =>
      open -= window
      if focused.contains(window) then focused = open.headOption

  def focus(window: AbstractComponent): Unit =
    if open.contains(window) then focused = Some(window)

  /** The window that owns new child windows. */
  def owner: Option[AbstractComponent] =
    focused.filterNot(_.isDisposed).orElse(open.find(!_.isDisposed))

  def all: Seq[AbstractComponent] = open.toVector
