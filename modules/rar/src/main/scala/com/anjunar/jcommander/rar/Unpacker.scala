/* Ported from rars (https://github.com/bitplane/rars), codec/rar50.rs (FilterStage) and rar15_40/extract.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.io.{InputStream, OutputStream}
import scala.collection.mutable

/** Unpacks the entries of an archive one after the other. An instance keeps the state that the next
  * entry of a solid archive starts from.
  */
private[rar] trait Unpacker:
  /** Unpacks one entry.
    *
    * Stops at `size` bytes, or at the end of the packed stream if that comes first or if `size` is
    * negative (unknown). Whether the result is complete is for the caller to check.
    *
    * @param solid whether the entry continues the history of the one before
    */
  def unpack(packed: InputStream, size: Long, solid: Boolean, out: OutputStream): Unit

/** A transform of a range of an entry's unpacked bytes, which keeps their number.
  *
  * @param start position in the entry
  */
private[rar] final case class PendingFilter(start: Long, length: Int, transform: (Array[Byte], Int) => Unit)

/** Passes unpacked bytes on, undoing filters on the way. Only the bytes that a filter still needs
  * are held back; the window keeps the unfiltered ones.
  */
private[rar] final class FilterStage extends Window.Output:
  import FilterStage.*

  private var out: OutputStream = OutputStream.nullOutputStream()
  private var limit             = Long.MaxValue
  private var position          = 0L
  private val filters           = mutable.ArrayDeque.empty[PendingFilter]
  private var held              = new Array[Byte](0)
  private var heldCount         = 0

  /** Starts an entry; bytes past `size` (if not negative) are dropped. */
  def start(target: OutputStream, size: Long): Unit =
    out = target
    limit = if size < 0 then Long.MaxValue else size
    position = 0
    filters.clear()
    heldCount = 0

  /** Adds a filter. Its range must not start before the bytes written to the window so far. */
  def add(filter: PendingFilter): Unit =
    if filter.length < 0 || filter.length > MaxLength || filters.length >= MaxFilters then
      throw RarException.corrupt("RAR filter range is too large")
    if filter.start + filter.length > limit then throw RarException.corrupt("RAR filter range exceeds the entry")
    if filter.length > 0 then filters += filter

  /** Adds a filter unless it starts after the end of the entry, as RAR 2.9 allows. */
  def addIfInside(filter: PendingFilter): Unit = if filter.start < limit then add(filter)

  /** Drops all filters that were not applied yet. */
  def clear(): Unit = filters.clear()

  override def accept(bytes: Array[Byte], from: Int, count: Int): Unit =
    var at   = from
    var left = math.min(count.toLong, limit - position).toInt
    if filters.isEmpty && left > 0 then
      out.write(bytes, at, left)
      position += left
    else
      if heldCount == 0 && left > 0 then
        // Bytes before the first filter need no holding.
        val direct = math.min(firstStart - position, left.toLong).toInt
        if direct > 0 then
          out.write(bytes, at, direct)
          position += direct
          at += direct
          left -= direct
      if left > 0 then
        if held.length - heldCount < left then
          held = java.util.Arrays.copyOf(held, math.max(held.length * 2, heldCount + left))
        System.arraycopy(bytes, at, held, heldCount, left)
        heldCount += left
        position += left
        release()

  private def firstStart: Long =
    var first = Long.MaxValue
    filters.foreach(f => first = math.min(first, f.start))
    first

  private def release(): Unit =
    val base = position - heldCount
    while filters.nonEmpty && filters.head.start + filters.head.length <= position do
      val filter = filters.removeHead()
      filter.transform(held, (filter.start - base).toInt)
    val ready = math.min(firstStart - base, heldCount.toLong).toInt
    if ready > 0 then
      out.write(held, 0, ready)
      heldCount -= ready
      System.arraycopy(held, ready, held, 0, heldCount)

  /** Ends the entry. A filter whose range is not complete fails it. */
  def finish(): Unit =
    out = OutputStream.nullOutputStream()
    if filters.nonEmpty then throw RarException.endOfData()

private[rar] object FilterStage:
  private val MaxLength  = 64 << 20
  private val MaxFilters = 65536
