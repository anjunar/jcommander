package com.anjunar.jcommander.core

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Locale
import scala.annotation.StaticAnnotation
import scala.collection.mutable

import com.anjunar.jcommander.domain.Location
import com.anjunar.jcommander.state.{JsonAst, JsonValue, KeyBindingOverride, StateStore}
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.Instance
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty, computed}
import com.anjunar.scalaee.reflection.{Method, Parameter}
import com.anjunar.scalaee.reflection.annotation.{notInherited, reflect}

/** Marks a method of a [[CommandSet]] bean as an invocable command (§8.1). */
@reflect
@notInherited
final class Command(val id: String) extends StaticAnnotation

/** Marks a capability parameter of a `@Command` method to resolve against the target panel (§8.1). */
@reflect
@notInherited
final class target extends StaticAnnotation

/** Marker trait for beans contributing `@Command` methods (§8.1). */
@reflect
trait CommandSet

final case class KeymapEntry(
    key: String,
    command: String,
    when: String = "panel"
)

@reflect
final case class TransferInput(sources: Vector[Location], destination: Location, promptForDestination: Boolean)

@reflect
trait CommandRegistry:
  def commandIds: Set[String]
  def enabled(id: String): ReadOnlyProperty[Boolean]
  def canExecuteNow(id: String): Boolean
  def execute(id: String): Boolean
  def executeTransfer(id: String, input: TransferInput): Boolean

@ApplicationScoped
class ReflectiveCommandRegistry(
    sets: Instance[CommandSet],
    workspace: Workspace
) extends CommandRegistry:

  private sealed trait ParamSpec
  private object ParamSpec:
    case object WorkspaceRef                     extends ParamSpec
    case object Transfer                         extends ParamSpec
    final case class ActiveCap(cls: Class[?])    extends ParamSpec
    final case class TargetCap(cls: Class[?])    extends ParamSpec

  private final class BoundCommand(
      val id: String,
      val bean: AnyRef,
      val method: Method[Any],
      val params: Vector[ParamSpec]
  ):
    val enabledProp: ReadOnlyProperty[Boolean] =
      if params.forall(_ == ParamSpec.WorkspaceRef) then Property(true)
      else
        computed {
          resolveArguments(workspace.activeView(), workspace.targetView()).isDefined
        }

    def resolveArguments(
        activeOpt: Option[View],
        targetOpt: Option[View],
        transfer: Option[TransferInput] = None
    ): Option[Vector[Any]] =
      val builder = Vector.newBuilder[Any]
      var ok      = true
      var i       = 0
      while ok && i < params.length do
        params(i) match
          case ParamSpec.WorkspaceRef =>
            builder += workspace
          case ParamSpec.Transfer =>
            val input = transfer.orElse {
              for
                selection <- activeOpt.flatMap(_.capability[HasSelection])
                target <- targetOpt.flatMap(_.capability[TransferTarget])
              yield TransferInput(
                selection.effective.iterator.filterNot(_.isParentLink).map(_.location).toVector,
                target.targetLocation,
                promptForDestination = true
              )
            }
            input match
              case Some(value) => builder += value
              case None        => ok = false
          case ParamSpec.ActiveCap(cls) =>
            activeOpt.filter(cls.isInstance) match
              case Some(v) => builder += v
              case None    => ok = false
          case ParamSpec.TargetCap(cls) =>
            targetOpt.filter(cls.isInstance) match
              case Some(v) => builder += v
              case None    => ok = false
        i += 1
      if ok then Some(builder.result()) else None

  private lazy val disabledConst: ReadOnlyProperty[Boolean] = Property(false)

  private lazy val commandsById: Map[String, BoundCommand] =
    val acc = mutable.LinkedHashMap.empty[String, BoundCommand]
    for
      handle <- sets.handles
      desc = handle.bean.beanClass
      m <- desc.methods if m.isAnnotated[Command]
    do
      val cmdId = m.annotation[Command].get.id
      if acc.contains(cmdId) then
        throw new IllegalStateException(
          s"Duplicate @Command('$cmdId') on ${desc.fullName}.${m.name}"
        )
      val beanInstance = handle.get.asInstanceOf[AnyRef]
      val specs = m.parameters.iterator.map(toParamSpec).toVector
      acc.put(cmdId, new BoundCommand(cmdId, beanInstance, m.asInstanceOf[Method[Any]], specs))
    acc.toMap

  private def toParamSpec(p: Parameter): ParamSpec =
    if classOf[Workspace].isAssignableFrom(p.runtimeClass) then ParamSpec.WorkspaceRef
    else if p.runtimeClass == classOf[TransferInput] then ParamSpec.Transfer
    else if p.isAnnotated[target] then ParamSpec.TargetCap(p.runtimeClass)
    else ParamSpec.ActiveCap(p.runtimeClass)

  override def commandIds: Set[String] = commandsById.keySet

  override def enabled(id: String): ReadOnlyProperty[Boolean] =
    commandsById.get(id).fold(disabledConst)(_.enabledProp)

  override def canExecuteNow(id: String): Boolean =
    commandsById
      .get(id)
      .exists(_.resolveArguments(workspace.activeView.get, workspace.targetView.get).isDefined)

  override def execute(id: String): Boolean =
    commandsById.get(id).exists(invoke(_, None))

  override def executeTransfer(id: String, input: TransferInput): Boolean =
    input.sources.nonEmpty && commandsById.get(id).filter(_.params.contains(ParamSpec.Transfer)).exists(invoke(_, Some(input)))

  private def invoke(bound: BoundCommand, transfer: Option[TransferInput]): Boolean =
    bound.resolveArguments(workspace.activeView.get, workspace.targetView.get, transfer) match
      case None => false
      case Some(args) =>
        bound.method.invoke(bound.bean, args*)
        true

