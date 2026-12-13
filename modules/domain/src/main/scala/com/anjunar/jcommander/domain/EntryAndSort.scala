package com.anjunar.jcommander.domain

import java.time.Instant
import java.util.Locale

enum EntryKind:
  case File, Directory, Symlink, Other

final case class EntryAttributes(
    hidden: Boolean = false,
    readOnly: Boolean = false,
    system: Boolean = false,
    archive: Boolean = false,
    directoryTarget: Boolean = false,
    posixPermissions: Option[String] = None
):
  def isDirectoryLike(kind: EntryKind): Boolean =
    kind == EntryKind.Directory || (kind == EntryKind.Symlink && directoryTarget)

  def flagsString(kind: EntryKind): String =
    posixPermissions.getOrElse {
      val b = new java.lang.StringBuilder(6)
      if readOnly then b.append('R')
      if hidden then b.append('H')
      if system then b.append('S')
      if isDirectoryLike(kind) then b.append('D')
      if archive then b.append('A')
      if kind == EntryKind.Symlink then b.append('L')
      b.toString
    }

/** Metadata of a single file-system object (§4.1).
  *
  * @param origin real location of an entry listed by a virtual provider such as search results
  *               (§4.4); views address the entry there, so every command acts on the real object.
  */
final case class Entry(
    name: String,
    kind: EntryKind,
    size: Option[Long],
    modified: Option[Instant],
    attributes: EntryAttributes = EntryAttributes(),
    linkTarget: Option[String] = None,
    origin: Option[Location] = None
):
  def isDirectory: Boolean = attributes.isDirectoryLike(kind)

  /** Whether this entry was changed later than `other`, compared to the whole second:
    * SFTP and many file systems keep no fractions, so a copy is not "newer" than its source. */
  def newerThan(other: Entry): Boolean =
    (modified, other.modified) match
      case (Some(a), Some(b)) => a.getEpochSecond > b.getEpochSecond
      case _                  => false

  def extension: String =
    if isDirectory then ""
    else
      val dot = name.lastIndexOf('.')
      if dot <= 0 || dot == name.length - 1 then ""
      else name.substring(dot + 1).toLowerCase(Locale.ROOT)

/** Addressable entry selected or focused in a view (§7.3). */
final case class Item(
    location: Location,
    entry: Entry,
    isParentLink: Boolean = false
):
  def name: String        = entry.name
  def isDirectory: Boolean = isParentLink || entry.isDirectory

enum SortKey:
  case Name, Extension, Modified, Size

  def id: String = this match
    case Name      => "name"
    case Extension => "extension"
    case Modified  => "date"
    case Size      => "size"

object SortKey:
  def fromId(id: String): Option[SortKey] = id.toLowerCase(Locale.ROOT) match
    case "name"                 => Some(Name)
    case "extension" | "ext"    => Some(Extension)
    case "date" | "modified"    => Some(Modified)
    case "size"                 => Some(Size)
    case _                      => None

final case class SortSpec(
    key: SortKey = SortKey.Name,
    descending: Boolean = false,
    foldersFirst: Boolean = true
):
  def toggledOn(clicked: SortKey): SortSpec =
    if key == clicked then copy(descending = !descending)
    else copy(key = clicked, descending = false)

/** Domain sorting rules (§7.5): `..` always first, optional folders-first regardless of direction,
  * and natural alphanumeric ordering for names (`file2` < `file10`).
  */
object EntrySorting:

  def ordering(spec: SortSpec): Ordering[Item] = (a: Item, b: Item) =>
    if a.isParentLink != b.isParentLink then
      if a.isParentLink then -1 else 1
    else if a.isParentLink && b.isParentLink then 0
    else
      val groupCmp =
        if spec.foldersFirst && a.isDirectory != b.isDirectory then
          if a.isDirectory then -1 else 1
        else 0
      if groupCmp != 0 then groupCmp
      else
        val raw = spec.key match
          case SortKey.Name =>
            compareNames(a.entry.name, b.entry.name)
          case SortKey.Extension =>
            val extCmp = compareNaturalIgnoreCase(a.entry.extension, b.entry.extension)
            if extCmp != 0 then extCmp else compareNames(a.entry.name, b.entry.name)
          case SortKey.Modified =>
            val ta = a.entry.modified.fold(Long.MinValue)(_.toEpochMilli)
            val tb = b.entry.modified.fold(Long.MinValue)(_.toEpochMilli)
            val c  = java.lang.Long.compare(ta, tb)
            if c != 0 then c else compareNames(a.entry.name, b.entry.name)
          case SortKey.Size =>
            val sa = a.entry.size.getOrElse(0L)
            val sb = b.entry.size.getOrElse(0L)
            val c  = java.lang.Long.compare(sa, sb)
            if c != 0 then c else compareNames(a.entry.name, b.entry.name)
        if spec.descending then -raw else raw

  def compareNames(a: String, b: String): Int =
    val ci = compareNaturalIgnoreCase(a, b)
    if ci != 0 then ci else a.compareTo(b)

  /** Natural case-insensitive alphanumeric comparison (`item2` < `item10`). */
  def compareNaturalIgnoreCase(a: String, b: String): Int =
    var ia = 0
    var ib = 0
    val na = a.length
    val nb = b.length

    while ia < na && ib < nb do
      val ca = a.charAt(ia)
      val cb = b.charAt(ib)
      if ca.isDigit && cb.isDigit then
        // Skip leading zeros while tracking run length for tie-breaking
        var za = ia
        while za < na && a.charAt(za) == '0' do za += 1
        var zb = ib
        while zb < nb && b.charAt(zb) == '0' do zb += 1

        var ea = za
        while ea < na && a.charAt(ea).isDigit do ea += 1
        var eb = zb
        while eb < nb && b.charAt(eb).isDigit do eb += 1

        val lenA = ea - za
        val lenB = eb - zb
        if lenA != lenB then return Integer.compare(lenA, lenB)

        var k = 0
        while k < lenA do
          val da = Character.digit(a.charAt(za + k), 10)
          val db = Character.digit(b.charAt(zb + k), 10)
          if da != db then return Integer.compare(da, db)
          k += 1

        val fullLenA = ea - ia
        val fullLenB = eb - ib
        if fullLenA != fullLenB then return Integer.compare(fullLenA, fullLenB)

        ia = ea
        ib = eb
      else
        val la = Character.toLowerCase(Character.toUpperCase(ca))
        val lb = Character.toLowerCase(Character.toUpperCase(cb))
        if la != lb then return Character.compare(la, lb)
        ia += 1
        ib += 1

    Integer.compare(na - ia, nb - ib)
