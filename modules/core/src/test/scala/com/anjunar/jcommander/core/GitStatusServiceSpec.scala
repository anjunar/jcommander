package com.anjunar.jcommander.core

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.Comparator
import java.util.concurrent.TimeUnit

import scala.util.Try

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*

final class GitStatusServiceSpec extends AnyFunSuite:
  private given Cancel = Cancel.Uncancelled

  private def git(dir: Path, arguments: String*): Boolean =
    val command = Vector("git", "-c", "user.name=Test", "-c", "user.email=test@example.invalid", "-c", "commit.gpgsign=false", "-C", dir.toString) ++ arguments
    Try {
      val process = new ProcessBuilder(command*).redirectErrorStream(true).start()
      process.getInputStream.readAllBytes()
      process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
    }.getOrElse(false)

  private def deleteTree(root: Path): Unit =
    if Files.exists(root) then
      val paths = Files.walk(root)
      try paths.sorted(Comparator.reverseOrder()).forEach { path =>
          path.toFile.setWritable(true)
          Files.deleteIfExists(path)
        }
      finally paths.close()

  test("outside a repository no process is asked and the answer is None"):
    val dir = Files.createTempDirectory("jc-git-none")
    try
      assume(!GitStatusService.insideRepository(dir), "the temp folder lies inside a repository")
      assert(new ProcessGitStatusService().statusOf(dir).isEmpty)
    finally deleteTree(dir)

  test("inside a repository files and folders get their marks, also in a sub-folder"):
    val repo = Files.createTempDirectory("jc-git-repo")
    try
      assume(git(repo, "init", "-q"), "git is not available")
      Files.writeString(repo.resolve("clean.txt"), "clean", UTF_8)
      Files.writeString(repo.resolve("changed.txt"), "one", UTF_8)
      Files.createDirectories(repo.resolve("src"))
      Files.writeString(repo.resolve("src/kept.scala"), "kept", UTF_8)
      Files.writeString(repo.resolve(".gitignore"), "*.log\n", UTF_8)
      assert(git(repo, "add", "-A"))
      assert(git(repo, "commit", "-q", "-m", "start"))
      Files.writeString(repo.resolve("changed.txt"), "two", UTF_8)
      Files.writeString(repo.resolve("new.txt"), "new", UTF_8)
      Files.writeString(repo.resolve("build.log"), "log", UTF_8)
      Files.writeString(repo.resolve("src/staged.scala"), "staged", UTF_8)
      assert(git(repo, "add", "src/staged.scala"))

      val service = new ProcessGitStatusService()
      val top     = service.statusOf(repo)
      assert(
        top.contains(
          Map(
            "changed.txt" -> GitMark.Modified,
            "new.txt"     -> GitMark.Untracked,
            "build.log"   -> GitMark.Ignored,
            "src"         -> GitMark.Added
          )
        )
      )
      assert(service.statusOf(repo.resolve("src")).contains(Map("staged.scala" -> GitMark.Added)))
    finally deleteTree(repo)
