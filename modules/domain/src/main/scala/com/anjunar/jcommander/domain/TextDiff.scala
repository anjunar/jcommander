package com.anjunar.jcommander.domain

import scala.collection.mutable

/** What a line of the side-by-side comparison of two texts is. */
enum DiffKind:
  case Same, Changed, Deleted, Inserted

/** One line of the side-by-side comparison: the line numbers (0-based) on each side, `None` where the
  * other side has a line the side lacks.
  */
final case class DiffRow(kind: DiffKind, left: Option[Int], right: Option[Int])

/** How lines are compared: `ignoreWhitespace` drops every space and tab (as `diff -w`), `ignoreCase`
  * the case.
  */
final case class DiffOptions(ignoreWhitespace: Boolean = false, ignoreCase: Boolean = false)

/** Line counts of a comparison, for its summary. */
final case class DiffCounts(changed: Int, deleted: Int, inserted: Int, blocks: Int):
  def identical: Boolean = blocks == 0

object TextDiff:

  /** Splits a text into lines at `\n`, `\r\n` and `\r`; a final line break opens no extra line. */
  def lines(text: String): Vector[String] =
    if text.isEmpty then Vector.empty
    else
      val out   = Vector.newBuilder[String]
      var start = 0
      var i     = 0
      while i < text.length do
        val c = text.charAt(i)
        if c == '\n' || c == '\r' then
          out += text.substring(start, i)
          if c == '\r' && i + 1 < text.length && text.charAt(i + 1) == '\n' then i += 1
          start = i + 1
        i += 1
      if start < text.length then out += text.substring(start)
      out.result()

  /** The side-by-side rows of the shortest edit from `left` to `right` (Myers, linear space). In a run
    * of removed and added lines, they pair up as changed lines; the rest stay one-sided.
    */
  def compare(left: IndexedSeq[String], right: IndexedSeq[String], options: DiffOptions = DiffOptions()): Vector[DiffRow] =
    val ids = mutable.HashMap.empty[String, Int]
    def id(line: String): Int = ids.getOrElseUpdate(normalized(line, options), ids.size)
    val a = left.iterator.map(id).toArray
    val b = right.iterator.map(id).toArray
    val script = new Script
    script.solve(a, 0, a.length, b, 0, b.length)
    rows(script.events.result(), left.length, right.length)

  /** Indexes of the rows that start a difference block, for jumping from difference to difference. */
  def blockStarts(rows: IndexedSeq[DiffRow]): Vector[Int] =
    rows.indices.filter(i => rows(i).kind != DiffKind.Same && (i == 0 || rows(i - 1).kind == DiffKind.Same)).toVector

  def counts(rows: IndexedSeq[DiffRow]): DiffCounts =
    DiffCounts(
      changed = rows.count(_.kind == DiffKind.Changed),
      deleted = rows.count(_.kind == DiffKind.Deleted),
      inserted = rows.count(_.kind == DiffKind.Inserted),
      blocks = blockStarts(rows).size
    )

  /** The differing middle of two changed lines, as `(start, end)` on each side; the common start and
    * end around it are the same on both sides.
    */
  def inline(left: String, right: String): ((Int, Int), (Int, Int)) =
    val limit  = math.min(left.length, right.length)
    var prefix = 0
    while prefix < limit && left.charAt(prefix) == right.charAt(prefix) do prefix += 1
    var suffix = 0
    while suffix < limit - prefix && left.charAt(left.length - 1 - suffix) == right.charAt(right.length - 1 - suffix) do
      suffix += 1
    ((prefix, left.length - suffix), (prefix, right.length - suffix))

  private def normalized(line: String, options: DiffOptions): String =
    val spaced = if options.ignoreWhitespace then line.filterNot(c => c == ' ' || c == '\t') else line
    if options.ignoreCase then spaced.toLowerCase(java.util.Locale.ROOT) else spaced

  // Events of the edit script, in order: a pair of equal lines, a removed or an added line.
  private val Equal  = 0
  private val Remove = 1
  private val Add    = 2

  private def rows(events: Array[Long], leftSize: Int, rightSize: Int): Vector[DiffRow] =
    val out     = Vector.newBuilder[DiffRow]
    val removed = mutable.ArrayBuffer.empty[Int]
    val added   = mutable.ArrayBuffer.empty[Int]
    def flush(): Unit =
      val paired = math.min(removed.size, added.size)
      for i <- 0 until paired do out += DiffRow(DiffKind.Changed, Some(removed(i)), Some(added(i)))
      for i <- paired until removed.size do out += DiffRow(DiffKind.Deleted, Some(removed(i)), None)
      for i <- paired until added.size do out += DiffRow(DiffKind.Inserted, None, Some(added(i)))
      removed.clear()
      added.clear()
    events.foreach { event =>
      val kind = (event >>> 62).toInt
      val l    = ((event >>> 31) & 0x7fffffffL).toInt
      val r    = (event & 0x7fffffffL).toInt
      kind match
        case Equal =>
          flush()
          out += DiffRow(DiffKind.Same, Some(l), Some(r))
        case Remove => removed += l
        case _      => added += r
    }
    flush()
    out.result()

  private def event(kind: Int, left: Int, right: Int): Long =
    (kind.toLong << 62) | (left.toLong << 31) | right.toLong

  /** Collects the edit script; the middle-snake recursion of Myers' linear-space algorithm. */
  private final class Script:
    val events = Array.newBuilder[Long]

    private def equal(from: Int, to: Int, count: Int): Unit =
      for i <- 0 until count do events += event(Equal, from + i, to + i)
    private def remove(from: Int, until: Int): Unit =
      for i <- from until until do events += event(Remove, i, 0)
    private def add(from: Int, until: Int): Unit =
      for i <- from until until do events += event(Add, 0, i)

    def solve(a: Array[Int], aLo0: Int, aHi0: Int, b: Array[Int], bLo0: Int, bHi0: Int): Unit =
      var aLo = aLo0
      var aHi = aHi0
      var bLo = bLo0
      var bHi = bHi0
      // The common start and end need no search.
      val start = aLo
      while aLo < aHi && bLo < bHi && a(aLo) == b(bLo) do
        aLo += 1
        bLo += 1
      equal(start, bLo - (aLo - start), aLo - start)
      var tail = 0
      while aLo < aHi - tail && bLo < bHi - tail && a(aHi - 1 - tail) == b(bHi - 1 - tail) do tail += 1
      aHi -= tail
      bHi -= tail
      val n = aHi - aLo
      val m = bHi - bLo
      if n == 0 then add(bLo, bHi)
      else if m == 0 then remove(aLo, aHi)
      else middle(a, aLo, n, b, bLo, m)
      equal(aHi, bHi, tail)

    /** Finds the middle snake of `a[aLo, aLo+n)` and `b[bLo, bLo+m)` and solves both halves around it. */
    private def middle(a: Array[Int], aLo: Int, n: Int, b: Array[Int], bLo: Int, m: Int): Unit =
      val total   = n + m
      val size    = 2 * math.min(n, m) + 2
      val delta   = n - m
      val forward = new Array[Int](size)
      val reverse = new Array[Int](size)
      def at(k: Int): Int = Math.floorMod(k, size)
      def same(forwards: Boolean, x: Int, y: Int): Boolean =
        if forwards then a(aLo + x) == b(bLo + y) else a(aLo + n - 1 - x) == b(bLo + m - 1 - y)
      var h     = 0
      var found = false
      val last  = total / 2 + (if total % 2 != 0 then 1 else 0)
      while !found && h <= last do
        var pass = 0
        while !found && pass < 2 do
          val forwards     = pass == 0
          val (mine, other) = if forwards then (forward, reverse) else (reverse, forward)
          val odd          = if forwards then 1 else 0
          var k            = -(h - 2 * math.max(0, h - m))
          val kEnd         = h - 2 * math.max(0, h - n)
          while !found && k <= kEnd do
            var x =
              if k == -h || (k != h && mine(at(k - 1)) < mine(at(k + 1))) then mine(at(k + 1)) else mine(at(k - 1)) + 1
            var y = x - k
            val sx = x
            val sy = y
            while x < n && y < m && same(forwards, x, y) do
              x += 1
              y += 1
            mine(at(k)) = x
            val z = -(k - delta)
            if total % 2 == odd && z >= -(h - odd) && z <= h - odd && mine(at(k)) + other(at(z)) >= n then
              found = true
              val (d, x0, y0, u, v) =
                if forwards then (2 * h - 1, sx, sy, x, y) else (2 * h, n - x, m - y, n - sx, m - sy)
              if d > 1 || (x0 != u && y0 != v) then
                solve(a, aLo, aLo + x0, b, bLo, bLo + y0)
                equal(aLo + x0, bLo + y0, u - x0)
                solve(a, aLo + u, aLo + n, b, bLo + v, bLo + m)
              else if m > n then
                equal(aLo, bLo, n)
                add(bLo + n, bLo + m)
              else if m < n then
                equal(aLo, bLo, m)
                remove(aLo + m, aLo + n)
              else equal(aLo, bLo, n)
            k += 2
          pass += 1
        h += 1
