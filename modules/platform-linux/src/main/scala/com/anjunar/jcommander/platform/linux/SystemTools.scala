package com.anjunar.jcommander.platform.linux

import java.io.File
import java.lang.ProcessBuilder.Redirect
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import scala.util.Using

import com.anjunar.jcommander.domain.{VfsError, VfsException}

/** Programs of the system that the Linux backends drive (`gio`, `pkexec`, `secret-tool` …). */
private[linux] object SystemTools:
  final case class Result(exit: Int, out: String, err: String):
    def ok: Boolean = exit == 0

  /** The executable `name` on the `PATH`, if there is one. */
  def find(name: String): Option[Path] =
    Option(System.getenv("PATH")).toSeq
      .flatMap(_.split(File.pathSeparator))
      .filter(_.nonEmpty)
      .map(directory => Paths.get(directory, name))
      .find(Files.isExecutable(_))

  def onPath(name: String): Boolean = find(name).isDefined

  /** Runs a program to its end, feeding `input` to its standard input. */
  def run(command: Seq[String], input: Option[Array[Byte]] = None, timeoutSeconds: Long = 60): Result =
    val process =
      try new ProcessBuilder(command*).start()
      catch case e: java.io.IOException => throw VfsException(VfsError.Unsupported(command.head))
    val errors = new AtomicReference[String]("")
    val reader = Thread.ofVirtual().start(() => errors.set(new String(process.getErrorStream.readAllBytes(), UTF_8)))
    Using.resource(process.getOutputStream)(out => input.foreach(out.write))
    val output = new String(process.getInputStream.readAllBytes(), UTF_8)
    if !process.waitFor(timeoutSeconds, TimeUnit.SECONDS) then
      process.destroyForcibly()
      throw VfsException(VfsError.IoFailure(s"${command.head} did not finish"))
    reader.join()
    Result(process.exitValue(), output, errors.get)

  /** Starts a program that may stay in the background (clipboard owners); its output is dropped. */
  def feed(command: Seq[String], input: Array[Byte]): Boolean =
    val process = new ProcessBuilder(command*)
      .redirectOutput(Redirect.DISCARD)
      .redirectError(Redirect.DISCARD)
      .start()
    Using.resource(process.getOutputStream)(_.write(input))
    // `xclip` and `wl-copy` fork a server for the selection and return at once.
    process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0

  /** A word for `sh -c`: in single quotes, with embedded quotes closed and escaped. */
  def shellQuote(word: String): String = "'" + word.replace("'", "'\\''") + "'"
