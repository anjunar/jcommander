package com.anjunar.jcommander.ui

import javafx.scene.Node
import javafx.scene.layout.Pane
import javafx.scene.shape.{Circle, Polygon, Polyline, Rectangle}

import com.anjunar.jcommander.presentation.IconKey

object CommanderIcons:
  private def icon(width: Double, height: Double, parts: Node*): Pane =
    val pane = new Pane(parts*)
    pane.setMinSize(width, height)
    pane.setPrefSize(width, height)
    pane.setMaxSize(width, height)
    pane.setMouseTransparent(true)
    pane

  private def stroke(points: Double*): Polyline =
    val line = new Polyline(points*)
    line.getStyleClass.add("glyph-stroke")
    line

  private def shape(style: String, points: Double*): Polygon =
    val polygon = new Polygon(points*)
    polygon.getStyleClass.add(style)
    polygon

  private def rectangle(x: Double, y: Double, w: Double, h: Double, radius: Double, style: String): Rectangle =
    val rect = new Rectangle(x, y, w, h)
    rect.setArcWidth(radius)
    rect.setArcHeight(radius)
    rect.getStyleClass.add(style)
    rect

  def folder: Node =
    icon(
      18,
      18,
      shape("folder-back", 1, 4, 2, 3, 7.5, 3, 9.5, 5, 16, 5, 17, 6, 17, 15, 1, 15),
      shape("folder-front", 1, 7, 17, 7, 17, 14, 16, 15, 2, 15, 1, 14)
    )

  def symlink: Node =
    icon(
      18,
      18,
      shape("file-paper", 4, 2, 10.5, 2, 14.5, 6, 14.5, 16, 4, 16),
      stroke(6.5, 12.5, 11.5, 7.5),
      stroke(8.5, 7.5, 11.5, 7.5, 11.5, 10.5)
    )

  def document: Node =
    icon(
      18,
      18,
      shape("file-paper", 4, 2, 10.5, 2, 14.5, 6, 14.5, 16, 4, 16),
      stroke(10, 2.5, 10, 6.5, 14, 6.5),
      stroke(7, 10, 11.5, 10),
      stroke(7, 12.5, 10, 12.5)
    )

  def parent: Node =
    icon(18, 18, stroke(14.5, 13, 8, 13, 8, 4), stroke(4, 8, 8, 4, 12, 8))

  def drive: Node =
    icon(17, 16, rectangle(1.5, 3.5, 14, 9, 3, "glyph-outline"), stroke(4.5, 9.5, 7.5, 9.5))

  def search: Node =
    val lens = new Circle(7, 7, 4.5)
    lens.getStyleClass.add("glyph-outline")
    icon(16, 16, lens, stroke(10.5, 10.5, 14, 14))

  /** Arrow pointing up: the parent-folder button of the path line. */
  def up: Node =
    icon(16, 16, stroke(8, 12.5, 8, 4), stroke(4.5, 7.5, 8, 4, 11.5, 7.5))

  def chevronDown: Node =
    icon(10, 10, stroke(2, 3.5, 5, 6.5, 8, 3.5))

  def plus: Node =
    icon(14, 14, stroke(7, 3, 7, 11), stroke(3, 7, 11, 7))

  /** Two rings: marks the panel that receives copies and moves. */
  def target: Node =
    val outer = new Circle(6, 6, 4.4)
    outer.getStyleClass.add("glyph-outline")
    val inner = new Circle(6, 6, 1.3)
    inner.getStyleClass.add("glyph-dot")
    icon(12, 12, outer, inner)

  /** Key cap as used in the command bar, menus and dialogs ("F5", "Alt+F7"). */
  def keycap(text: String): javafx.scene.control.Label =
    val cap = new javafx.scene.control.Label(text)
    cap.getStyleClass.add("keycap")
    cap.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE)
    cap

  def forKey(key: IconKey): Node = key match
    case IconKey.Parent  => parent
    case IconKey.Folder  => folder
    case IconKey.Symlink => symlink
    case IconKey.File    => document
