package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.component.AbstractComponent
import com.anjunar.scalaee.ui.javafx.text.FxTextValue
import javafx.scene.Node
import javafx.scene.shape.{Circle as FxCircle, Polygon as FxPolygon, Polyline as FxPolyline, Rectangle as FxRectangle}

import com.anjunar.jcommander.presentation.IconKey
import com.anjunar.scalaee.ui.javafx.control.text.Label
import com.anjunar.scalaee.ui.javafx.control.text.Label.label
import com.anjunar.scalaee.ui.javafx.dsl.NodeDsl.mouseTransparent
import com.anjunar.scalaee.ui.javafx.dsl.RegionDsl.{maxHeight, maxWidth, minHeight, minWidth, prefHeight, prefWidth}
import com.anjunar.scalaee.ui.javafx.dsl.StyleClassDsl.addClass
import com.anjunar.scalaee.ui.javafx.graphics.Circle.circle
import com.anjunar.scalaee.ui.javafx.graphics.Polygon.polygon
import com.anjunar.scalaee.ui.javafx.graphics.Polyline.polyline
import com.anjunar.scalaee.ui.javafx.graphics.Rectangle.{arcHeight, arcWidth, rectangle}
import com.anjunar.scalaee.ui.javafx.layout.Pane
import com.anjunar.scalaee.ui.javafx.layout.Pane.pane

/** Line icons of the design. Each glyph is described once and drawn either inside the DSL
  * ([[icon]]) or as a plain JavaFX node ([[fxNode]]) for cell renderers and plain JavaFX dialogs.
  */
