/* Ported from rars (https://github.com/bitplane/rars), codec/rar50/encoder.rs, codec/match_finder.rs and rar50/write/filter_policy.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.io.{InputStream, OutputStream}

/** RAR 5 compression: LZ77 over hash chains, with the cheapest of all ways to cut a block into matches,
  * Huffman codes per block, and filters for x86 code, sound and pictures, which it finds by their
  * content. An instance can pack several entries, which may continue the history of the ones before
  * (solid).
  */
private[rar] final class Pack50:
  import Pack50.*

  private var dictionary = 0
  private var hashShift  = 0
  private var buffer     = new Array[Byte](0)
  private var head       = new Array[Int](0)
  private var previous   = new Array[Int](0)
  private val head3      = new Array[Int](1 << Hash3Bits)

  /** Positions in the tables are those in the buffer plus this; 0 stands for none. */
  private var base  = 1
  private var start = 0 // of the bytes to pack next
  private var end   = 0 // of the bytes read

  private val reps       = new Array[Int](4)
  private var lastLength = 0

  private val lengthsOf = new Array[Int](BlockSize) // 0 for a literal
  private val valuesOf  = new Array[Int](BlockSize) // the literal or the distance
  private var tokens    = 0

  private val main     = new HuffmanCoder(MainCodes)
  private val distance = new HuffmanCoder(DistanceCodes)
  private val align    = new HuffmanCoder(AlignCodes)
  private val length   = new HuffmanCoder(LengthCodes)
  private val levels   = new HuffmanCoder(LevelCodes)
  private val bits     = new BitWriter

  // What symbols cost, which is what they did in the block before.
  private val literalPrices   = new Array[Int](256)
  private val repPrices       = new Array[Int](4)
  private val lengthPrices    = new Array[Int](LengthCodes)
  private val repLengthPrices = new Array[Int](LengthCodes)
  private val distancePrices  = new Array[Int](DistanceCodes)

  // The cheapest way to each place of a block: its cost, the last step, and the last distances.
  private val costs         = new Array[Int](BlockSize + 1)
  private val stepLengths   = new Array[Int](BlockSize + 1)
  private val stepDistances = new Array[Int](BlockSize + 1)
  private val repsAt        = new Array[Int]((BlockSize + 1) * 4)

  // For the choice of a filter.
  private val trial     = new Array[Byte](BlockSize)
  private val histogram = new Array[Int](256)
  private val seen      = new Array[Int](1 << SeenBits)

  /** The longest match found at a place. */
  private var longest = 0

  /** Packs `in` to its end.
    *
    * @param dictionary a power of two from 128 KiB. It must not change within a solid group.
    * @param solid      whether to go on with the history of the entry before
    */
  def pack(in: InputStream, dictionary: Int, solid: Boolean, out: OutputStream, checkCancelled: () => Unit): Unit =
    if !solid then reset(dictionary)
    var position = 0L // in the entry
    var ended    = false
    val filters  = new java.util.ArrayDeque[Filter]
    // Reads whole blocks, so that a filter sees all of its range.
    def fill(): Unit =
      while !ended && buffer.length - end >= BlockSize do
        val count = in.readNBytes(buffer, end, BlockSize)
        if count < BlockSize then ended = true
        if count > 0 then
          filters.add(filterFor(end, count, position))
          end += count
          position += count
    var last = false
    while !last do
      checkCancelled()
      if !ended && end - start < BlockSize * 2 then
        makeRoom()
        fill()
      val size = math.min(BlockSize, end - start)
      last = ended && size == end - start
      parse(size)
      writeBlock(if size == 0 then None else Some(filters.poll()), size, last, out)

  private def reset(size: Int): Unit =
    if dictionary != size then
      dictionary = size
      val bits = math.min(20, math.max(15, 31 - Integer.numberOfLeadingZeros(size)))
      hashShift = 32 - bits
      buffer = new Array[Byte](size + math.max(size / 2, BlockSize * 3))
      head = new Array[Int](1 << bits)
      previous = new Array[Int](size)
    else java.util.Arrays.fill(head, 0)
    java.util.Arrays.fill(head3, 0)
    java.util.Arrays.fill(reps, 0)
    lastLength = 0
    java.util.Arrays.fill(literalPrices, 7 * Unit)
    java.util.Arrays.fill(repPrices, 6 * Unit)
    fillPrices(lengthPrices, _ => 5, lengthExtra)
    fillPrices(repLengthPrices, _ => 3, lengthExtra)
    fillPrices(distancePrices, _ => 5, distanceExtra)
    base = 1
    start = 0
    end = 0

  /** Drops bytes that are out of reach from the front of the buffer. */
  private def makeRoom(): Unit =
    val drop = start - dictionary
    if drop > 0 && buffer.length - end < BlockSize then
      System.arraycopy(buffer, drop, buffer, 0, end - drop)
      base += drop
      start -= drop
      end -= drop
      if base > MaxBase then
        // Keeps the positions small. The step is a multiple of the dictionary, which `previous` wraps at.
        val step = (base / dictionary - 1) * dictionary
        base -= step
        rebase(head, step)
        rebase(head3, step)
        rebase(previous, step)

  private def rebase(table: Array[Int], step: Int): Unit =
    var i = 0
    while i < table.length do
      table(i) = math.max(0, table(i) - step)
      i += 1

  // --- filters --------------------------------------------------------------------------------

  /** Chooses the filter for a block and applies it: the one after which a rough estimate finds the
    * least to write.
    */
  private def filterFor(from: Int, count: Int, position: Long): Filter =
    var best = Filter.None
    if count >= 1024 then
      var bestBits = estimate(buffer, from, count) * (1 - FilterGain)
      def offer(filter: Filter): Unit =
        System.arraycopy(buffer, from, trial, 0, count)
        encode(filter, trial, 0, count, position)
        val bits = estimate(trial, 0, count)
        if bits < bestBits then
          best = filter
          bestBits = bits
      if looksLikeX86(from, count) then offer(Filter(2, 0))
      channelsOf(from, count).foreach(n => offer(Filter(0, n)))
    encode(best, buffer, from, count, position)
    best

  private def encode(filter: Filter, data: Array[Byte], from: Int, count: Int, position: Long): Unit =
    filter.kind match
      case 0 => Filters.encodeDelta(data, from, count, filter.channels)
      case 2 => Filters.encodeX86(data, from, count, position.toInt)
      case _ => ()

  /** The numbers of bytes from sample to sample, or from record to record of a table, that the block is
    * most likely to have: with these, the differences vary less than the bytes themselves.
    */
  private def channelsOf(from: Int, count: Int): Vector[Int] =
    def bitsWith(distance: Int): Double =
      java.util.Arrays.fill(histogram, 0)
      var i = from + Channels.last
      while i < from + count do
        histogram((if distance == 0 then buffer(i).toInt else buffer(i - distance) - buffer(i)) & 0xff) += 1
        i += 1
      histogramBits(count - Channels.last)
    val plain = bitsWith(0)
    Channels.map(n => n -> bitsWith(n)).filter(_._2 < plain * (1 - FilterGain)).sortBy(_._2).take(2).map(_._1)

  private def histogramBits(total: Int): Double =
    var bits = 0.0
    var i    = 0
    while i < 256 do
      val n = histogram(i)
      if n > 0 then bits -= n * math.log(n.toDouble / total)
      i += 1
    bits / math.log(2)

  /** About how many bits the block packs to on its own. */
  private def estimate(data: Array[Byte], from: Int, count: Int): Double =
    java.util.Arrays.fill(histogram, 0)
    java.util.Arrays.fill(seen, -1)
    val end      = from + count
    var literals = 0
    var bits     = 0
    var at       = from
    while at < end do
      var n = 0
      if at + 4 <= end then
        val h         = hash(data, at) >>> (32 - SeenBits)
        val candidate = seen(h)
        seen(h) = at
        if candidate >= 0 then
          val limit = math.min(end - at, 256)
          val found = java.util.Arrays.mismatch(data, candidate, candidate + limit, data, at, at + limit)
          n = if found < 0 then limit else found
          if n >= 4 then bits += 38 - Integer.numberOfLeadingZeros(at - candidate)
      if n >= 4 then at += n
      else
        histogram(data(at) & 0xff) += 1
        literals += 1
        at += 1
    bits + (if literals > 0 then histogramBits(literals) else 0)

  /** Whether calls and jumps to near targets are as common as they are in machine code. */
  private def looksLikeX86(from: Int, count: Int): Boolean =
    var calls = 0
    var i     = from
    while i < from + count - 4 do
      if (buffer(i) & 0xfe) == 0xe8 then
        val high = buffer(i + 4)
        if (high == 0 || high == -1) && buffer(i + 1) != buffer(i + 2) then
          calls += 1
          i += 4
      i += 1
    calls > 16 && calls > count / 400

  // --- prices ---------------------------------------------------------------------------------

  private def fillPrices(prices: Array[Int], codeLength: Int => Int, extra: Int => Int): Unit =
    var i = 0
    while i < prices.length do
      val length = codeLength(i)
      prices(i) = ((if length == 0 then UnusedBits else length) + extra(i)) * Unit
      i += 1

  /** Takes the prices from the codes of the block that was just written. */
  private def updatePrices(): Unit =
    // Few symbols say little about the next block.
    if tokens >= 1024 then
      fillPrices(literalPrices, i => main.lengths(i), _ => 0)
      fillPrices(lengthPrices, i => main.lengths(262 + i), lengthExtra)
      fillPrices(repLengthPrices, i => length.lengths(i), lengthExtra)
      fillPrices(distancePrices, i => distance.lengths(i), distanceExtra)
      var i = 0
      while i < 4 do
        val length = main.lengths(258 + i).toInt
        repPrices(i) = (if length == 0 then UnusedBits else length) * Unit
        i += 1

  // --- matching -------------------------------------------------------------------------------

  private def hash(data: Array[Byte], at: Int): Int =
    ((data(at) & 0xff) | (data(at + 1) & 0xff) << 8 | (data(at + 2) & 0xff) << 16 | (data(at + 3) & 0xff) << 24) * 0x9e3779b1

  private def hash3(at: Int): Int =
    (((buffer(at) & 0xff) << 8 | (buffer(at + 1) & 0xff) << 16 | (buffer(at + 2) & 0xff) << 24) * 0x9e3779b1) >>> (32 - Hash3Bits)

  private def insert(at: Int): Unit =
    if at + 4 <= end then
      val h        = hash(buffer, at) >>> hashShift
      val position = at + base
      previous(position & (dictionary - 1)) = head(h)
      head(h) = position
      head3(hash3(at)) = position

  private def common(a: Int, b: Int, limit: Int): Int =
    val n = java.util.Arrays.mismatch(buffer, a, a + limit, buffer, b, b + limit)
    if n < 0 then limit else n

  /** Turns the next `size` bytes into the literals and matches that cost the least together, going by
    * the prices. Every place gets the cheapest way that leads there.
    */
  private def parse(size: Int): Unit =
    java.util.Arrays.fill(costs, 0, size + 1, Int.MaxValue)
    costs(0) = 0
    System.arraycopy(reps, 0, repsAt, 0, 4)
    var i      = 0
    var misses = 0
    while i < size do
      val at = start + i
      if i > 0 then arrive(i)
      relax(i + 1, costs(i) + literalPrices(buffer(at) & 0xff), 0, 0)
      // Data without matches is searched less and less, since it is mostly packed already.
      val skip = math.min(misses >> 8, 15)
      val before = longest
      longest = 0
      if skip == 0 || at % (skip + 1) == 0 then
        val limit = math.min(MaxMatch, size - i)
        findRepeats(i, at, limit)
        if longest < NiceLength then findNew(i, at, limit, before)
      misses = if longest == 0 then misses + 1 else 0
      insert(at)
      i += 1
      // A match this long is taken, whatever else there may be.
      if longest >= NiceLength then
        val end = i - 1 + longest
        while i < end do
          insert(start + i)
          i += 1
        longest = 0
    collect(size)
    start += size

  /** Works out the last four distances on the cheapest way to `i`. */
  private def arrive(i: Int): Unit =
    val n    = stepLengths(i)
    val from = if n == 0 then i - 1 else i - n
    System.arraycopy(repsAt, from * 4, repsAt, i * 4, 4)
    if n > 0 then remember(repsAt, i * 4, stepDistances(i))

  private def relax(to: Int, cost: Int, n: Int, d: Int): Unit =
    if cost < costs(to) then
      costs(to) = cost
      stepLengths(to) = n
      stepDistances(to) = d

  private def findRepeats(i: Int, at: Int, limit: Int): Unit =
    var index = 0
    while index < 4 do
      val d = repsAt(i * 4 + index)
      if d > 0 && d <= at && buffer(at) == buffer(at - d) then
        val n    = common(at - d, at, limit)
        val cost = costs(i) + repPrices(index)
        if n >= 2 then relaxAll(i, cost, repLengthPrices, 0, 2, n, d)
        if n > longest then longest = n
      index += 1

  /** @param before the length of the match at the place before, behind which another one rarely pays */
  private def findNew(i: Int, at: Int, limit: Int, before: Int): Unit =
    if limit >= 4 && at + 4 <= end then
      val position = at + base
      var best     = 2 // lengths up to here have a distance that is at least as close
      def consider(d: Int): Unit =
        if best < limit && buffer(at - d + best) == buffer(at + best) then
          val n = common(at - d, at, limit)
          if n > best then
            relaxAll(i, costs(i) + distancePrices(distanceSlot(d)), lengthPrices, bonus(d), best + 1, n, d)
            best = n
            if n > longest then longest = n
      val near = head3(hash3(at))
      if near > 0 && position - near <= math.min(at, dictionary) then consider(position - near)
      var candidate = head(hash(buffer, at) >>> hashShift)
      var depth     = if before >= 24 then MaxDepth / 8 else if before >= 10 then MaxDepth / 3 else MaxDepth
      while candidate > 0 && depth > 0 && best < limit && best < NiceLength do
        val d = position - candidate
        if d > dictionary || d > at then candidate = 0
        else
          consider(d)
          val next = previous(candidate & (dictionary - 1))
          candidate = if next < candidate then next else 0
          depth -= 1

  /** Offers a match in all lengths from `from` to `n`, or only in full if it is very long. */
  private def relaxAll(i: Int, cost: Int, prices: Array[Int], bonus: Int, from: Int, n: Int, d: Int): Unit =
    var length = if n >= NiceLength then n else math.max(from, 2 + bonus)
    while length <= n do
      relax(i + length, cost + prices(lengthSlot(length - bonus)), length, d)
      length += 1

  /** Goes the cheapest way back from the end, and notes its steps. */
  private def collect(size: Int): Unit =
    var at    = size
    var first = lengthsOf.length
    while at > 0 do
      first -= 1
      val n = stepLengths(at)
      lengthsOf(first) = n
      if n == 0 then
        at -= 1
        valuesOf(first) = buffer(start + at) & 0xff
      else
        valuesOf(first) = stepDistances(at)
        at -= n
    tokens = lengthsOf.length - first
    System.arraycopy(lengthsOf, first, lengthsOf, 0, tokens)
    System.arraycopy(valuesOf, first, valuesOf, 0, tokens)

  /** Moves a distance to the front of the last four, which are in `reps` from `from`. Returns where it
    * was, or -1.
    */
  private def remember(reps: Array[Int], from: Int, d: Int): Int =
    var index = 0
    while index < 4 && reps(from + index) != d do index += 1
    var i = math.min(index, 3)
    while i > 0 do
      reps(from + i) = reps(from + i - 1)
      i -= 1
    reps(from) = d
    if index < 4 then index else -1

  // --- blocks ---------------------------------------------------------------------------------

  private def writeBlock(filter: Option[Filter], size: Int, last: Boolean, out: OutputStream): Unit =
    // Both passes start from the same distances.
    val repsBefore   = reps.clone()
    val lengthBefore = lastLength
    val real         = filter.filter(_.kind >= 0)
    if real.isDefined then main.counts(256) += 1
    code(null)
    if tokens == 0 && real.isEmpty then main.counts(0) += 1
    main.build()
    distance.build()
    align.build()
    length.build()

    bits.reset()
    writeTables()
    real.foreach { f =>
      main.write(bits, 256)
      writeFilterNumber(0)
      writeFilterNumber(size)
      bits.write(f.kind, 3)
      if f.kind == 0 then bits.write(f.channels - 1, 5)
    }
    System.arraycopy(repsBefore, 0, reps, 0, 4)
    lastLength = lengthBefore
    code(bits)
    updatePrices()

    val bitCount  = bits.bitCount
    val byteCount = bits.finish()
    val sizeBytes = if byteCount < 0x100 then 1 else if byteCount < 0x10000 then 2 else 3
    val flags     = 0x80 | (if last then 0x40 else 0) | (sizeBytes - 1) << 3 | (bitCount - 1) & 7
    out.write(flags)
    out.write(0x5a ^ flags ^ byteCount ^ byteCount >> 8 ^ byteCount >> 16)
    var i = 0
    while i < sizeBytes do
      out.write(byteCount >> (8 * i))
      i += 1
    out.write(bits.buffer, 0, byteCount)

  /** Goes through the tokens, to count their symbols or, with `out`, to write them. */
  private def code(out: BitWriter | Null): Unit =
    var i = 0
    while i < tokens do
      val n = lengthsOf(i)
      val v = valuesOf(i)
      if n == 0 then symbol(main, v, out)
      else if v == reps(0) && n == lastLength then symbol(main, 257, out)
      else
        val index = remember(reps, 0, v)
        lastLength = n
        if index >= 0 then
          symbol(main, 258 + index, out)
          writeLength(n, length, 0, out)
        else
          writeLength(n - bonus(v), main, 262, out)
          writeDistance(v, out)
      i += 1

  private def symbol(coder: HuffmanCoder, value: Int, out: BitWriter | Null): Unit =
    if out == null then coder.counts(value) += 1 else coder.write(out.nn, value)

  private def writeLength(n: Int, coder: HuffmanCoder, first: Int, out: BitWriter | Null): Unit =
    val slot = lengthSlot(n)
    symbol(coder, first + slot, out)
    if out != null then out.nn.write(n - 2, lengthExtra(slot))

  private def writeDistance(d: Int, out: BitWriter | Null): Unit =
    val slot  = distanceSlot(d)
    val count = distanceExtra(slot)
    symbol(distance, slot, out)
    if count >= 4 then
      if out != null then out.nn.write((d - 1) >> 4, count - 4)
      symbol(align, (d - 1) & 15, out)
    else if out != null then out.nn.write(d - 1, count)

  private def writeFilterNumber(value: Int): Unit =
    val count = math.max(1, (39 - Integer.numberOfLeadingZeros(value)) / 8)
    bits.write(count - 1, 2)
    var i = 0
    while i < count do
      bits.write((value >> (8 * i)) & 0xff, 8)
      i += 1

  private def writeTables(): Unit =
    val all = main.lengths ++ distance.lengths ++ align.lengths ++ length.lengths
    tableRuns(all, (symbol, _, _) => levels.counts(symbol) += 1)
    levels.build()
    var i = 0
    while i < LevelCodes do
      if levels.lengths(i) == 0 then
        var zeros = 1
        while zeros < 17 && i + zeros < LevelCodes && levels.lengths(i + zeros) == 0 do zeros += 1
        if zeros < 3 then
          bits.write(0, 4)
          i += 1
        else
          bits.write(15, 4)
          bits.write(zeros - 2, 4)
          i += zeros
      else
        bits.write(levels.lengths(i), 4)
        if levels.lengths(i) == 15 then bits.write(0, 4)
        i += 1
    tableRuns(
      all,
      (symbol, extra, count) =>
        levels.write(bits, symbol)
        if count > 0 then bits.write(extra, count)
    )

  /** Passes the code lengths on as symbols with extra bits: lengths, repeats of the last one, zeros. */
  private def tableRuns(all: Array[Byte], emit: (Int, Int, Int) => Unit): Unit =
    var i = 0
    while i < all.length do
      val value = all(i)
      var run   = 1
      while i + run < all.length && all(i + run) == value do run += 1
      i += run
      if value != 0 then
        emit(value, 0, 0)
        run -= 1
      val short = if value == 0 then 18 else 16
      while run > 0 do
        if run >= 11 then
          val count = math.min(run, 138)
          emit(short + 1, count - 11, 7)
          run -= count
        else if run >= 3 then
          val count = math.min(run, 10)
          emit(short, count - 3, 3)
          run -= count
        else
          emit(value, 0, 0)
          run -= 1

