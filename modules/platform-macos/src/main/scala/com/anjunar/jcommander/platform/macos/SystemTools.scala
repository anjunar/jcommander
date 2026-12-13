package com.anjunar.jcommander.platform.macos

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import scala.util.Using

import com.anjunar.jcommander.domain.{VfsError, VfsException}

/** Programs of macOS that the backends drive (`open`, `osascript`, `security`, `script`). */
private[macos] object SystemTools:
  final case class Result(exit: Int, out: String, err: String):
    def ok: Boolean = exit == 0

  /** The programs live in fixed places on macOS; no `PATH` lookup is needed. */
  def exists(program: String): Boolean = Files.isExecutable(Paths.get(program))

  def run(command: Seq[String], input: Option[Array[Byte]] = None, timeoutSeconds: Long = 60): Result =
    val process =
      try new ProcessBuilder(command*).start()
      catch case _: java.io.IOException => throw VfsException(VfsError.Unsupported(command.head))
    val errors = new AtomicReference[String]("")
    val reader = Thread.ofVirtual().start(() => errors.set(new String(process.getErrorStream.readAllBytes(), UTF_8)))
    Using.resource(process.getOutputStream)(out => input.foreach(out.write))
    val output = new String(process.getInputStream.readAllBytes(), UTF_8)
    if !process.waitFor(timeoutSeconds, TimeUnit.SECONDS) then
      process.destroyForcibly()
      throw VfsException(VfsError.IoFailure(s"${command.head} did not finish"))
    reader.join()
    Result(process.exitValue(), output, errors.get)

  /** A word for `sh -c`: in single quotes, with embedded quotes closed and escaped. */
  def shellQuote(word: String): String = "'" + word.replace("'", "'\\''") + "'"

  /** An AppleScript string literal. */
  def appleScriptString(text: String): String = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
