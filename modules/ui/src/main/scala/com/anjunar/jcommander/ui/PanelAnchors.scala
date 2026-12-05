package com.anjunar.jcommander.ui

import javafx.scene.Node
import javafx.util.Subscription

import com.anjunar.scalaee.cdi.inject.Singleton

/** Drive buttons of the panels, so the root picker opens at the right panel even when a keyboard
  * command (Alt+F1, Alt+F2) starts it. Every tab registers its own button; the visible one wins.
  * Used on the JavaFX thread only.
  */
@Singleton
class PanelAnchors:
  private var anchors = Vector.empty[(String, Node)]

  def register(panelId: String, node: Node): Subscription =
    val entry = panelId -> node
    anchors = anchors :+ entry
    () => anchors = anchors.filterNot(_ eq entry)

  def driveButton(panelId: String): Option[Node] =
    anchors.collectFirst { case (id, node) if id == panelId && showing(node) => node }

  private def showing(node: Node): Boolean =
    val scene = node.getScene
    scene != null && scene.getWindow != null && scene.getWindow.isShowing &&
      Iterator.iterate(node)(_.getParent).takeWhile(_ != null).forall(_.isVisible)
