package com.anjunar.jcommander.domain

/** A file the placeholders of a tool refer to: its local path (none inside archives and on servers)
  * and its name.
  */
final case class ToolFile(path: Option[String], name: String)

/** What the placeholders of a tool stand for when it starts: the folders of the active and the
  * other panel, the file under the cursor and the selection (marked entries, else the one under
  * the cursor). Paths are local paths; `None` where the panel shows no local folder.
  */
final case class ToolContext(
    folder: Option[String],
    target: Option[String],
    current: Option[ToolFile],
    selection: Seq[ToolFile]
)

/** A tool ready to start: the program, one string per argument, and the working folder. */
final case class ToolLaunch(program: String, arguments: Vector[String], directory: Option[String])

/** The placeholders of the user's own tools and how a tool's command line is put together.
  *
  * | `%p` | path of the file under the cursor      | `%n` | its name                       |
  * |------|----------------------------------------|------|--------------------------------|
  * | `%o` | its name without extension             | `%e` | its extension                  |
  * | `%d` | folder of the active panel             | `%t` | folder of the other panel      |
  * | `%s` | paths of the selected entries          | `%%` | a percent sign                 |
  *
  * Arguments are separated by spaces; double quotes keep spaces in one argument and are dropped.
  * An argument that is just `%s` becomes one argument per selected entry; inside a longer argument
  * the paths are joined by spaces. Other `%` sequences (`%PATH%`) stay as they are.
  */
object ToolCommandLine:
  val Placeholders: Seq[Char] = Seq('p', 'n', 'o', 'e', 'd', 't', 's')

  /** The command line of a tool in `context`; a message when a placeholder has nothing to stand for. */
  def build(program: String, arguments: String, directory: String, context: ToolContext): Either[Message, ToolLaunch] =
    for
      executable <- expand(program.trim, context)
      _          <- Either.cond(executable.nonEmpty, (), Message.of("tool.noProgram"))
      tokens     <- split(arguments)
      expanded   <- sequence(tokens.map { token =>
                      if token == "%s" then paths(context.selection).map(_.toVector)
                      else expand(token, context).map(Vector(_))
                    })
      folder <-
        if directory.trim.isEmpty then Right(context.folder)
        else expand(directory.trim, context).map(Some(_))
    yield ToolLaunch(executable, expanded.flatten, folder.filter(_.nonEmpty))

  /** The arguments as typed: split at spaces outside double quotes, quotes dropped. */
  def split(text: String): Either[Message, Vector[String]] =
    val out     = Vector.newBuilder[String]
    val current = new StringBuilder
    var quoted  = false
    var started = false
    text.foreach { c =>
      if c == '"' then
        quoted = !quoted
        started = true
      else if c.isWhitespace && !quoted then
        if started then out += current.toString
        current.clear()
        started = false
      else
        current += c
        started = true
    }
    if quoted then Left(Message.of("tool.unclosedQuote"))
    else
      if started then out += current.toString
      Right(out.result())

  private def expand(text: String, context: ToolContext): Either[Message, String] =
    val out = new StringBuilder
    var i   = 0
    var problem = Option.empty[Message]
    while problem.isEmpty && i < text.length do
      val c = text.charAt(i)
      if c == '%' && i + 1 < text.length then
        val code = text.charAt(i + 1)
        val value: Either[Message, String] = code match
          case '%' => Right("%")
          case 'p' => current(context).flatMap(path)
          case 'n' => current(context).map(_.name)
          case 'o' => current(context).map(file => baseAndExtension(file.name)._1)
          case 'e' => current(context).map(file => baseAndExtension(file.name)._2)
          case 'd' => context.folder.toRight(Message.of("tool.notLocal", "placeholder" -> "%d"))
          case 't' => context.target.toRight(Message.of("tool.notLocal", "placeholder" -> "%t"))
          case 's' => paths(context.selection).map(_.mkString(" "))
          case _   => Right(s"%$code")
        value match
          case Right(part) =>
            out ++= part
            i += 2
          case Left(message) => problem = Some(message)
      else
        out += c
        i += 1
    problem.toLeft(out.toString)

  private def current(context: ToolContext): Either[Message, ToolFile] =
    context.current.toRight(Message.of("tool.noFile"))

  private def path(file: ToolFile): Either[Message, String] =
    file.path.toRight(Message.of("tool.notLocalFile", "name" -> file.name))

  private def paths(files: Seq[ToolFile]): Either[Message, Seq[String]] =
    if files.isEmpty then Left(Message.of("tool.noFile")) else sequence(files.map(path))

  private def sequence[A](parts: Seq[Either[Message, A]]): Either[Message, Vector[A]] =
    parts.foldLeft(Right(Vector.empty[A]): Either[Message, Vector[A]]) { (all, next) =>
      for done <- all; value <- next yield done :+ value
    }

  /** `name.ext` → (`name`, `ext`); a name without a dot, or only one at the start, has no extension. */
  private def baseAndExtension(name: String): (String, String) =
    name.lastIndexOf('.') match
      case dot if dot > 0 => (name.substring(0, dot), name.substring(dot + 1))
      case _              => (name, "")

object ToolLaunch:
  /** The command line as a shell would show it: arguments with spaces or quotes in double quotes. */
  def show(launch: ToolLaunch): String =
    def quoted(part: String): String =
      if part.isEmpty || part.exists(c => c.isWhitespace || c == '"') then "\"" + part.replace("\"", "\\\"") + "\"" else part
    (launch.program +: launch.arguments).map(quoted).mkString(" ")