/** Data-driven keymap combining `keymap.default.json` with user overrides from `AppState` (§8.2). */
@reflect
trait Keymap:
  def defaultEntries: Vector[KeymapEntry]
  def effectiveEntries: ReadOnlyProperty[Vector[KeymapEntry]]
  def resolve(keySpec: String, contexts: Seq[String]): Option[String]
  def primaryShortcut(commandId: String): ReadOnlyProperty[Option[String]]
  def functionBarSlot(
      ctrl: Boolean,
      alt: Boolean,
      shift: Boolean,
      meta: Boolean,
      slot: Int
  ): ReadOnlyProperty[Option[String]]

@ApplicationScoped
class DefaultKeymap(stateStore: StateStore) extends Keymap:

  override val defaultEntries: Vector[KeymapEntry] = Keymap.loadDefaultResource()

  override val effectiveEntries: ReadOnlyProperty[Vector[KeymapEntry]] =
    computed {
      val overrides = stateStore.state.settings().keymap().asSeq.map { ov =>
        KeymapEntry(Keymap.normalizeKey(ov.key), ov.command, ov.when)
      }
      val overriddenSlots = overrides.map(e => (e.key, e.when)).toSet
      val retained        = defaultEntries.filterNot(d => overriddenSlots.contains((d.key, d.when)))
      overrides.toVector ++ retained
    }

  private val shortcutCache = mutable.HashMap.empty[String, ReadOnlyProperty[Option[String]]]
  private val fnSlotCache   = mutable.HashMap.empty[(Boolean, Boolean, Boolean, Boolean, Int), ReadOnlyProperty[Option[String]]]

  override def resolve(keySpec: String, contexts: Seq[String]): Option[String] =
    val norm    = Keymap.normalizeKey(keySpec)
    val entries = effectiveEntries.get
    contexts.iterator
      .flatMap(ctx => entries.find(e => e.key == norm && e.when == ctx).map(_.command))
      .nextOption()

  override def primaryShortcut(commandId: String): ReadOnlyProperty[Option[String]] =
    shortcutCache.getOrElseUpdate(
      commandId,
      computed {
        effectiveEntries().find(_.command == commandId).map(_.key)
      }
    )

  override def functionBarSlot(
      ctrl: Boolean,
      alt: Boolean,
      shift: Boolean,
      meta: Boolean,
      slot: Int
  ): ReadOnlyProperty[Option[String]] =
    fnSlotCache.getOrElseUpdate(
      (ctrl, alt, shift, meta, slot),
      computed {
        if slot < 1 || slot > 10 then None
        else
          val prefix = new java.lang.StringBuilder()
          if ctrl then prefix.append("Ctrl+")
          if alt then prefix.append("Alt+")
          if shift then prefix.append("Shift+")
          if meta then prefix.append("Meta+")
          prefix.append('F').append(slot)
          val chord   = prefix.toString
          val entries = effectiveEntries()
          Iterator("view:list", "panel", "global")
            .flatMap(context => entries.find(e => e.key == chord && e.when == context))
            .nextOption()
            .map(_.command)
      }
    )

