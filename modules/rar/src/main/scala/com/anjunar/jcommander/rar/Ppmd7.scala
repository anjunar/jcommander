/* Ported from rars (https://github.com/bitplane/rars), codec/ppmd.rs, itself ported from the public-domain Ppmd7.c of 7-Zip (Igor Pavlov)
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.lang.Integer.{compareUnsigned, divideUnsigned}
import java.lang.invoke.{MethodHandles, VarHandle}
import java.nio.ByteOrder

/** The PPMd variant H model of RAR 2.9 with its range decoder.
  *
  * Contexts and symbol states live in one pool of 12-byte units above the raw text; references are
  * byte offsets into it, and 0 is null.
  *
  *  - Context: number of states (2 bytes), sum of frequencies (2), first state (4), suffix context
  *    (4). With a single state, that state takes the place of the middle two fields.
  *  - State: symbol (1), frequency (1), successor (4).
  */
private[rar] final class Ppmd7(bits: () => BitReader):
  import Ppmd7.*

  private var mem = new Array[Byte](0)

  private var size       = 0
  private var align      = 0
  private var text       = 0
  private var unitsStart = 0
  private var loUnit     = 0
  private var hiUnit     = 0
  private var glueCount  = 0
  private val freeList   = new Array[Int](NumIndexes)

  private val seeSumm  = new Array[Int](SeeSize)
  private val seeShift = new Array[Int](SeeSize)
  private val seeCount = new Array[Int](SeeSize)
  private val binSumm  = new Array[Int](128 * 64)

  private var minContext  = 0
  private var maxContext  = 0
  private var foundState  = 0
  private var orderFall   = 0
  private var initEsc     = 0
  private var prevSuccess = 0
  private var maxOrder    = 0
  private var hiBitsFlag  = 0
  private var runLength   = 0
  private var initRl      = 0

  private var range = 0
  private var code  = 0
  private var low   = 0

  /** Symbols already ruled out for the current one: those marked with the current stamp. */
  private val masked = new Array[Int](256)
  private var stamp  = 0

  /** Whether there is a model to go on with. */
  private var ready = false

  def reset(): Unit = ready = false

  private def nextByte(): Int = bits().read(8)

  /** Starts a block.
    *
    * @param flags the first byte of the block
    * @return the new escape character, or -1 to keep it
    */
  def start(flags: Int): Int =
    val fresh    = (flags & 0x20) != 0
    val megabyte = if fresh then nextByte() else 0
    val escape   = if (flags & 0x40) != 0 then nextByte() else -1
    range = -1
    low = 0
    code = 0
    var i = 0
    while i < 4 do
      code = (code << 8) | nextByte()
      i += 1
    if code == -1 then throw RarException.corrupt("RAR PPMd range code is invalid")
    if fresh then
      ready = false
      val order = (flags & 0x1f) + 1
      maxOrder = if order > 16 then 16 + (order - 16) * 3 else order
      if maxOrder == 1 then throw RarException.corrupt("RAR PPMd order is invalid")
      val wanted = (megabyte + 1) << 20
      if size != wanted then
        mem = new Array[Byte](0)
        size = 0
        align = 4 // offset 0 is null
        mem =
          try new Array[Byte](align + wanted)
          catch case _: OutOfMemoryError => throw RarException.unsupported(s"RAR PPMd model of ${megabyte + 1} MiB is too large")
        size = wanted
      restartModel()
      ready = true
    else if !ready then throw RarException.corrupt("RAR PPMd block reuses a missing model")
    escape

  private def u8(at: Int): Int                 = mem(at) & 0xff
  private def u16(at: Int): Int                = (Short16.get(mem, at): Short) & 0xffff
  private def setU16(at: Int, value: Int): Unit = Short16.set(mem, at, value.toShort)
  private def u32(at: Int): Int                = Int32.get(mem, at).asInstanceOf[Int]
  private def setU32(at: Int, value: Int): Unit = Int32.set(mem, at, value)

  private def numStats(c: Int): Int                 = u16(c)
  private def summFreq(c: Int): Int                 = u16(c + 2)
  private def setSummFreq(c: Int, value: Int): Unit = setU16(c + 2, value)
  private def stats(c: Int): Int                    = u32(c + 4)
  private def suffix(c: Int): Int                   = u32(c + 8)
  private def oneState(c: Int): Int                 = c + 2

  private def symbol(s: Int): Int                    = u8(s)
  private def freq(s: Int): Int                      = u8(s + 1)
  private def setFreq(s: Int, value: Int): Unit      = mem(s + 1) = value.toByte
  private def successor(s: Int): Int                 = u32(s + 2)
  private def setSuccessor(s: Int, value: Int): Unit = setU32(s + 2, value)

  private def copyState(from: Int, to: Int): Unit =
    setU16(to, u16(from))
    setU32(to + 2, u32(from + 2))

  private def swapStates(a: Int, b: Int): Unit =
    val head = u16(a)
    val tail = u32(a + 2)
    copyState(b, a)
    setU16(b, head)
    setU32(b + 2, tail)

  private def findState(c: Int, wanted: Int): Int =
    var s = stats(c)
    while symbol(s) != wanted do s += StateSize
    s

  // --- memory ---------------------------------------------------------------------------------

  private def insertNode(node: Int, index: Int): Unit =
    setU32(node, freeList(index))
    freeList(index) = node

  private def removeNode(index: Int): Int =
    val node = freeList(index)
    freeList(index) = u32(node)
    node

  /** Puts `count` units at `at` on the free lists. */
  private def freeUnits(at: Int, count: Int): Unit =
    var i = unitsToIndex(count)
    if IndexToUnits(i) != count then
      i -= 1
      val k = IndexToUnits(i)
      insertNode(at + UnitSize * k, count - k - 1)
    insertNode(at, i)

  private def splitBlock(at: Int, oldIndex: Int, newIndex: Int): Unit =
    freeUnits(at + UnitSize * IndexToUnits(newIndex), IndexToUnits(oldIndex) - IndexToUnits(newIndex))

  /** Joins neighbouring free blocks and refills the free lists from them. While it runs, a free
    * node has a zero stamp (2 bytes), its number of units (2) and the next node (4).
    */
  private def glueFreeBlocks(): Unit =
    glueCount = 255
    if loUnit != hiUnit then setU16(loUnit, 1)
    var n = 0
    var i = 0
    while i < NumIndexes do
      var next = freeList(i)
      freeList(i) = 0
      while next != 0 do
        val node = next
        next = u32(node)
        setU16(node, 0)
        setU16(node + 2, IndexToUnits(i))
        setU32(node + 4, n)
        n = node
      i += 1
    var head = n
    var link = 0 // the field that points to the current node; 0 for `head`
    while n != 0 do
      val node  = n
      var units = u16(node + 2)
      n = u32(node + 4)
      if units == 0 then { if link == 0 then head = n else setU32(link, n) }
      else
        link = node + 4
        var joining = true
        while joining do
          // The pool ends in used units, so there is always something behind a free block.
          val behind = node + units * UnitSize
          if behind + UnitSize > mem.length then joining = false
          else
            units += u16(behind + 2)
            if u16(behind) != 0 || units >= 0x10000 then joining = false
            else
              setU16(node + 2, units)
              setU16(behind + 2, 0)
    n = head
    while n != 0 do
      var node  = n
      var units = u16(node + 2)
      n = u32(node + 4)
      if units != 0 then
        while units > 128 do
          insertNode(node, NumIndexes - 1)
          units -= 128
          node += 128 * UnitSize
        freeUnits(node, units)

  /** Units for `index`, or 0 when the pool is full, which restarts the model. */
  private def allocUnitsRare(index: Int): Int =
    if glueCount == 0 then
      glueFreeBlocks()
      if freeList(index) != 0 then return removeNode(index)
    var i = index + 1
    while i < NumIndexes && freeList(i) == 0 do i += 1
    if i == NumIndexes then
      val bytes = UnitSize * IndexToUnits(index)
      glueCount -= 1
      if unitsStart - text <= bytes then 0
      else
        unitsStart -= bytes
        unitsStart
    else
      val block = removeNode(i)
      splitBlock(block, i, index)
      block

  private def allocUnits(index: Int): Int =
    val bytes = UnitSize * IndexToUnits(index)
    if freeList(index) != 0 then removeNode(index)
    else if hiUnit - loUnit >= bytes then
      loUnit += bytes
      loUnit - bytes
    else allocUnitsRare(index)

  // --- model ----------------------------------------------------------------------------------

  private def restartModel(): Unit =
    java.util.Arrays.fill(freeList, 0)
    text = align
    hiUnit = text + size
    unitsStart = hiUnit - size / 8 / UnitSize * 7 * UnitSize
    loUnit = unitsStart
    glueCount = 0
    orderFall = maxOrder
    initRl = -math.min(maxOrder, 12) - 1
    runLength = initRl
    prevSuccess = 0

    hiUnit -= UnitSize
    val c = hiUnit
    val s = loUnit
    loUnit += UnitSize * 128
    maxContext = c
    minContext = c
    foundState = s
    setU16(c, 256)
    setSummFreq(c, 257)
    setU32(c + 4, s)
    setU32(c + 8, 0)
    var i = 0
    while i < 256 do
      val at = s + StateSize * i
      mem(at) = i.toByte
      mem(at + 1) = 1
      setSuccessor(at, 0)
      i += 1
    i = 0
    while i < binSumm.length do
      binSumm(i) = BinScale - InitBinEsc(i & 7) / ((i >> 6) + 2)
      i += 1
    i = 0
    while i < DummySee do
      seeSumm(i) = (5 * (i >> 4) + 10) << (PeriodBits - 4)
      seeShift(i) = PeriodBits - 4
      seeCount(i) = 4
      i += 1
    seeSumm(DummySee) = 0
    seeShift(DummySee) = PeriodBits
    seeCount(DummySee) = 64

  private val pending = new Array[Int](MaxOrder)

  /** The context after the found symbol, with new contexts where there are none yet; 0 when the pool
    * is full.
    */
  private def createSuccessors(): Int =
    var c           = minContext
    val upBranch    = successor(foundState)
    val foundSymbol = symbol(foundState)
    var count       = 0
    if orderFall != 0 then
      pending(count) = foundState
      count += 1
    var searching = true
    while searching && suffix(c) != 0 do
      c = suffix(c)
      val s    = if numStats(c) != 1 then findState(c, foundSymbol) else oneState(c)
      val next = successor(s)
      if next != upBranch then
        c = next
        searching = false
      else
        pending(count) = s
        count += 1
    if count == 0 then return c

    val newSymbol = u8(upBranch)
    val newFreq =
      if numStats(c) == 1 then freq(oneState(c))
      else
        val cf = freq(findState(c, newSymbol)) - 1
        val s0 = summFreq(c) - numStats(c) - cf
        1 + (if 2 * cf <= s0 then { if 5 * cf > s0 then 1 else 0 } else (2 * cf + s0 - 1) / (2 * s0) + 1)
    while count > 0 do
      val c1 =
        if hiUnit != loUnit then
          hiUnit -= UnitSize
          hiUnit
        else if freeList(0) != 0 then removeNode(0)
        else allocUnitsRare(0)
      if c1 == 0 then return 0
      setU16(c1, 1)
      val one = oneState(c1)
      mem(one) = newSymbol.toByte
      mem(one + 1) = newFreq.toByte
      setSuccessor(one, upBranch + 1)
      setU32(c1 + 8, c)
      count -= 1
      setSuccessor(pending(count), c1)
      c = c1
    c

  private def updateModel(): Unit =
    val fSymbol = symbol(foundState)
    val fFreq   = freq(foundState)
    if fFreq < MaxFreq / 4 && suffix(minContext) != 0 then
      val c = suffix(minContext)
      if numStats(c) == 1 then
        val s = oneState(c)
        if freq(s) < 32 then setFreq(s, freq(s) + 1)
      else
        var s = findState(c, fSymbol)
        if s != stats(c) && freq(s) >= freq(s - StateSize) then
          swapStates(s, s - StateSize)
          s -= StateSize
        if freq(s) < MaxFreq - 9 then
          setFreq(s, freq(s) + 2)
          setSummFreq(c, summFreq(c) + 2)

    if orderFall == 0 then
      val c = createSuccessors()
      if c == 0 then restartModel()
      else
        minContext = c
        maxContext = c
        setSuccessor(foundState, c)
      return

    mem(text) = fSymbol.toByte
    text += 1
    if text >= unitsStart then
      restartModel()
      return
    var maxSuccessor = text
    var minSuccessor = successor(foundState)
    if minSuccessor != 0 then
      if minSuccessor <= maxSuccessor then
        minSuccessor = createSuccessors()
        if minSuccessor == 0 then
          restartModel()
          return
      orderFall -= 1
      if orderFall == 0 then
        maxSuccessor = minSuccessor
        if maxContext != minContext then text -= 1
    else
      setSuccessor(foundState, maxSuccessor)
      minSuccessor = minContext

    val mc = minContext
    var c  = maxContext
    minContext = minSuccessor
    maxContext = minSuccessor
    if c != mc then
      val ns     = numStats(mc)
      val ffreq  = freq(foundState)
      val s0     = summFreq(mc) - ns - (ffreq - 1)
      while c != mc do
        if !addSymbol(c, ns, ffreq, s0, fSymbol, maxSuccessor) then
          restartModel()
          return
        c = suffix(c)

  /** Adds a state for a symbol that context `c` has not seen; false when the pool is full. */
  private def addSymbol(c: Int, ns: Int, ffreq: Int, s0: Int, fSymbol: Int, next: Int): Boolean =
    val ns1 = numStats(c)
    var sum = 0
    if ns1 != 1 then
      if (ns1 & 1) == 0 then
        val oldUnits = ns1 >> 1
        val i        = unitsToIndex(oldUnits)
        if i != unitsToIndex(oldUnits + 1) then
          val at = allocUnits(i + 1)
          if at == 0 then return false
          val old = stats(c)
          System.arraycopy(mem, old, mem, at, oldUnits * UnitSize)
          insertNode(old, i)
          setU32(c + 4, at)
      sum = summFreq(c)
      val extra = if 4 * ns1 <= ns && sum <= 8 * ns1 then 2 else 0
      sum += (if 2 * ns1 < ns then 1 else 0) + extra
    else
      val s = allocUnits(0)
      if s == 0 then return false
      val one = oneState(c)
      val old = freq(one)
      copyState(one, s)
      setU32(c + 4, s)
      val doubled = if old < MaxFreq / 4 - 1 then old << 1 else MaxFreq - 4
      setFreq(s, doubled)
      sum = doubled + initEsc + (if ns > 3 then 1 else 0)
    val s  = stats(c) + ns1 * StateSize
    var cf = 2 * (sum + 6) * ffreq
    val sf = s0 + sum
    mem(s) = fSymbol.toByte
    setU16(c, ns1 + 1)
    setSuccessor(s, next)
    if cf < 6 * sf then
      cf = 1 + (if cf > sf then 1 else 0) + (if cf >= 4 * sf then 1 else 0)
      sum += 3
    else
      cf = 4 + (if cf >= 9 * sf then 1 else 0) + (if cf >= 12 * sf then 1 else 0) + (if cf >= 15 * sf then 1 else 0)
      sum += cf
    setSummFreq(c, sum)
    setFreq(s, cf)
    true

  /** Halves the frequencies of the current context, and drops the symbols that reach zero. */
  private def rescale(): Unit =
    val mc    = minContext
    val first = stats(mc)
    var s     = foundState
    moveState(s, first)
    s = first
    var sumFreq = freq(s)
    var escFreq = summFreq(mc) - sumFreq
    val adder   = if orderFall != 0 then 1 else 0
    sumFreq = (sumFreq + 4 + adder) >> 1
    setFreq(s, sumFreq)
    var i = numStats(mc) - 1
    while i > 0 do
      s += StateSize
      val old = freq(s)
      escFreq -= old
      val half = (old + adder) >> 1
      sumFreq += half
      setFreq(s, half)
      if half > freq(s - StateSize) then
        var to = s - StateSize
        while to != first && half > freq(to - StateSize) do to -= StateSize
        moveState(s, to)
      i -= 1
    if freq(s) == 0 then
      var removed = 0
      while freq(s) == 0 do
        removed += 1
        s -= StateSize
      escFreq += removed
      val oldCount = numStats(mc)
      val newCount = oldCount - removed
      setU16(mc, newCount)
      val n0 = (oldCount + 1) >> 1
      if newCount == 1 then
        var f       = freq(first)
        var halving = true
        while halving do
          escFreq >>>= 1
          f = (f + 1) >> 1
          halving = compareUnsigned(escFreq, 1) > 0
        val one = oneState(mc)
        copyState(first, one)
        setFreq(one, f)
        foundState = one
        insertNode(first, unitsToIndex(n0))
        return
      val n1 = (newCount + 1) >> 1
      val i0 = unitsToIndex(n0)
      val i1 = unitsToIndex(n1)
      if i0 != i1 then
        if freeList(i1) != 0 then
          val at = removeNode(i1)
          setU32(mc + 4, at)
          System.arraycopy(mem, first, mem, at, n1 * UnitSize)
          insertNode(first, i0)
        else splitBlock(first, i0, i1)
    setSummFreq(mc, sumFreq + escFreq - (escFreq >>> 1))
    foundState = stats(mc)

  /** Moves the state at `from` down to `to` and those in between up by one. */
  private def moveState(from: Int, to: Int): Unit =
    if from != to then
      val head = u16(from)
      val tail = u32(from + 2)
      System.arraycopy(mem, to, mem, to + StateSize, from - to)
      setU16(to, head)
      setU32(to + 2, tail)

  private def nextContext(): Unit =
    val c = successor(foundState)
    if orderFall == 0 && c > text then
      minContext = c
      maxContext = c
    else updateModel()

  // --- decoding -------------------------------------------------------------------------------

  private def consume(start: Int, count: Int): Unit =
    val offset = start * range
    low += offset
    code -= offset
    range *= count

  private def normalize(): Unit =
    var more = true
    while more do
      if compareUnsigned(low ^ (low + range), Top) >= 0 then
        if compareUnsigned(range, Bottom) >= 0 then more = false
        else range = -low & (Bottom - 1)
      if more then
        code = (code << 8) | nextByte()
        range <<= 8
        low <<= 8

  /** The next byte, or -1 at the end of the PPMd data. */
  def decode(): Int =
    if !ready then throw RarException.corrupt("RAR PPMd block reuses a missing model")
    // After an end or a failure the model is in between two symbols and cannot go on.
    ready = false
    val result = decodeNext()
    ready = result >= 0
    result

  private def decodeNext(): Int =
    val mc    = minContext
    val count = numStats(mc)
    if count != 1 then
      var s   = stats(mc)
      val sum = summFreq(mc)
      if sum == 0 || compareUnsigned(sum, range) > 0 then throw RarException.corrupt("RAR PPMd range is invalid")
      range = divideUnsigned(range, sum)
      val target = divideUnsigned(code, range)
      var f      = freq(s)
      if compareUnsigned(target, f) < 0 then
        consume(0, f)
        normalize()
        foundState = s
        val result = symbol(s)
        prevSuccess = if 2 * f > sum then 1 else 0
        runLength += prevSuccess
        setSummFreq(mc, sum + 4)
        setFreq(s, f + 4)
        if f + 4 > MaxFreq then rescale()
        nextContext()
        return result
      prevSuccess = 0
      if compareUnsigned(target, sum) >= 0 then throw RarException.corrupt("RAR PPMd frequency sum is invalid")
      var below = f
      var i     = count - 1
      while i > 0 do
        s += StateSize
        f = freq(s)
        if target < below + f then
          consume(below, f)
          normalize()
          foundState = s
          val result = symbol(s)
          setSummFreq(mc, sum + 4)
          setFreq(s, f + 4)
          if f + 4 > freq(s - StateSize) then
            swapStates(s, s - StateSize)
            foundState = s - StateSize
            if f + 4 > MaxFreq then rescale()
          nextContext()
          return result
        below += f
        i -= 1
      consume(below, sum - below)
      hiBitsFlag = hiBits(symbol(foundState), 3)
      startMask()
      maskStates(mc, count)
    else
      val s = oneState(mc)
      hiBitsFlag = hiBits(symbol(foundState), 3)
      val cell = (freq(s) - 1) * 64 + prevSuccess + ((runLength >> 26) & 0x20) + NsToBsIndex(numStats(suffix(mc)) - 1) +
        hiBits(symbol(s), 4) + hiBitsFlag
      val old   = binSumm(cell)
      val size0 = (range >>> 14) * old
      val prob  = old - ((old + (1 << (PeriodBits - 2))) >> PeriodBits)
      if compareUnsigned(code, size0) < 0 then
        binSumm(cell) = prob + (1 << IntBits)
        range = size0
        normalize()
        val result = symbol(s)
        val f      = freq(s)
        foundState = s
        prevSuccess = 1
        runLength += 1
        if f < 128 then setFreq(s, f + 1)
        nextContext()
        return result
      binSumm(cell) = prob
      initEsc = ExpEscape(prob >> 10)
      low += size0
      code -= size0
      range = (range & ~(BinScale - 1)) - size0
      startMask()
      masked(symbol(s)) = stamp
      prevSuccess = 0

    while true do
      normalize()
      var c         = minContext
      val numMasked = numStats(c)
      while
        orderFall += 1
        c = suffix(c)
        if c == 0 then return -1
        numStats(c) == numMasked
      do ()
      val first = stats(c)
      val total = numStats(c)
      minContext = c
      var hiCount = 0
      var k       = 0
      var s       = first
      while k < total do
        if masked(symbol(s)) != stamp then hiCount += freq(s)
        s += StateSize
        k += 1
      val see     = seeIndex(c, total, numMasked)
      var escFreq = 1
      if see != DummySee then
        val r = seeSumm(see) >> seeShift(see)
        seeSumm(see) = (seeSumm(see) - r) & 0xffff
        escFreq = if r == 0 then 1 else r
      val sum = escFreq + hiCount
      if compareUnsigned(sum, range) > 0 then throw RarException.corrupt("RAR PPMd escape range is invalid")
      range = divideUnsigned(range, sum)
      val target = divideUnsigned(code, range)
      if compareUnsigned(target, hiCount) < 0 then
        var below = 0
        var f     = 0
        s = first - StateSize
        while target >= below + f do
          below += f
          s += StateSize
          f = if masked(symbol(s)) != stamp then freq(s) else 0
        consume(below, f)
        normalize()
        if seeShift(see) < PeriodBits then
          seeCount(see) = (seeCount(see) - 1) & 0xff
          if seeCount(see) == 0 then
            seeSumm(see) = (seeSumm(see) << 1) & 0xffff
            seeCount(see) = 3 << seeShift(see)
            seeShift(see) += 1
        foundState = s
        val result = symbol(s)
        runLength = initRl
        setSummFreq(c, summFreq(c) + 4)
        setFreq(s, f + 4)
        if f + 4 > MaxFreq then rescale()
        updateModel()
        return result
      if compareUnsigned(target, sum) >= 0 then throw RarException.corrupt("RAR PPMd escape symbol is invalid")
      consume(hiCount, sum - hiCount)
      seeSumm(see) = (seeSumm(see) + sum) & 0xffff
      maskStates(c, total)
    -1

  private def seeIndex(c: Int, total: Int, numMasked: Int): Int =
    if total == 256 then DummySee
    else
      val nonMasked = total - numMasked
      val further   = numStats(suffix(c)) - total
      NsToIndex(nonMasked - 1) * 16 +
        // A shorter suffix context counts as an endless one.
        (if further < 0 || nonMasked < further then 1 else 0) +
        (if summFreq(c) < 11 * total then 2 else 0) +
        (if numMasked > nonMasked then 4 else 0) + hiBitsFlag

  private def startMask(): Unit =
    stamp += 1
    if stamp == 0 then
      java.util.Arrays.fill(masked, 0)
      stamp = 1

  private def maskStates(c: Int, count: Int): Unit =
    var s = stats(c)
    var k = 0
    while k < count do
      masked(symbol(s)) = stamp
      s += StateSize
      k += 1

