package com.anjunar.jcommander.presentation

import com.anjunar.jcommander.core.Keymap
import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.state.ToolDefinition
import com.anjunar.scalaee.property.{ListProperty, Property, ReadOnlyListProperty, ReadOnlyProperty, Subscription, computed}

/** View-model of the dialog "Eigene Werkzeuge", without JavaFX: the list of tools, the fields of the
  * chosen one, and the command line it would start with right now (`context`).
  */
final class ToolsModel(initial: Seq[ToolDefinition], context: ToolContext):
  private val list = ListProperty.from(initial)

  val tools: ReadOnlyListProperty[ToolDefinition] = list

  /** Index of the tool the fields show; -1 without tools. */
  val selected: Property[Int] = Property(if initial.nonEmpty then 0 else -1)

  // The fields of the chosen tool, bound two-way by the dialog.
  val name: Property[String]      = Property("")
  val program: Property[String]   = Property("")
  val arguments: Property[String] = Property("")
  val directory: Property[String] = Property("")
  val key: Property[String]       = Property("")

  private var loading = false

  private def current: Option[ToolDefinition] = Option.when(list.snapshot.indices.contains(selected.get))(list(selected.get))

  private def load(): Unit =
    loading = true
    try
      val tool = current
      Property.batch {
        name.set(tool.fold("")(_.name))
        program.set(tool.fold("")(_.program))
        arguments.set(tool.fold("")(_.arguments))
        directory.set(tool.fold("")(_.directory))
        key.set(tool.fold("")(_.key))
      }
    finally loading = false

  private def edit(change: ToolDefinition => ToolDefinition): Unit =
    if !loading then current.foreach(tool => list.update(selected.get, change(tool)))

  private val subscriptions: Seq[Subscription] = Seq(
    selected.onChange((_, _) => load()),
    name.onChange((_, value) => edit(_.copy(name = value))),
    program.onChange((_, value) => edit(_.copy(program = value))),
    arguments.onChange((_, value) => edit(_.copy(arguments = value))),
    directory.onChange((_, value) => edit(_.copy(directory = value))),
    key.onChange((_, value) => edit(_.copy(key = value)))
  )
  load()

  /** The command line of the chosen tool for the file under the cursor and the panels now, or why
    * it cannot start.
    */
  val preview: ReadOnlyProperty[Either[Message, String]] = computed {
    val at = selected()
    val all = list().asSeq
    if !all.indices.contains(at) then Left(Message.of("tool.none"))
    else
      val tool = all(at)
      ToolCommandLine.build(tool.program, tool.arguments, tool.directory, context).map { launch =>
        ToolLaunch.show(launch) + launch.directory.fold("")(folder => s"   ($folder)")
      }
  }

  /** Every tool has a name and a program, and no two share a key. */
  val problem: ReadOnlyProperty[Option[Message]] = computed {
    val all = list().asSeq
    val keys = all.map(tool => Keymap.normalizeKey(tool.key)).filter(_.nonEmpty)
    all.find(tool => tool.name.trim.isEmpty || tool.program.trim.isEmpty) match
      case Some(tool) if tool.name.trim.isEmpty => Some(Message.of("tool.noName"))
      case Some(tool)                           => Some(Message.of("tool.noProgramFor", "name" -> tool.name.trim))
      case None =>
        keys.diff(keys.distinct).headOption.map(key => Message.of("tool.sameKey", "key" -> key))
  }

  /** A new tool after the others, chosen for editing. */
  def add(name: String): Unit =
    val taken = list.snapshot.map(_.id).toSet
    val id    = Iterator.from(1).map(n => s"tool$n").find(id => !taken(id)).get
    list.add(ToolDefinition(id, name, ""))
    selected.set(list.size - 1)
    load()

  def remove(): Unit =
    val at = selected.get
    if list.snapshot.indices.contains(at) then
      list.removeAt(at)
      selected.set(math.min(at, list.size - 1))
      load()

  /** Moves the chosen tool up (`-1`) or down (`1`) in the menu order. */
  def move(delta: Int): Unit =
    val at = selected.get
    val to = at + delta
    if list.snapshot.indices.contains(at) && list.snapshot.indices.contains(to) then
      list.move(at, to)
      selected.set(to)

  /** The tools to save: names and fields trimmed, keys written the way the keymap writes them. */
  def result: Vector[ToolDefinition] =
    list.snapshot.map { tool =>
      tool.copy(
        name = tool.name.trim,
        program = tool.program.trim,
        arguments = tool.arguments.trim,
        directory = tool.directory.trim,
        key = Keymap.normalizeKey(tool.key)
      )
    }

  def close(): Unit = subscriptions.foreach(_.close())