object CommanderIcons:
  enum Part:
    /** Open line, style class `glyph-stroke`. */
    case Stroke(points: Seq[Double])
    /** Closed, filled outline. */
    case Shape(style: String, points: Seq[Double])
    case Box(x: Double, y: Double, width: Double, height: Double, radius: Double, style: String)
    case Ring(centerX: Double, centerY: Double, radius: Double, style: String)

  final case class Glyph(width: Double, height: Double, parts: Part*)

  private def stroke(points: Double*): Part = Part.Stroke(points)
  private def shape(style: String, points: Double*): Part = Part.Shape(style, points)

  val folder: Glyph = Glyph(
    18,
    18,
    shape("folder-back", 1, 4, 2, 3, 7.5, 3, 9.5, 5, 16, 5, 17, 6, 17, 15, 1, 15),
    shape("folder-front", 1, 7, 17, 7, 17, 14, 16, 15, 2, 15, 1, 14)
  )

  val symlink: Glyph = Glyph(
    18,
    18,
    shape("file-paper", 4, 2, 10.5, 2, 14.5, 6, 14.5, 16, 4, 16),
    stroke(6.5, 12.5, 11.5, 7.5),
    stroke(8.5, 7.5, 11.5, 7.5, 11.5, 10.5)
  )

  val document: Glyph = Glyph(
    18,
    18,
    shape("file-paper", 4, 2, 10.5, 2, 14.5, 6, 14.5, 16, 4, 16),
    stroke(10, 2.5, 10, 6.5, 14, 6.5),
    stroke(7, 10, 11.5, 10),
    stroke(7, 12.5, 10, 12.5)
  )

  val parent: Glyph = Glyph(18, 18, stroke(14.5, 13, 8, 13, 8, 4), stroke(4, 8, 8, 4, 12, 8))

  val drive: Glyph = Glyph(17, 16, Part.Box(1.5, 3.5, 14, 9, 3, "glyph-outline"), stroke(4.5, 9.5, 7.5, 9.5))

  /** Two stacked server units: a saved SFTP connection in the root picker. */
  val server: Glyph = Glyph(
    17,
    16,
    Part.Box(1.5, 1.5, 14, 5.5, 2, "glyph-outline"),
    Part.Box(1.5, 9, 14, 5.5, 2, "glyph-outline"),
    stroke(4.5, 4.25, 7, 4.25),
    stroke(4.5, 11.75, 7, 11.75)
  )

  val search: Glyph =Glyph(16, 16, Part.Ring(7, 7, 4.5, "glyph-outline"), stroke(10.5, 10.5, 14, 14))

  /** Arrow pointing up: the parent-folder button of the path line. */
  val up: Glyph = Glyph(16, 16, stroke(8, 12.5, 8, 4), stroke(4.5, 7.5, 8, 4, 11.5, 7.5))

  /** Arrow pointing down: "find next" of the find bars. */
  val down: Glyph = Glyph(16, 16, stroke(8, 3.5, 8, 12), stroke(4.5, 8.5, 8, 12, 11.5, 8.5))

  val chevronDown: Glyph = Glyph(10, 10, stroke(2, 3.5, 5, 6.5, 8, 3.5))

  /** Chevrons of the image paging buttons. */
  val chevronLeft: Glyph  = Glyph(12, 12, stroke(7.5, 2.5, 4, 6, 7.5, 9.5))
  val chevronRight: Glyph = Glyph(12, 12, stroke(4.5, 2.5, 8, 6, 4.5, 9.5))

  val plus: Glyph = Glyph(14, 14, stroke(7, 3, 7, 11), stroke(3, 7, 11, 7))

  /** Two rings: marks the panel that receives copies and moves. */
  val target: Glyph = Glyph(12, 12, Part.Ring(6, 6, 4.4, "glyph-outline"), Part.Ring(6, 6, 1.3, "glyph-dot"))

  def forKey(key: IconKey): Glyph = key match
    case IconKey.Parent  => parent
    case IconKey.Folder  => folder
    case IconKey.Symlink => symlink
    case IconKey.File    => document

  /** The glyph as a DSL child: a fixed-size, mouse-transparent pane holding its shapes. */
  def icon(glyph: Glyph)(body: Pane ?=> Unit = ())(using AbstractComponent): Pane =
    pane { box ?=>
      minWidth = glyph.width
      prefWidth = glyph.width
      maxWidth = glyph.width
      minHeight = glyph.height
      prefHeight = glyph.height
      maxHeight = glyph.height
      mouseTransparent = true
      glyph.parts.foreach {
        case Part.Stroke(points)       => polyline(points*) { addClass("glyph-stroke") }
        case Part.Shape(style, points) => polygon(points*) { addClass(style) }
        case Part.Box(x, y, width, height, radius, style) =>
          rectangle(width, height, x, y) {
            arcWidth = radius
            arcHeight = radius
            addClass(style)
          }
        case Part.Ring(centerX, centerY, radius, style) => circle(radius, centerX, centerY) { addClass(style) }
      }
      body(using box)
    }

  /** Key cap as used in the command bar, menus and dialogs ("F5", "Alt+F7"). */
  def keycap[T](text: T)(using AbstractComponent, FxTextValue[T]): Label =
    label(text) {
      addClass("keycap")
      minWidth = javafx.scene.layout.Region.USE_PREF_SIZE
    }

  // --- plain JavaFX, for cell renderers and dialogs built without the DSL ---

  def fxNode(glyph: Glyph): Node =
    val shapes: Seq[Node] = glyph.parts.map {
      case Part.Stroke(points) =>
        val line = new FxPolyline(points*)
        line.getStyleClass.add("glyph-stroke")
        line
      case Part.Shape(style, points) =>
        val polygon = new FxPolygon(points*)
        polygon.getStyleClass.add(style)
        polygon
      case Part.Box(x, y, width, height, radius, style) =>
        val rect = new FxRectangle(x, y, width, height)
        rect.setArcWidth(radius)
        rect.setArcHeight(radius)
        rect.getStyleClass.add(style)
        rect
      case Part.Ring(centerX, centerY, radius, style) =>
        val ring = new FxCircle(centerX, centerY, radius)
        ring.getStyleClass.add(style)
        ring
    }
    val box = new javafx.scene.layout.Pane(shapes*)
    box.setMinSize(glyph.width, glyph.height)
    box.setPrefSize(glyph.width, glyph.height)
    box.setMaxSize(glyph.width, glyph.height)
    box.setMouseTransparent(true)
    box

  def fxKeycap(text: String): javafx.scene.control.Label =
    val cap = new javafx.scene.control.Label(text)
    cap.getStyleClass.add("keycap")
    cap.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE)
    cap
