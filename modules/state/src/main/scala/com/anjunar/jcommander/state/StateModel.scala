package com.anjunar.jcommander.state

import java.util.Locale
import scala.annotation.StaticAnnotation

import com.anjunar.jcommander.domain.{Location, PlatformMode, SortKey, SortSpec}
import com.anjunar.scalaee.property.{ListProperty, MapProperty, Property}
import com.anjunar.scalaee.reflection.annotation.{notInherited, reflect}

/** Polymorphic discriminator annotation (`"kind": "<value>"`) resolved via Scala EE Reflection
  * (`Reflection.registry.annotatedWith[stateKind]`, §9.1, §12.2).
  */
@reflect
@notInherited
final class stateKind(val value: String) extends StaticAnnotation

/** Open marker trait so every `ViewKind` in presentation modules contributes its own state class
  * without `jcommander-state` knowing it at compile time (§9.1).
  */
@reflect
trait ViewState

@reflect
enum SplitOrientation:
  case Horizontal, Vertical

  def id: String = this match
    case Horizontal => "horizontal"
    case Vertical   => "vertical"

object SplitOrientation:
  def fromId(id: String): SplitOrientation =
    if id != null && id.equalsIgnoreCase("vertical") then Vertical else Horizontal

/** Layout tree node (`"kind": "split" | "panel"`, §7.1, §9.1). */
@reflect
sealed trait LayoutNode

@reflect
@stateKind("split")
final class SplitLayout extends LayoutNode:
  val orientation = Property[SplitOrientation](SplitOrientation.Horizontal)
  val ratio       = Property[Double](0.5)
  val first       = Property[LayoutNode](new PanelLayout)
  val second      = Property[LayoutNode](new PanelLayout)

object SplitLayout:
  def of(
      firstNode: LayoutNode,
      secondNode: LayoutNode,
      orient: SplitOrientation = SplitOrientation.Horizontal,
      dividerRatio: Double = 0.5
  ): SplitLayout =
    val s = new SplitLayout
    s.orientation.set(orient)
    s.ratio.set(dividerRatio)
    s.first.set(firstNode)
    s.second.set(secondNode)
    s

@reflect
@stateKind("panel")
final class PanelLayout extends LayoutNode:
  val id     = Property[String]("left")
  val active = Property[Int](0)
  val tabs   = ListProperty[ViewState]()

object PanelLayout:
  def of(panelId: String, initialTabs: Seq[ViewState], activeIndex: Int = 0): PanelLayout =
    val p = new PanelLayout
    p.id.set(panelId)
    p.tabs.setAll(initialTabs)
    p.active.set(activeIndex)
    p

@reflect
final case class SortState(
    key: String = "name",
    descending: Boolean = false
):
  def toSpec(foldersFirst: Boolean): SortSpec =
    SortSpec(SortKey.fromId(key).getOrElse(SortKey.Name), descending, foldersFirst)

object SortState:
  def fromSpec(spec: SortSpec): SortState =
    SortState(spec.key.id, spec.descending)

@reflect
final case class KeyBindingOverride(
    key: String,
    command: String,
    when: String = "panel"
)

@reflect
final case class Favorite(
    name: String,
    location: Location
)

@reflect
final case class RemoteProfile(
    id: String,
    host: String,
    port: Int = 22,
    user: String = "",
    auth: String = "key"
)

@reflect
final class GeneralSettings:
  val locale         = Property[String](GeneralSettings.defaultSystemLocale)
  val theme          = Property[String]("system")
  val restoreSession = Property[Boolean](true)

object GeneralSettings:
  def defaultSystemLocale: String =
    val lang = Locale.getDefault.getLanguage.toLowerCase(Locale.ROOT)
    if lang == "de" then "de" else "en"

@reflect
final class PanelSettings:
  val showHidden   = Property[Boolean](false)
  val foldersFirst = Property[Boolean](true)

@reflect
final class OperationSettings:
  val useTrash         = Property[Boolean](true)
  val confirmDelete    = Property[Boolean](true)
  val confirmOverwrite = Property[Boolean](true)

@reflect
final class PlatformSettings:
  val mode     = Property[String](PlatformMode.Auto.id)
  val backends = MapProperty[String, String]()

@reflect
final class Settings:
  val general    = Property[GeneralSettings](new GeneralSettings)
  val panels     = Property[PanelSettings](new PanelSettings)
  val operations = Property[OperationSettings](new OperationSettings)
  val platform   = Property[PlatformSettings](new PlatformSettings)
  val keymap     = ListProperty[KeyBindingOverride]()

@reflect
final class WindowBounds:
  val x         = Property[Double](120.0)
  val y         = Property[Double](80.0)
  val width     = Property[Double](1320.0)
  val height    = Property[Double](780.0)
  val maximized = Property[Boolean](false)

@reflect
final class WindowState:
  val bounds = Property[WindowBounds](new WindowBounds)
  val layout = Property[LayoutNode](SplitLayout.of(PanelLayout.of("left", Nil), PanelLayout.of("right", Nil)))

@reflect
final class Session:
  val windows     = ListProperty[WindowState]()
  val activePanel = Property[String]("left")

@reflect
final class HistoryState:
  val directories    = ListProperty[Location]()
  val searchPatterns = ListProperty[String]()

/** Single application state tree (§1, §9.1) owned by the `AppThread`. */
@reflect
final class AppState:
  val version     = Property[Int](AppState.CurrentVersion)
  val settings    = Property[Settings](new Settings)
  val session     = Property[Session](new Session)
  val favorites   = ListProperty[Favorite]()
  val remotes     = ListProperty[RemoteProfile]()
  val folderSorts = MapProperty[String, SortState]()
  val history     = Property[HistoryState](new HistoryState)

object AppState:
  final val CurrentVersion = 1
