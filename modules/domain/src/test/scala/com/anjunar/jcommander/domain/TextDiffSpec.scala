package com.anjunar.jcommander.domain

import scala.util.Random

import org.scalatest.funsuite.AnyFunSuite

final class TextDiffSpec extends AnyFunSuite:
  import DiffKind.*

  private def lcs(a: IndexedSeq[String], b: IndexedSeq[String]): Int =
    val table = Array.ofDim[Int](a.length + 1, b.length + 1)
    for i <- a.indices.reverse; j <- b.indices.reverse do
      table(i)(j) = if a(i) == b(j) then table(i + 1)(j + 1) + 1 else math.max(table(i + 1)(j), table(i)(j + 1))
    table(0)(0)

  test("lines split at every kind of line break; a final break opens no line"):
    assert(TextDiff.lines("") == Vector.empty)
    assert(TextDiff.lines("a") == Vector("a"))
    assert(TextDiff.lines("a\nb\r\nc\rd\n") == Vector("a", "b", "c", "d"))
    assert(TextDiff.lines("\n\n") == Vector("", ""))

  test("rows pair removed and added lines as changes and keep the rest one-sided"):
    val left  = Vector("a", "b", "c", "d", "e")
    val right = Vector("a", "B", "c", "e", "f", "g")
    assert(TextDiff.compare(left, right) == Vector(
      DiffRow(Same, Some(0), Some(0)),
      DiffRow(Changed, Some(1), Some(1)),
      DiffRow(Same, Some(2), Some(2)),
      DiffRow(Deleted, Some(3), None),
      DiffRow(Same, Some(4), Some(3)),
      DiffRow(Inserted, None, Some(4)),
      DiffRow(Inserted, None, Some(5))
    ))
    val rows = TextDiff.compare(left, right)
    assert(TextDiff.blockStarts(rows) == Vector(1, 3, 5))
    assert(TextDiff.counts(rows) == DiffCounts(changed = 1, deleted = 1, inserted = 2, blocks = 3))
    assert(TextDiff.counts(TextDiff.compare(left, left)).identical)
    assert(TextDiff.compare(Vector.empty, Vector("x")) == Vector(DiffRow(Inserted, None, Some(0))))
    assert(TextDiff.compare(Vector("x"), Vector.empty) == Vector(DiffRow(Deleted, Some(0), None)))

  test("whitespace and case can be ignored"):
    val left  = Vector("val x = 1", "Hello")
    val right = Vector("val  x=1\t", "hello")
    assert(TextDiff.counts(TextDiff.compare(left, right)).changed == 2)
    assert(TextDiff.compare(left, right, DiffOptions(ignoreWhitespace = true)).map(_.kind) == Vector(Same, Changed))
    assert(TextDiff.compare(left, right, DiffOptions(ignoreWhitespace = true, ignoreCase = true)).forall(_.kind == Same))

  test("the edit is the shortest, and the rows walk both texts line by line"):
    val random = new Random(4711)
    for round <- 1 to 400 do
      val alphabet = Vector("a", "b", "c", "d").take(2 + round % 3)
      val left  = Vector.fill(random.nextInt(30))(alphabet(random.nextInt(alphabet.size)))
      val right = Vector.fill(random.nextInt(30))(alphabet(random.nextInt(alphabet.size)))
      val rows  = TextDiff.compare(left, right)
      assert(rows.flatMap(_.left) == left.indices.toVector, s"left of $left / $right")
      assert(rows.flatMap(_.right) == right.indices.toVector, s"right of $left / $right")
      assert(rows.filter(_.kind == Same).forall(row => left(row.left.get) == right(row.right.get)))
      val edits = rows.map {
        case DiffRow(Changed, _, _) => 2
        case DiffRow(Same, _, _)    => 0
        case _                      => 1
      }.sum
      assert(edits == left.size + right.size - 2 * lcs(left, right), s"not shortest for $left / $right")

  test("large texts with few changes compare quickly"):
    val left  = Vector.tabulate(200_000)(i => s"line $i")
    val right = left.patch(1000, Vector("new"), 1).patch(150_000, Nil, 3) :+ "end"
    val started = System.nanoTime()
    val counts = TextDiff.counts(TextDiff.compare(left, right))
    assert(counts == DiffCounts(changed = 1, deleted = 3, inserted = 1, blocks = 3))
    assert(System.nanoTime() - started < 5_000_000_000L)

  test("the differing middle of a changed line"):
    assert(TextDiff.inline("val x = 1", "val y = 1") == ((4, 5), (4, 5)))
    assert(TextDiff.inline("abc", "abXYc") == ((2, 2), (2, 4)))
    assert(TextDiff.inline("same", "same") == ((4, 4), (4, 4)))
    assert(TextDiff.inline("aa", "aaa") == ((2, 2), (2, 3)))
