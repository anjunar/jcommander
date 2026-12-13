package com.anjunar.jcommander.domain

import java.util.{HexFormat, Locale}

/** The hash functions of "Prüfsummen", with the extension of their checksum files (`.sha256`) and
  * the length of a hash in hex digits.
  */
enum HashAlgorithm(val title: String, val javaName: String, val extension: String, val hexLength: Int):
  case Md5    extends HashAlgorithm("MD5", "MD5", "md5", 32)
  case Sha1   extends HashAlgorithm("SHA-1", "SHA-1", "sha1", 40)
  case Sha256 extends HashAlgorithm("SHA-256", "SHA-256", "sha256", 64)
  case Sha512 extends HashAlgorithm("SHA-512", "SHA-512", "sha512", 128)

object HashAlgorithm:
  /** The algorithm the name of a checksum file stands for: `x.sha256`, `x.sha256sum`, `SHA256SUMS`,
    * `MD5SUMS.txt`.
    */
  def ofFileName(name: String): Option[HashAlgorithm] =
    val lower     = name.toLowerCase(Locale.ROOT)
    val extension = lower.lastIndexOf('.') match
      case -1  => ""
      case dot => lower.substring(dot + 1)
    values
      .find(algorithm => extension == algorithm.extension || extension == algorithm.extension + "sum")
      .orElse(values.find(algorithm => lower.startsWith(algorithm.extension + "sums")))

  /** The algorithm a BSD-style line or a prefix names: `SHA256`, `SHA-256`, `sha1`, `MD5`. */
  def ofTag(tag: String): Option[HashAlgorithm] =
    val plain = tag.toLowerCase(Locale.ROOT).replace("-", "")
    values.find(_.extension == plain)

  /** The algorithm whose hashes have this many hex digits. */
  def ofLength(hexLength: Int): Option[HashAlgorithm] = values.find(_.hexLength == hexLength)

/** One line of a checksum file: the hash a file should have. `name` is relative to the folder of the
  * checksum file, with `/` between folders; `hex` is in lower case. `tag` is the algorithm a BSD-style
  * line names; `algorithm` is empty when that tag is unknown or does not fit the length of the hash.
  */
final case class ChecksumEntry(name: String, hex: String, algorithm: Option[HashAlgorithm], tag: Option[String] = None)

/** Checksum files as `sha256sum`, `md5sum` and their BSD counterparts write them. */
object ChecksumFile:
  private val Gnu   = """([0-9a-fA-F]{32,128}) ([ *])(.+)""".r
  private val Loose = """([0-9a-fA-F]{32,128})\s+\*?(.+)""".r
  private val Bsd   = """([A-Za-z][A-Za-z0-9-]*) ?\((.+)\) ?= ?([0-9a-fA-F]{32,128})""".r

  /** The entries of a checksum file: GNU lines (`hash  name`, `hash *name`, a leading `\` for an
    * escaped name) and BSD lines (`SHA256 (name) = hash`). Blank lines, comments (`#`, `;`) and other
    * lines are skipped. Without escaping, a `\` in a name separates folders, as Windows tools write it.
    */
  def parse(text: String): Vector[ChecksumEntry] =
    text.split("\r\n|\n|\r").iterator.flatMap(line).toVector

  private def line(raw: String): Option[ChecksumEntry] =
    val trimmed = raw.stripLeading()
    if trimmed.isEmpty || trimmed.startsWith("#") || trimmed.startsWith(";") then None
    else
      val escaped = trimmed.startsWith("\\")
      val body    = if escaped then trimmed.substring(1) else trimmed
      def name(value: String): String = if escaped then unescape(value) else value.replace('\\', '/')
      body match
        case Gnu(hex, _, file) => entry(name(file), hex, HashAlgorithm.ofLength(hex.length))
        case Bsd(tag, file, hex) =>
          entry(name(file), hex, HashAlgorithm.ofTag(tag).filter(_.hexLength == hex.length), Some(tag))
        case Loose(hex, file) => entry(name(file), hex, HashAlgorithm.ofLength(hex.length))
        case _                => None

  private def entry(name: String, hex: String, algorithm: Option[HashAlgorithm], tag: Option[String] = None): Option[ChecksumEntry] =
    Option.when(name.nonEmpty)(ChecksumEntry(name, hex.toLowerCase(Locale.ROOT), algorithm, tag))

  /** One line per file, as `sha256sum -b` writes them: `hash *name`. A name with `\` or a line break
    * gets GNU's escaping: the line starts with `\`, and these characters are written as `\\`, `\n`, `\r`.
    */
  def render(entries: Seq[(String, String)]): String =
    entries.map { (name, hex) =>
      if name.exists(c => c == '\\' || c == '\n' || c == '\r') then s"\\$hex *${escape(name)}\n"
      else s"$hex *$name\n"
    }.mkString

  /** Where a listed name is: below `folder`, or an absolute path as it stands. */
  def resolve(folder: Location, name: String): Location =
    val unified   = name.replace('\\', '/')
    val driveRoot = unified.length >= 3 && VfsPath.isWindowsDrive(unified.take(2)) && unified.charAt(2) == '/'
    if driveRoot then Location(RootRef.Local, VfsPath.of(unified))
    else if unified.startsWith("/") then Location(folder.root, VfsPath.of(unified))
    else unified.split('/').iterator.filter(_.nonEmpty).foldLeft(folder)(_ / _)

  private def escape(name: String): String =
    name.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")

  private def unescape(name: String): String =
    val out = new StringBuilder
    var i   = 0
    while i < name.length do
      val c = name.charAt(i)
      if c == '\\' && i + 1 < name.length then
        name.charAt(i + 1) match
          case 'n'   => out += '\n'
          case 'r'   => out += '\r'
          case other => out += other
        i += 2
      else
        out += c
        i += 1
    out.toString

object Checksums:
  private val Grouped  = """[0-9a-fA-F\s:]+""".r
  private val Standing = """(?<![0-9a-fA-F])([0-9a-fA-F]{128}|[0-9a-fA-F]{64}|[0-9a-fA-F]{40}|[0-9a-fA-F]{32})(?![0-9a-fA-F])""".r

  def hex(bytes: Array[Byte]): String = HexFormat.of().formatHex(bytes)

  /** A hash typed or pasted by hand, in lower case: hex digits of a known length. Allowed around it:
    * spaces or colons between the digits (`e3 b0 c4 …`), a prefix such as `sha256:` and a file name, as
    * in a line of a checksum file.
    */
  def parseHash(text: String): Option[String] =
    val trimmed = text.trim
    val digits  = trimmed.filterNot(c => c.isWhitespace || c == ':')
    val whole =
      Option.when(Grouped.matches(trimmed) && HashAlgorithm.ofLength(digits.length).isDefined)(digits)
    whole.orElse(Standing.findFirstMatchIn(trimmed).map(_.group(1))).map(_.toLowerCase(Locale.ROOT))
