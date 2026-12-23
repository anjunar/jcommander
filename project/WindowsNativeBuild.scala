import sbt.*
import scala.sys.process.Process

object WindowsNativeBuild {
  private val exports = Vector(
    ("AbiVersion", "jcn_abi_version", "int", Vector.empty),
    ("ListVolumes", "jcn_list_volumes", "int", Vector("void*", "int", "void*")),
    ("WatchOpen", "jcn_watch_open", "int", Vector("void*", "void*")),
    ("WatchPoll", "jcn_watch_poll", "int", Vector("void*", "int", "void*")),
    ("WatchClose", "jcn_watch_close", "void", Vector("void*")),
    ("CopyOpen", "jcn_copy_open", "int", Vector("void*", "void*", "void*")),
    ("CopyPoll", "jcn_copy_poll", "int", Vector("void*", "int", "int", "void*")),
    ("CopyClose", "jcn_copy_close", "void", Vector("void*")),
    ("MoveNew", "jcn_move_new", "int", Vector("void*", "void*")),
    ("DiscardCopy", "jcn_discard_copy", "int", Vector("void*")),
    // ABI 3: shell, COM and terminal
    ("Shutdown", "jcn_shutdown", "void", Vector.empty),
    ("ShellOpOpen", "jcn_shell_op_open", "int", Vector("int", "void*", "void*", "void*")),
    ("ShellOpPoll", "jcn_shell_op_poll", "int", Vector("void*", "int", "int", "void*", "void*")),
    ("ShellOpProgress", "jcn_shell_op_progress", "int", Vector("void*", "void*", "void*")),
    ("ShellOpClose", "jcn_shell_op_close", "void", Vector("void*")),
    ("ShellOpen", "jcn_shell_open", "int", Vector("void*")),
    ("ShellProperties", "jcn_shell_properties", "int", Vector("void*")),
    ("ShellOpenWith", "jcn_shell_open_with", "int", Vector("void*")),
    ("ShellContextMenu", "jcn_shell_context_menu", "int", Vector("void*", "int", "int", "void*")),
    ("ShellResolveLink", "jcn_shell_resolve_link", "int", Vector("void*", "void*", "int", "void*")),
    ("Icon", "jcn_icon", "int", Vector("void*", "int", "int", "void*", "int")),
    ("ClipboardWrite", "jcn_clipboard_write", "int", Vector("void*", "int")),
    ("ClipboardRead", "jcn_clipboard_read", "int", Vector("void*", "int", "void*", "void*")),
    ("TaskbarProgress", "jcn_taskbar_progress", "int", Vector("void*", "int", "int", "int")),
    ("SecretStore", "jcn_secret_store", "int", Vector("void*", "void*", "int")),
    ("SecretLoad", "jcn_secret_load", "int", Vector("void*", "void*", "int", "void*")),
    ("SecretRemove", "jcn_secret_remove", "int", Vector("void*")),
    ("PtyOpen", "jcn_pty_open", "int", Vector("void*", "void*", "int", "int", "void*")),
    ("PtyRead", "jcn_pty_read", "int", Vector("void*", "void*", "int", "int", "void*")),
    ("PtyWrite", "jcn_pty_write", "int", Vector("void*", "void*", "int")),
    ("PtyResize", "jcn_pty_resize", "int", Vector("void*", "int", "int")),
    ("PtyStatus", "jcn_pty_status", "int", Vector("void*", "void*", "void*")),
    ("PtyKill", "jcn_pty_kill", "void", Vector("void*")),
    ("PtyClose", "jcn_pty_close", "void", Vector("void*"))
  )

  val libraryName = "jcommander_native.dll"
  val propertyName = "jcommander.native.library"

  def output(base: File): File = base / "target" / "native" / "windows-x64"

  def launchOptions(base: File): Seq[String] = {
    val library = sys.props.getOrElse(propertyName, (output(base) / libraryName).getAbsolutePath)
    Seq(s"-D$propertyName=$library")
  }

  def generateBindings(directory: File): Seq[File] = {
    val source = directory / "com" / "anjunar" / "jcommander" / "platform" / "windows" / "WindowsFunction.scala"
    val layouts = Map("int" -> "JAVA_INT", "void*" -> "ADDRESS")
    val cases = exports.map { case (id, name, result, params) =>
      val descriptor = if (result == "void") s"ofVoid(${params.map(layouts).mkString(", ")})"
        else s"of(${(result +: params).map(layouts).mkString(", ")})"
      s"""  case $id extends WindowsFunction("$name", FunctionDescriptor.$descriptor)"""
    }
    write(source, Seq(
      "package com.anjunar.jcommander.platform.windows",
      "",
      "import java.lang.foreign.FunctionDescriptor",
      "import java.lang.foreign.ValueLayout.{ADDRESS, JAVA_INT}",
      "",
      "private[windows] enum WindowsFunction(val exportName: String, val descriptor: FunctionDescriptor):"
    ).concat(cases).mkString("", "\n", "\n"))
  }

  def generateMetadata(directory: File): Seq[File] = {
    val metadata = directory / "META-INF" / "native-image" / "com.anjunar" / "jcommander-platform-windows" /
      "reachability-metadata.json"
    val signatures = exports.map { case (_, _, result, params) => result -> params }.distinct
    val entries = signatures.map { case (result, params) =>
      val parameters = params.mkString(if (params.nonEmpty) "[\"" else "[", "\", \"", if (params.nonEmpty) "\"]" else "]")
      s"""      {"returnType": "$result", "parameterTypes": $parameters}"""
    }
    write(metadata, entries.mkString("{\n  \"foreign\": {\n    \"downcalls\": [\n", ",\n", "\n    ]\n  }\n}\n"))
  }

  def build(base: File, log: Logger): File = {
    val cmake = sys.env.getOrElse("CMAKE", locateCMake(base))
    val buildDir = base / "target" / "native-build" / "windows-x64"
    def run(args: String*): Unit = {
      val exit = Process(cmake +: args, base).!
      if (exit != 0) sys.error(s"CMake exited with code $exit")
    }

    log.info("Building the Windows native library")
    run("-S", (base / "native").getAbsolutePath, "-B", buildDir.getAbsolutePath)
    run("--build", buildDir.getAbsolutePath, "--config", "Release")
    run("--install", buildDir.getAbsolutePath, "--config", "Release", "--prefix", output(base).getAbsolutePath)
    output(base) / libraryName
  }

  // `cmake` on the PATH, else a local copy in target/native-tools/cmake-*/bin.
  private def locateCMake(base: File): String = {
    val onPath = sys.env.get("PATH").toSeq.flatMap(_.split(java.io.File.pathSeparator)).exists { directory =>
      Seq("cmake.exe", "cmake").exists(name => new File(directory, name).isFile)
    }
    if (onPath) "cmake"
    else {
      val local = Option((base / "target" / "native-tools").listFiles()).toSeq.flatten
        .filter(_.getName.startsWith("cmake-")).sortBy(_.getName).reverse
        .map(_ / "bin" / "cmake.exe").find(_.isFile)
      local.map(_.getAbsolutePath).getOrElse("cmake")
    }
  }

  private def write(path: File, content: String): Seq[File] = {
    if (!path.isFile || IO.read(path) != content) IO.write(path, content)
    Seq(path)
  }
}
