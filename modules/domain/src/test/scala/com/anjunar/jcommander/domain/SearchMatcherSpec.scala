package com.anjunar.jcommander.domain

import java.time.Instant
import java.util.Locale

import org.scalatest.funsuite.AnyFunSuite

final class SearchMatcherSpec extends AnyFunSuite:
  private val root = Location(RootRef.Local, VfsPath(Seq("C:", "Work")))

  private def matcher(request: SearchRequest): SearchMatcher =
    SearchMatcher.compile(request).fold(reason => fail(s"pattern rejected: $reason"), identity)

  private def file(name: String, size: Long = 10, modified: Long = 0): Entry =
    Entry(name, EntryKind.File, Some(size), Some(Instant.ofEpochSecond(modified)))

  /** Reads `bytes` in pieces of at most `piece` bytes, as a channel may. */
  private def reader(bytes: Array[Byte], piece: Int): java.nio.ByteBuffer => Int =
    var position = 0
    buffer =>
      if position >= bytes.length then -1
      else
        val count = math.min(piece, math.min(buffer.remaining(), bytes.length - position))
        buffer.put(bytes, position, count)
        position += count
        count

  test("content filters find text across chunks, follow the case setting, and read only files"):
    given Cancel = Cancel.Uncancelled
    val utf8 = java.nio.charset.StandardCharsets.UTF_8
    val spanning = (("." * (TextFinder.ChunkSize - 2)) + "Grüße aus Köln").getBytes(utf8)
    assert(new TextFinder("grüße", caseSensitive = false).find(reader(spanning, TextFinder.ChunkSize)))
    assert(new TextFinder("Grüße aus", caseSensitive = true).find(reader(spanning, 7)))
    assert(!new TextFinder("grüße", caseSensitive = true).find(reader(spanning, TextFinder.ChunkSize)))
    assert(!new TextFinder("Berlin", caseSensitive = false).find(reader(spanning, 1000)))
    // Binary bytes do not stop the search; empty text matches everything.
    val binary = Array[Byte](0, -1, -2, 10) ++ "needle".getBytes(utf8)
    assert(new TextFinder("needle", caseSensitive = false).find(reader(binary, 3)))
    assert(new TextFinder("", caseSensitive = false).find(reader(Array.emptyByteArray, 1)))

    val m = matcher(SearchRequest(root, "*", filters = Seq(SearchFilter.Content("x"))))
    assert(m.readsContent)
    assert(m.matches(file("a.txt")))
    assert(!m.matches(Entry("dir", EntryKind.Directory, None, None)))
    assert(!matcher(SearchRequest(root, "*")).readsContent)

  test("globs match whole names, ignore case by default, and split alternatives at ';'"):
    val m = matcher(SearchRequest(root, "*.scala; *.md"))
    assert(m.nameMatches("Search.scala"))
    assert(m.nameMatches("README.MD"))
    assert(!m.nameMatches("Search.scala.bak"))
    assert(!m.nameMatches("notes.txt"))

    val strict = matcher(SearchRequest(root, "*.MD", caseSensitive = true))
    assert(strict.nameMatches("README.MD"))
    assert(!strict.nameMatches("readme.md"))

  test("a glob without wildcards finds names containing it; an empty pattern finds everything"):
    val m = matcher(SearchRequest(root, "report"))
    assert(m.nameMatches("Q3-Report-final.pdf"))
    assert(!m.nameMatches("summary.pdf"))
    assert(matcher(SearchRequest(root, "")).nameMatches("anything.bin"))

  test("glob classes, negated classes, braces and literal regex characters"):
    val m = matcher(SearchRequest(root, "file[0-9].{txt,log}"))
    assert(m.nameMatches("file1.txt"))
    assert(m.nameMatches("file7.log"))
    assert(!m.nameMatches("fileA.txt"))
    assert(!m.nameMatches("file1.csv"))

    val negated = matcher(SearchRequest(root, "[!.]*"))
    assert(negated.nameMatches("visible"))
    assert(!negated.nameMatches(".hidden"))

    val literal = matcher(SearchRequest(root, "a+b(1).txt"))
    assert(literal.nameMatches("a+b(1).txt"))
    assert(!literal.nameMatches("aab1.txt"))

  test("regex patterns search inside names; invalid ones are rejected with a reason"):
    val m = matcher(SearchRequest(root, "^IMG_\\d{4}", syntax = PatternSyntax.Regex))
    assert(m.nameMatches("IMG_2024.jpg"))
    assert(m.nameMatches("img_0001.png"))
    assert(!m.nameMatches("my IMG_2024.jpg"))
    assert(SearchMatcher.compile(SearchRequest(root, "([a-z", syntax = PatternSyntax.Regex)).isLeft)

  test("excludes are globs split at ',' and ';' outside braces"):
    assert(SearchMatcher.splitExcludes("target, .git; {a,b}.tmp ,") == Vector("target", ".git", "{a,b}.tmp"))
    val m = matcher(SearchRequest(root, "*", excludes = Seq("target", "*.tmp", ".git")))
    assert(m.excluded("target"))
    assert(m.excluded("TARGET"))
    assert(m.excluded("scratch.tmp"))
    assert(!m.excluded("targets"))

  test("depth limits which subfolders are searched"):
    val unlimited = matcher(SearchRequest(root, "*"))
    assert(unlimited.descends(1) && unlimited.descends(40))
    val two = matcher(SearchRequest(root, "*", maxDepth = Some(2)))
    assert(two.descends(2) && !two.descends(3))
    val flat = matcher(SearchRequest(root, "*", recursive = false, maxDepth = Some(5)))
    assert(!flat.descends(1))

  test("size and date filters apply to listing metadata"):
    val m = matcher(
      SearchRequest(
        root,
        "*",
        filters = Seq(
          SearchFilter.Size(min = Some(100), max = Some(1000)),
          SearchFilter.Modified(after = Some(Instant.ofEpochSecond(50)))
        )
      )
    )
    assert(m.matches(file("ok.bin", size = 500, modified = 60)))
    assert(!m.matches(file("small.bin", size = 5, modified = 60)))
    assert(!m.matches(file("old.bin", size = 500, modified = 10)))
    assert(!m.matches(Entry("dir", EntryKind.Directory, None, Some(Instant.ofEpochSecond(60)))))

  test("place shows the hit's folder relative to the search root"):
    val windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")
    val separator = if windows then "\\" else "/"
    assert(SearchMatcher.place(root, root / "a.txt") == ".")
    assert(SearchMatcher.place(root, root / "src" / "main" / "A.scala") == s"src${separator}main")
    val elsewhere = Location(RootRef.Local, VfsPath(Seq("D:", "Other"))) / "b.txt"
    assert(SearchMatcher.place(root, elsewhere) == elsewhere.parent.get.displayString)
