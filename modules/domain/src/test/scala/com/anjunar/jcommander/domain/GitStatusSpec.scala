package com.anjunar.jcommander.domain

import org.scalatest.funsuite.AnyFunSuite

final class GitStatusSpec extends AnyFunSuite:
  test("porcelain -z records are read, the source path of a rename is skipped"):
    val output = " M src/a.txt\u0000R  new.txt\u0000old.txt\u0000?? notes/\u0000!! target/\u0000"
    assert(
      GitStatus.parse(output) == Vector(
        " M" -> "src/a.txt",
        "R " -> "new.txt",
        "??" -> "notes/",
        "!!" -> "target/"
      )
    )
    assert(GitStatus.parse("").isEmpty)

  test("each status maps to one mark"):
    assert(GitStatus.markOf("??").contains(GitMark.Untracked))
    assert(GitStatus.markOf("!!").contains(GitMark.Ignored))
    assert(GitStatus.markOf("UU").contains(GitMark.Conflict))
    assert(GitStatus.markOf("AA").contains(GitMark.Conflict))
    assert(GitStatus.markOf("A ").contains(GitMark.Added))
    assert(GitStatus.markOf("AM").contains(GitMark.Added))
    assert(GitStatus.markOf("R ").contains(GitMark.Renamed))
    assert(GitStatus.markOf(" M").contains(GitMark.Modified))
    assert(GitStatus.markOf("M ").contains(GitMark.Modified))
    assert(GitStatus.markOf(" D").contains(GitMark.Modified))
    assert(GitStatus.markOf("  ").isEmpty)
    assert(GitStatus.markOf("?").isEmpty)

  test("a folder shows the strongest mark below it, but not an ignored file inside it"):
    val records = Vector(
      " M" -> "src/main/a.scala",
      "??" -> "src/main/b.scala",
      "??" -> "src/test/",
      "!!" -> "src/main/out.log",
      "!!" -> "src/target/",
      "A " -> "src/main/pkg/c.scala",
      " M" -> "README.md"
    )
    assert(GitStatus.marksOf("src/", records) == Map("main" -> GitMark.Modified, "test" -> GitMark.Untracked, "target" -> GitMark.Ignored))
    assert(
      GitStatus.marksOf("src/main/", records) ==
        Map("a.scala" -> GitMark.Modified, "b.scala" -> GitMark.Untracked, "out.log" -> GitMark.Ignored, "pkg" -> GitMark.Added)
    )
    assert(GitStatus.marksOf("", records) == Map("src" -> GitMark.Modified, "README.md" -> GitMark.Modified))
    assert(GitStatus.marksOf("docs/", records).isEmpty)
