package com.anjunar.jcommander.domain

/** How well a typed query fits a text, as the command palette ranks its commands: `positions` are
  * the matched characters of the text, for highlighting.
  */
final case class FuzzyMatch(score: Int, positions: Vector[Int])

object FuzzyMatch:
  private val NoMatch     = Int.MinValue
  private val TextStart   = 8
  private val WordStart   = 6
  private val Consecutive = 5

  /** Every word of `query` has to appear in `text` with its letters in that order, regardless of
    * case. Letters at the start of the text or of a word and letters in a row score higher.
    * An empty query fits every text with score 0.
    */
  def apply(query: String, text: String): Option[FuzzyMatch] =
    val words = query.trim.split("\\s+").iterator.filter(_.nonEmpty).toVector
    words.foldLeft(Option(FuzzyMatch(0, Vector.empty))) { (found, word) =>
      for
        sofar <- found
        next  <- best(word, text)
      yield FuzzyMatch(sofar.score + next.score, (sofar.positions ++ next.positions).distinct.sorted)
    }

  /** The best placement of one word, found by dynamic programming over (letter of word, position). */
  private def best(word: String, text: String): Option[FuzzyMatch] =
    val m = word.length
    val n = text.length
    if m > n then None
    else
      val score = Array.fill(m, n)(NoMatch)
      val from  = Array.fill(m, n)(-1)
      var i = 0
      while i < m do
        var before   = NoMatch // the best placement of the previous letter at least two places back
        var beforeAt = -1
        var j = 0
        while j < n do
          if i > 0 && j >= 2 && score(i - 1)(j - 2) > before then
            before = score(i - 1)(j - 2)
            beforeAt = j - 2
          if same(word.charAt(i), text.charAt(j)) then
            val own = 1 + bonus(text, j)
            if i == 0 then score(0)(j) = own
            else
              val adjacent = if j >= 1 && score(i - 1)(j - 1) != NoMatch then score(i - 1)(j - 1) + Consecutive else NoMatch
              if adjacent != NoMatch && adjacent >= before then
                score(i)(j) = adjacent + own
                from(i)(j) = j - 1
              else if before != NoMatch then
                score(i)(j) = before + own
                from(i)(j) = beforeAt
          j += 1
        i += 1
      val last = score(m - 1)
      val end  = last.indices.maxBy(last(_))
      Option.when(last(end) != NoMatch) {
        val positions = new Array[Int](m)
        var at = end
        var k  = m - 1
        while k >= 0 do
          positions(k) = at
          at = from(k)(at)
          k -= 1
        FuzzyMatch(last(end), positions.toVector)
      }

  private def same(a: Char, b: Char): Boolean =
    a == b || Character.toLowerCase(a) == Character.toLowerCase(b)

  private def bonus(text: String, at: Int): Int =
    if at == 0 then TextStart
    else
      val previous = text.charAt(at - 1)
      val current  = text.charAt(at)
      if !previous.isLetterOrDigit || (previous.isLower && current.isUpper) then WordStart else 0