object Keymap:
  final val DefaultResourcePath = "/com/anjunar/jcommander/core/keymap.default.json"

  def loadDefaultResource(): Vector[KeymapEntry] =
    val stream = Option(getClass.getResourceAsStream(DefaultResourcePath)).getOrElse(
      throw new IllegalStateException(s"Missing default keymap resource: $DefaultResourcePath")
    )
    val text =
      try new String(stream.readAllBytes(), UTF_8)
      finally stream.close()
    JsonAst.parse(text) match
      case Right(JsonValue.JArr(items)) =>
        items.flatMap {
          case JsonValue.JObj(f) =>
            for
              k <- f.get("key").flatMap(_.asString)
              c <- f.get("command").flatMap(_.asString)
            yield KeymapEntry(
              key = normalizeKey(k),
              command = c,
              when = f.get("when").flatMap(_.asString).getOrElse("panel")
            )
          case _ => None
        }
      case other =>
        throw new IllegalStateException(s"Invalid keymap.default.json structure: $other")

  /** Normalizes key specifications to match `scala-jfx` `KeyChord.format` ("Ctrl+Shift+F", "F5"). */
  def normalizeKey(raw: String): String =
    if raw == null then ""
    else
      val trimmed = raw.trim
      if trimmed.isEmpty then ""
      else if trimmed == "+" then "+"
      else
        val parts = splitPlus(trimmed)
        if parts.isEmpty then ""
        else
          var ctrl  = false
          var alt   = false
          var shift = false
          var meta  = false
          parts.dropRight(1).foreach { m =>
            m.toLowerCase(Locale.ROOT) match
              case "ctrl" | "control" | "strg"      => ctrl = true
              case "alt" | "option"                 => alt = true
              case "shift" | "umschalt"             => shift = true
              case "meta" | "cmd" | "win" | "super" => meta = true
              case _                                => ()
          }
          val keyPart = normalizeKeyToken(parts.last)
          val b       = new java.lang.StringBuilder()
          if ctrl then b.append("Ctrl+")
          if alt then b.append("Alt+")
          if shift then b.append("Shift+")
          if meta then b.append("Meta+")
          b.append(keyPart)
          b.toString

  private def normalizeKeyToken(token: String): String =
    token.toLowerCase(Locale.ROOT) match
      case "enter" | "return"                       => "Enter"
      case "esc" | "escape"                         => "Escape"
      case "backspace" | "back_space"               => "Backspace"
      case "tab"                                    => "Tab"
      case "space"                                  => "Space"
      case "del" | "delete"                         => "Delete"
      case "ins" | "insert"                         => "Insert"
      case "home"                                   => "Home"
      case "end"                                    => "End"
      case "pgup" | "pageup" | "page_up"            => "PageUp"
      case "pgdn" | "pagedown" | "page_down"        => "PageDown"
      case "up"                                     => "Up"
      case "down"                                   => "Down"
      case "left"                                   => "Left"
      case "right"                                  => "Right"
      case "\\" | "backslash" | "back_slash"        => "\\"
      case "/" | "slash"                            => "/"
      case "." | "period"                           => "."
      case "`" | "grave" | "backquote" | "back_quote" => "`"
      case "*" | "asterisk" | "multiply"            => "*"
      case "+" | "plus"                             => "+"
      case "-" | "minus"                            => "-"
      case fn if fn.startsWith("f") && fn.drop(1).toIntOption.exists(n => n >= 1 && n <= 24) =>
        "F" + fn.drop(1).toInt
      case single if single.length == 1 && single.charAt(0).isLetter =>
        single.toUpperCase(Locale.ROOT)
      case other =>
        other.capitalize

  private def splitPlus(input: String): Vector[String] =
    val b     = Vector.newBuilder[String]
    var i     = 0
    var start = 0
    val len   = input.length
    while i < len do
      if input.charAt(i) == '+' then
        if i > start then
          b += input.substring(start, i).trim
          start = i + 1
        else if i == len - 1 then
          b += "+"
          start = len
      i += 1
    if start < len then b += input.substring(start).trim
    b.result().filter(_.nonEmpty)