private[rar] object Pack50:
  val MinDictionary = 128 << 10

  /** Large enough for most, and packing with it takes about 50 MB of memory. */
  val UsualDictionary = 8 << 20

  /** The largest one that this packer is to use. */
  val MaxDictionary = 32 << 20

  private val BlockSize = 64 << 10
  private val Hash3Bits = 15
  private val MaxBase   = 1 << 30

  private val MainCodes     = 306
  private val DistanceCodes = 64
  private val AlignCodes    = 16
  private val LengthCodes   = 44
  private val LevelCodes    = 20

  private val MaxMatch   = 4096
  private val NiceLength = 64
  private val MaxDepth   = 16

  /** Prices are in fractions of a bit. */
  private val Unit = 16

  /** What a symbol costs that the block before did not use. */
  private val UnusedBits = 12

  private val SeenBits = 13
  private val Channels = Vector(1, 2, 3, 4, 6, 8, 12, 16, 24, 32)

  /** How much smaller a filter has to make a block. */
  private val FilterGain = 0.03

  /** @param kind as in the format, or -1 for no filter */
  private final case class Filter(kind: Int, channels: Int)
  private object Filter:
    val None: Filter = Filter(-1, 0)

  /** The smallest dictionary that reaches over `size` bytes, up to `max`. */
  def dictionaryFor(size: Long, max: Long = UsualDictionary): Int =
    val limit      = math.min(max, MaxDictionary)
    var dictionary = MinDictionary
    while dictionary < size && dictionary < limit do dictionary <<= 1
    dictionary

  /** Far matches are coded as shorter than they are. */
  private def bonus(d: Int): Int = if d > 0x40000 then 3 else if d > 0x2000 then 2 else if d > 0x100 then 1 else 0

  private def lengthSlot(n: Int): Int =
    val value = n - 2
    if value < 8 then value
    else
      val count = 29 - Integer.numberOfLeadingZeros(value)
      (count + 1) << 2 | (value >> count) & 3

  /** How many bits of the length follow its slot. */
  private def lengthExtra(slot: Int): Int = if slot < 8 then 0 else (slot >> 2) - 1

  private def distanceSlot(d: Int): Int =
    val value = d - 1
    if value < 4 then value
    else
      val count = 30 - Integer.numberOfLeadingZeros(value)
      (count + 1) << 1 | (value >> count) & 1

  private def distanceExtra(slot: Int): Int = if slot < 4 then 0 else (slot >> 1) - 1
