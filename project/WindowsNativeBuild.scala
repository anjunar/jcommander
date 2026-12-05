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
    ("DiscardCopy", "jcn_discard_copy", "int", Vector("void*"))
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
    val cmake = sys.env.getOrElse("CMAKE", "cmake")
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

  private def write(path: File, content: String): Seq[File] = {
    if (!path.isFile || IO.read(path) != content) IO.write(path, content)
    Seq(path)
  }
}
