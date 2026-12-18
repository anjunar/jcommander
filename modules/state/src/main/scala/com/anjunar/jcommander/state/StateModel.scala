package com.anjunar.jcommander.state

import java.util.Locale

import com.anjunar.jcommander.domain.{Location, PlatformMode, SortKey, SortSpec}
import com.anjunar.scalaee.json.mapper.annotation.JsonTypeName
import com.anjunar.scalaee.property.{ListProperty, MapProperty, Property}
import com.anjunar.scalaee.reflection.annotation.reflect

/** Open marker trait so every `ViewKind` in presentation modules contributes its own state class
  * without `jcommander-state` knowing it at compile time (§9.1). Each one names itself in `config.json` with
  * `@JsonTypeName` (`"kind": "list"`); the JSON mapper finds them through Reflection (`subtypesOf[ViewState]`).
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
@JsonTypeName("split")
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
@JsonTypeName("panel")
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

/** A program of the user's own (Tools menu, command palette, its own key): `program`, `arguments` and `directory`
  * hold placeholders such as `%p` for the file under the cursor (see `ToolCommandLine`). An empty `directory` starts
  * the program in the folder of the active panel; `key` is a shortcut such as `Ctrl+Alt+I`, or empty.
  */
@reflect
final case class ToolDefinition(
    id: String,
    name: String,
    program: String,
    arguments: String = "",
    directory: String = "",
    key: String = ""
)

@reflect
final case class Favorite(
    name: String,
    location: Location
)

/** A saved server (§9.1 `remotes[]`). `protocol`: `sftp`, `webdav`, `smb` or `s3`; `directory` is the start folder of
  * SFTP, the path of the WebDAV root, the share (and folder) of SMB, the bucket (and prefix) of S3. `tls` (HTTPS) and
  * `region` concern WebDAV and S3.
  */
@reflect
final case class RemoteProfile(
    id: String,
    host: String,
    port: Int = 22,
    user: String = "",
    auth: String = "key",
    keyFile: String = "",
    directory: String = "",
    protocol: String = "sftp",
    tls: Boolean = true,
    region: String = ""
)

@reflect
final class GeneralSettings:
  /** The UI language as a language tag (`"de"`, `"zh-CN"`), or [[GeneralSettings.SystemLocale]] to follow the system. */
  val locale         = Property[String](GeneralSettings.SystemLocale)
  val theme          = Property[String]("system")
  val restoreSession = Property[Boolean](true)

object GeneralSettings:
  /** The `locale` that follows the language of the system, also the default. */
  val SystemLocale: String = "system"

  /** Whether a `locale` setting follows the system (also when it is missing). */
  def followsSystem(code: String | Null): Boolean =
    code == null || code.isBlank || code.equalsIgnoreCase(SystemLocale)

  /** Java's locale for dates and numbers under a `locale` setting: the system's formats when the setting follows the
    * system or names the system's own language (so that "de" on an Austrian system keeps the Austrian formats),
    * otherwise those of the chosen language.
    */
  def formatLocale(code: String | Null): Locale =
    val system = Locale.getDefault(Locale.Category.FORMAT)
    if followsSystem(code) then system
    else
      val chosen = Locale.forLanguageTag(code)
      val sameLanguage = chosen.getLanguage == system.getLanguage
      if sameLanguage && (chosen.getCountry.isEmpty || chosen.getCountry == system.getCountry) then system else chosen

@reflect
final class PanelSettings:
  val showHidden   = Property[Boolean](false)
  val foldersFirst = Property[Boolean](true)
  /** `"theme"`: the line icons of the design; `"system"`: the icons of the operating system (§5.2), the default.
    * Where the system has no icons (no icon theme, no backend), the design's icons stand in.
    */
  val iconStyle    = Property[String]("system")

/** Limits of the viewer and editor (§10): modes that read a whole file stop at these sizes. */
@reflect
final class ViewerSettings:
  val parseLimitMb  = Property[Int](32)
  val imageLimitMb  = Property[Int](64)
  val editorLimitMb = Property[Int](16)
  /** Who writes comments and tracked changes in documents; empty stands for the name the system knows the user by. */
  val author        = Property[String]("")
  val wrapLines     = Property[Boolean](false)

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
  val viewer     = Property[ViewerSettings](new ViewerSettings)
  val platform   = Property[PlatformSettings](new PlatformSettings)
  val keymap     = ListProperty[KeyBindingOverride]()
  /** The user's own tools, in menu order (since version 3). */
  val tools      = ListProperty[ToolDefinition]()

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
  /** Recent name patterns of the search dialog, newest first (§11). */
  val searchPatterns = ListProperty[String]()
  /** Exclusion list of the last search, as typed (`target, .git`). */
  val searchExcludes = Property[String]("")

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
  /** 2: system icons by default ([[SystemIconsByDefault]]); 3: the user's own tools ([[CustomToolsAdded]]); 4: servers
    * with a protocol ([[RemoteProtocolsAdded]]).
    */
  final val CurrentVersion = 4
