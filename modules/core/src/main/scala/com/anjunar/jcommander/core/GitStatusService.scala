package com.anjunar.jcommander.core

import java.io.IOException
import java.lang.ProcessBuilder.Redirect
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.concurrent.{CompletableFuture, TimeUnit}
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.reflection.annotation.reflect

/** The Git status of the entries of a local folder, for the Git column of the file list. */
@reflect
trait GitStatusService:
  /** The marks of the entries of `folder` by name; `None` outside a repository or without `git`. */
  def statusOf(folder: Path)(using Cancel): Option[Map[String, GitMark]]

/** Asks the `git` on the search path. Folders without a `.git` above them start no process; once `git`
  * is missing, none is started again. `--no-optional-locks` keeps the index free for the user's own commands.
  */
@ApplicationScoped
class ProcessGitStatusService extends GitStatusService:
  @volatile private var missing = false

  override def statusOf(folder: Path)(using Cancel): Option[Map[String, GitMark]] =
    if missing || !GitStatusService.insideRepository(folder) then None
    else
      try
        for
          prefix <- run(folder, "rev-parse", "--show-prefix").map(_.trim)
          output <- run(folder, "status", "--porcelain=v1", "-z", "--untracked-files=normal", "--ignored=matching", "--", ".")
        yield GitStatus.marksOf(prefix, GitStatus.parse(output))
      catch
        case _: IOException =>
          missing = true
          None

  /** The output of `git` in `folder`, `None` when it fails or takes too long. */
  private def run(folder: Path, arguments: String*)(using cancel: Cancel): Option[String] =
    val command = Vector("git", "--no-optional-locks", "-C", folder.toString) ++ arguments
    val process = new ProcessBuilder(command*).redirectError(Redirect.DISCARD).start()
    process.getOutputStream.close()
    val output  = CompletableFuture.supplyAsync(() => new String(process.getInputStream.readAllBytes(), UTF_8))
    try
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(GitStatusService.TimeoutSeconds)
      while process.isAlive && System.nanoTime() < deadline do
        cancel.check()
        process.waitFor(50, TimeUnit.MILLISECONDS)
      if process.isAlive then None
      else Option.when(process.exitValue() == 0)(output.get(2, TimeUnit.SECONDS))
    catch case NonFatal(_) => None
    finally if process.isAlive then process.destroyForcibly()

object GitStatusService:
  final val TimeoutSeconds = 10L

  /** Whether `folder` or a folder above it holds `.git` (a folder, or a file of a worktree or submodule). */
  def insideRepository(folder: Path): Boolean =
    Iterator.iterate(folder.toAbsolutePath)(_.getParent).takeWhile(_ != null).exists(dir => Files.exists(dir.resolve(".git")))