private[rar] object Ppmd7:
  private val MaxFreq    = 124
  private val UnitSize   = 12
  private val StateSize  = 6
  private val IntBits    = 7
  private val PeriodBits = 7
  private val BinScale   = 1 << (IntBits + PeriodBits)
  private val NumIndexes = 38
  private val MaxOrder   = 64
  private val Top        = 1 << 24
  private val Bottom     = 1 << 15

  /** The escape estimators: 25 rows of 16, and one for contexts with all symbols. */
  private val DummySee = 25 * 16
  private val SeeSize  = DummySee + 1

  private val ExpEscape  = Array(25, 14, 9, 7, 5, 5, 4, 4, 4, 3, 3, 3, 2, 2, 2, 2)
  private val InitBinEsc = Array(0x3cdd, 0x1f3f, 0x59bf, 0x48f3, 0x64a1, 0x5abc, 0x6632, 0x6051)

  private val Short16: VarHandle =
    MethodHandles.byteArrayViewVarHandle(classOf[Array[Short]], ByteOrder.LITTLE_ENDIAN)
  private val Int32: VarHandle =
    MethodHandles.byteArrayViewVarHandle(classOf[Array[Int]], ByteOrder.LITTLE_ENDIAN)

  /** Units in a block of each free list. */
  private val IndexToUnits: Array[Int] =
    Array.tabulate(NumIndexes)(i => if i >= 12 then 4 else (i >> 2) + 1).scanLeft(0)(_ + _).tail

  /** The free list for `units - 1` units. */
  private val UnitsToIndex: Array[Int] = Array.tabulate(128)(k => IndexToUnits.indexWhere(_ > k))

  private def unitsToIndex(units: Int): Int = UnitsToIndex(units - 1)

  private val NsToBsIndex: Array[Int] = Array.tabulate(256)(i => if i == 0 then 0 else if i == 1 then 2 else if i < 11 then 4 else 6)

  private val NsToIndex: Array[Int] =
    val result = new Array[Int](256)
    var m      = 3
    var k      = 1
    var i      = 0
    while i < 256 do
      if i < 3 then result(i) = i
      else
        result(i) = m
        k -= 1
        if k == 0 then
          m += 1
          k = m - 2
      i += 1
    result

  /** Whether a symbol is 0x40 or higher, as bit `shift`. */
  private def hiBits(symbol: Int, shift: Int): Int = ((symbol + 0xc0) >> (8 - shift)) & (1 << shift)
