package com.anjunar.jcommander.ui

import javafx.util.Subscription

import com.anjunar.scalaee.ui.javafx.component.NodeComponent
import com.anjunar.scalaee.cdi.inject.Singleton

/** Drive buttons of the panels, so the root picker opens at the right panel even when a keyboard
  * command (Alt+F1, Alt+F2) starts it. Every tab registers its own button; the visible one wins.
  * Used on the JavaFX thread only.
  */
@Singleton
class PanelAnchors:
  private var anchors = Vector.empty[(String, NodeComponent[?])]

  def register(panelId: String, button: NodeComponent[?]): Subscription =
    val entry = panelId -> button
    anchors = anchors :+ entry
    () => anchors = anchors.filterNot(_ eq entry)

  def driveButton(panelId: String): Option[NodeComponent[?]] =
    anchors.collectFirst { case (id, button) if id == panelId && button.isShowing => button }
