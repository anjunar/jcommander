package com.anjunar.jcommander.domain

import org.scalatest.funsuite.AnyFunSuite

final class ToolCommandLineSpec extends AnyFunSuite:
  private val report = ToolFile(Some("/home/ana/docs/report.final.txt"), "report.final.txt")
  private val notes  = ToolFile(Some("/home/ana/docs/my notes.md"), "my notes.md")
  private val context = ToolContext(
    folder = Some("/home/ana/docs"),
    target = Some("/home/ana/backup"),
    current = Some(report),
    selection = Seq(report, notes)
  )

  private def build(program: String, arguments: String, directory: String = "", in: ToolContext = context) =
    ToolCommandLine.build(program, arguments, directory, in)

  test("each placeholder stands for the cursor, the panels or the selection"):
    val launch = build("idea", "%p %n %o %e %d %t %%").toOption.get
    assert(launch.program == "idea")
    assert(
      launch.arguments == Vector(
        "/home/ana/docs/report.final.txt",
        "report.final.txt",
        "report.final",
        "txt",
        "/home/ana/docs",
        "/home/ana/backup",
        "%"
      )
    )
    assert(launch.directory.contains("/home/ana/docs"))

  test("quotes keep spaces in one argument; a lone %s is one argument per selected entry"):
    val launch = build("code", "--goto \"%d/a b\" %s").toOption.get
    assert(launch.arguments == Vector("--goto", "/home/ana/docs/a b", "/home/ana/docs/report.final.txt", "/home/ana/docs/my notes.md"))

  test("inside a longer argument the selection is joined by spaces"):
    val launch = build("tool", "--files=%s").toOption.get
    assert(launch.arguments == Vector("--files=/home/ana/docs/report.final.txt /home/ana/docs/my notes.md"))

  test("placeholders work in the program and the folder; other percent sequences stay"):
    val launch = build("%d/run.sh", "%PATH% 50%", "%t").toOption.get
    assert(launch.program == "/home/ana/docs/run.sh")
    assert(launch.arguments == Vector("%PATH%", "50%"))
    assert(launch.directory.contains("/home/ana/backup"))

  test("a name without dot or with only a leading dot has no extension"):
    val plain  = context.copy(current = Some(ToolFile(Some("/x/Makefile"), "Makefile")))
    val hidden = context.copy(current = Some(ToolFile(Some("/x/.bashrc"), ".bashrc")))
    assert(build("e", "%o|%e", in = plain).toOption.get.arguments == Vector("Makefile|"))
    assert(build("e", "%o|%e", in = hidden).toOption.get.arguments == Vector(".bashrc|"))

  test("problems: no program, open quote, no file, no local path"):
    assert(build("  ", "%p").left.toOption.map(_.key).contains("tool.noProgram"))
    assert(build("idea", "\"%p").left.toOption.map(_.key).contains("tool.unclosedQuote"))
    val empty = ToolContext(Some("/x"), None, None, Nil)
    assert(build("idea", "%p", in = empty).left.toOption.map(_.key).contains("tool.noFile"))
    assert(build("idea", "%s", in = empty).left.toOption.map(_.key).contains("tool.noFile"))
    assert(build("idea", "%t", in = empty).left.toOption.map(_.key).contains("tool.notLocal"))
    val archived = context.copy(current = Some(ToolFile(None, "inner.txt")))
    val problem  = build("idea", "%p", in = archived).left.toOption.get
    assert(problem.key == "tool.notLocalFile")
    // the name still works without a local path
    assert(build("idea", "%n", in = archived).toOption.get.arguments == Vector("inner.txt"))

  test("without a start folder a tool starts in the folder of the active panel, or nowhere special"):
    assert(build("idea", "").toOption.get.directory.contains("/home/ana/docs"))
    assert(build("idea", "", in = context.copy(folder = None)).toOption.get.directory.isEmpty)

  test("split drops quotes and joins quoted parts"):
    assert(ToolCommandLine.split("  a  \"b c\"  d\"e f\"g \"\" ").toOption.get == Vector("a", "b c", "de fg", ""))

  test("show quotes arguments with spaces, quotes or nothing in them"):
    val line = ToolLaunch.show(ToolLaunch("C:\\Program Files\\x.exe", Vector("-a", "my file", "", "say \"hi\""), None))
    assert(line == "\"C:\\Program Files\\x.exe\" -a \"my file\" \"\" \"say \\\"hi\\\"\"")
