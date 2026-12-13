package com.anjunar.jcommander.presentation

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.state.ToolDefinition

final class ToolsModelSpec extends AnyFunSuite:
  private val context = ToolContext(
    folder = Some("/work"),
    target = Some("/other"),
    current = Some(ToolFile(Some("/work/Main.scala"), "Main.scala")),
    selection = Seq(ToolFile(Some("/work/Main.scala"), "Main.scala"))
  )
  private val idea = ToolDefinition("tool1", "IntelliJ", "idea", "--line 1 %p")
  private val diff = ToolDefinition("tool2", "Diff", "meld", "%d %t", "/tmp", "F12")

  test("the fields show the chosen tool and write back into it"):
    val model = new ToolsModel(Seq(idea, diff), context)
    assert(model.selected.get == 0)
    assert(model.name.get == "IntelliJ")
    assert(model.program.get == "idea")
    model.selected.set(1)
    assert(model.name.get == "Diff")
    assert(model.directory.get == "/tmp")
    assert(model.key.get == "F12")
    model.arguments.set("%t %d")
    assert(model.tools.snapshot(1).arguments == "%t %d")
    assert(model.tools.snapshot(0) == idea)
    model.close()

  test("the preview shows the command line for the cursor and the panels, or why it cannot start"):
    val model = new ToolsModel(Seq(idea, diff), context)
    assert(model.preview.get == Right("idea --line 1 /work/Main.scala   (/work)"))
    model.selected.set(1)
    assert(model.preview.get == Right("meld /work /other   (/tmp)"))
    model.arguments.set("\"%d")
    assert(model.preview.get.left.toOption.map(_.key).contains("tool.unclosedQuote"))
    model.close()
    val empty = new ToolsModel(Nil, context)
    assert(empty.selected.get == -1)
    assert(empty.preview.get.left.toOption.map(_.key).contains("tool.none"))
    empty.close()

  test("new tools get free IDs; remove and move keep the choice in the list"):
    val model = new ToolsModel(Seq(idea), context)
    model.add("New tool")
    assert(model.tools.size == 2)
    assert(model.selected.get == 1)
    assert(model.tools.snapshot(1).id == "tool2")
    assert(model.name.get == "New tool")
    assert(model.program.get == "")
    model.move(-1)
    assert(model.tools.snapshot.map(_.id) == Vector("tool2", "tool1"))
    assert(model.selected.get == 0)
    model.move(-1) // already first
    assert(model.selected.get == 0)
    model.remove()
    assert(model.tools.snapshot.map(_.id) == Vector("tool1"))
    assert(model.selected.get == 0)
    assert(model.name.get == "IntelliJ")
    model.add("again")
    assert(model.tools.snapshot(1).id == "tool2")
    model.remove()
    model.remove()
    assert(model.tools.isEmpty)
    assert(model.selected.get == -1)
    assert(model.name.get == "")
    model.close()

  test("a tool without name or program, or two tools on one key, cannot be saved"):
    val model = new ToolsModel(Seq(idea, diff), context)
    assert(model.problem.get.isEmpty)
    model.add("")
    assert(model.problem.get.map(_.key).contains("tool.noName"))
    model.name.set("Shell")
    assert(model.problem.get.contains(Message.of("tool.noProgramFor", "name" -> "Shell")))
    model.program.set("bash")
    assert(model.problem.get.isEmpty)
    model.key.set("f12")
    assert(model.problem.get.contains(Message.of("tool.sameKey", "key" -> "F12")))
    model.key.set("ctrl+f12")
    assert(model.problem.get.isEmpty)
    model.close()

  test("the result trims the fields and writes keys the way the keymap does"):
    val model = new ToolsModel(Seq(idea), context)
    model.name.set("  IDEA ")
    model.program.set(" idea64.exe ")
    model.key.set("alt+i")
    assert(model.result == Vector(ToolDefinition("tool1", "IDEA", "idea64.exe", "--line 1 %p", "", "Alt+I")))
    model.close()
