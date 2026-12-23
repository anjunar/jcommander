package com.anjunar.jcommander.vfs.archive

import java.io.{ByteArrayOutputStream, OutputStream}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.{UTF_16BE, US_ASCII, UTF_8}
import java.nio.file.{Files, Path}
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.zip.CRC32
import scala.collection.mutable
import scala.util.Using

import org.apache.commons.compress.archivers.sevenz.{SevenZArchiveEntry, SevenZOutputFile}
import org.apache.commons.compress.archivers.tar.{TarArchiveEntry, TarArchiveOutputStream, TarConstants}
import org.apache.commons.compress.archivers.zip.{ZipArchiveEntry, ZipArchiveOutputStream}
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.ScriptedInteraction

/** Fake ports and archive generators for the archive provider tests. */
object ArchiveTestSupport:

  val Time: Instant = Instant.parse("2024-05-06T07:08:10Z")

  def withTempDir[A](body: Path => A): A =
    val dir = Files.createTempDirectory("jc-archive-test")
    try body(dir)
    finally ArchiveIo.deleteTree(dir)

  final class TestDirectories(root: Path) extends AppDirectories:
    override def configDirectory: Path = Files.createDirectories(root.resolve("config"))
    override def cacheDirectory: Path  = Files.createDirectories(root.resolve("cache"))

  /** Local files as themselves; archive members as temporary copies read through `provider`. */
  final class TestContainerAccess(cache: Path) extends ContainerAccess:
    var provider: VfsProvider = null
    val closedLocals          = mutable.ArrayBuffer.empty[Path]

    override def stat(location: Location)(using Cancel): Entry =
      Using.resource(provider.open(location.root))(_.stat(location.path))

    override def openLocal(location: Location)(using Cancel): LocalFile = location.root match
      case RootRef.Local =>
        val path = Location.toLocalPath(location).get
        new LocalFile(path, temporary = false, () => closedLocals.synchronized { closedLocals += path })
      case root =>
        val copy = Files.createTempFile(Files.createDirectories(cache), "copy-", ".bin")
        Using.resource(provider.open(root)) { session =>
          Using.resource(session.read(location.path)) { in =>
            Files.write(copy, in.readAllBytes(Int.MaxValue))
          }
        }
        new LocalFile(copy, temporary = true, () => Files.deleteIfExists(copy))

  final case class Fixture(dir: Path, access: TestContainerAccess, provider: ArchiveVfsProvider):
    def root(file: Path): RootRef = RootRef.Archive(Location.fromLocalPath(file))

  def fixture(dir: Path, interaction: Interaction = new ScriptedInteraction): Fixture =
    val access   = new TestContainerAccess(dir.resolve("copies"))
    val provider = new ArchiveVfsProvider(access, new TestDirectories(dir.resolve("app")), ArchiveBackends.defaults, interaction)
    access.provider = provider
    Fixture(dir, access, provider)

  // --- reading helpers ---

  def readText(session: VfsSession, path: String)(using Cancel): String =
    Using.resource(session.read(VfsPath.of(path)))(ch => new String(ch.readAllBytes(Int.MaxValue), UTF_8))

  def names(session: VfsSession, path: String)(using Cancel): Vector[String] =
    session.list(VfsPath.of(path)).flatten.map(_.name).toVector.sorted

  def readRandom(channel: RandomReadChannel, position: Long, length: Int)(using Cancel): String =
    val buf = ByteBuffer.allocate(length)
    var pos = position
    var eof = false
    while buf.hasRemaining && !eof do
      val n = channel.read(pos, buf)
      if n < 0 then eof = true else pos += n
    new String(buf.array(), 0, buf.position(), UTF_8)

  // --- generators ---

  sealed trait Spec
  final case class FileSpec(name: String, content: String) extends Spec
  final case class DirSpec(name: String) extends Spec

  def zip(file: Path, entries: Seq[Spec], stored: Set[String] = Set.empty): Path =
    Using.resource(new ZipArchiveOutputStream(file.toFile)) { out =>
      entries.foreach {
        case DirSpec(name) =>
          val e = new ZipArchiveEntry(name)
          e.setLastModifiedTime(FileTime.from(Time))
          out.putArchiveEntry(e)
          out.closeArchiveEntry()
        case FileSpec(name, content) =>
          val bytes = content.getBytes(UTF_8)
          val e     = new ZipArchiveEntry(name)
          e.setLastModifiedTime(FileTime.from(Time))
          if stored(name) then
            val crc = new CRC32
            crc.update(bytes)
            e.setMethod(java.util.zip.ZipEntry.STORED)
            e.setSize(bytes.length.toLong)
            e.setCrc(crc.getValue)
          out.putArchiveEntry(e)
          out.write(bytes)
          out.closeArchiveEntry()
      }
    }
    file

  def zipBytes(entries: Seq[Spec]): Array[Byte] =
    val tmp = Files.createTempFile("jc-zip", ".zip")
    try
      zip(tmp, entries)
      Files.readAllBytes(tmp)
    finally Files.deleteIfExists(tmp)

  enum TarKind:
    case Plain, Gzip, Bzip2, Xz

  /** Entries: files, directories, plus a symlink `link.txt -> docs/a.txt` and a hard link. */
  def tar(file: Path, kind: TarKind, entries: Seq[Spec], links: Boolean = true): Path =
    val raw: OutputStream = Files.newOutputStream(file)
    val compressed = kind match
      case TarKind.Plain => raw
      case TarKind.Gzip  => new GzipCompressorOutputStream(raw)
      case TarKind.Bzip2 => new BZip2CompressorOutputStream(raw)
      case TarKind.Xz    => new XZCompressorOutputStream(raw)
    Using.resource(new TarArchiveOutputStream(compressed, "UTF-8")) { out =>
      out.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
      entries.foreach {
        case DirSpec(name) =>
          val e = new TarArchiveEntry(name)
          e.setModTime(FileTime.from(Time))
          out.putArchiveEntry(e)
          out.closeArchiveEntry()
        case FileSpec(name, content) =>
          val bytes = content.getBytes(UTF_8)
          val e     = new TarArchiveEntry(name, true)
          e.setSize(bytes.length.toLong)
          e.setMode(0x81a4) // 0100644
          e.setModTime(FileTime.from(Time))
          out.putArchiveEntry(e)
          out.write(bytes)
          out.closeArchiveEntry()
      }
      if links then
        val sym = new TarArchiveEntry("link.txt", TarConstants.LF_SYMLINK)
        sym.setLinkName("docs/a.txt")
        out.putArchiveEntry(sym)
        out.closeArchiveEntry()
        val hard = new TarArchiveEntry("hard.txt", TarConstants.LF_LINK)
        hard.setLinkName("docs/a.txt")
        out.putArchiveEntry(hard)
        out.closeArchiveEntry()
    }
    file

  def sevenZip(file: Path, entries: Seq[Spec]): Path =
    Using.resource(new SevenZOutputFile(file.toFile)) { out =>
      entries.foreach {
        case DirSpec(name) =>
          val e = new SevenZArchiveEntry()
          e.setName(name)
          e.setDirectory(true)
          e.setLastModifiedTime(FileTime.from(Time))
          out.putArchiveEntry(e)
          out.closeArchiveEntry()
        case FileSpec(name, content) =>
          val e = new SevenZArchiveEntry()
          e.setName(name)
          e.setLastModifiedTime(FileTime.from(Time))
          out.putArchiveEntry(e)
          out.write(content.getBytes(UTF_8))
          out.closeArchiveEntry()
      }
    }
    file

  /** A RAR 2.9/4 archive with stored (method 0x30) entries, written by hand. */
  def rar4(file: Path, entries: Seq[Spec]): Path =
    val out = new ByteArrayOutputStream()
    out.write(Array[Byte](0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x00))
    // Main archive header: type 0x73, flags 0, size 13, 6 reserved bytes.
    writeRarBlock(out, 0x73, 0, Array.fill[Byte](6)(0))
    entries.foreach { spec =>
      val (name, data, dir) = spec match
        case FileSpec(n, c) => (n, c.getBytes(UTF_8), false)
        case DirSpec(n)     => (n.stripSuffix("/").stripSuffix("\\"), Array.emptyByteArray, true)
      val nameBytes = name.getBytes(US_ASCII)
      val crc       = new CRC32
      crc.update(data)
      val body = ByteBuffer.allocate(25 + nameBytes.length).order(java.nio.ByteOrder.LITTLE_ENDIAN)
      body.putInt(data.length)                   // PACK_SIZE
      body.putInt(data.length)                   // UNP_SIZE
      body.put(2.toByte)                         // HOST_OS Win32
      body.putInt(crc.getValue.toInt)            // FILE_CRC
      body.putInt(dosTime(2024, 5, 6, 7, 8, 10)) // FTIME
      body.put(20.toByte)                        // UNP_VER
      body.put(0x30.toByte)                      // METHOD store
      body.putShort(nameBytes.length.toShort)    // NAME_SIZE
      body.putInt(if dir then 0x10 else 0x20)    // ATTR
      body.put(nameBytes)
      val flags = 0x8000 | (if dir then 0x00e0 else 0)
      writeRarBlock(out, 0x74, flags, body.array())
      out.write(data)
    }
    writeRarBlock(out, 0x7b, 0x4000, Array.emptyByteArray)
    Files.write(file, out.toByteArray)

  private def writeRarBlock(out: ByteArrayOutputStream, kind: Int, flags: Int, body: Array[Byte]): Unit =
    val size   = 7 + body.length
    val header = ByteBuffer.allocate(size - 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    header.put(kind.toByte)
    header.putShort(flags.toShort)
    header.putShort(size.toShort)
    header.put(body)
    val crc = new CRC32
    crc.update(header.array())
    val crcBytes = ByteBuffer.allocate(2).order(java.nio.ByteOrder.LITTLE_ENDIAN).putShort((crc.getValue & 0xffff).toShort)
    out.write(crcBytes.array())
    out.write(header.array())

  private val Rar5Signature = Array[Byte](0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x01, 0x00)

  /** A RAR 5 archive with stored entries and links, written by hand. */
  def rar5(
      file: Path,
      entries: Seq[Spec],
      symlink: Option[(String, String)] = None,
      hardlink: Option[(String, String)] = None
  ): Path =
    val out = new ByteArrayOutputStream()
    out.write(Rar5Signature)
    writeRar5Block(out, 1, Array[Byte](0))
    def entry(name: String, data: Array[Byte], dir: Boolean, extra: Array[Byte] = Array.emptyByteArray): Unit =
      val nameBytes = name.getBytes(UTF_8)
      val crc       = new CRC32
      crc.update(data)
      val fixed = ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(crc.getValue.toInt).array()
      // Flags (directory, CRC), size, attributes, CRC, compression, Unix host and name.
      val body = Array[Byte](if dir then 5 else 4, data.length.toByte, 0) ++ fixed ++
        Array[Byte](0, 1, nameBytes.length.toByte) ++ nameBytes
      writeRar5Block(out, 2, body, extra, data)
    def link(kind: Int, target: String): Array[Byte] =
      val name = target.getBytes(UTF_8)
      Array[Byte]((name.length + 4).toByte, 5, kind.toByte, 0, name.length.toByte) ++ name
    entries.foreach {
      case FileSpec(n, c) => entry(n, c.getBytes(UTF_8), dir = false)
      case DirSpec(n)     => entry(n.stripSuffix("/"), Array.emptyByteArray, dir = true)
    }
    symlink.foreach((name, target) => entry(name, Array.emptyByteArray, dir = false, link(1, target)))
    hardlink.foreach((name, target) => entry(name, Array.emptyByteArray, dir = false, link(4, target)))
    writeRar5Block(out, 5, Array[Byte](0))
    Files.write(file, out.toByteArray)

  /** The start of a RAR 5 archive with encrypted names: a header with a salt instead of the main one. */
  def rar5Locked(file: Path): Path =
    val out = new ByteArrayOutputStream()
    out.write(Rar5Signature)
    writeRar5Block(out, 4, new Array[Byte](3 + 16))
    Files.write(file, out.toByteArray)

  private def writeRar5Block(
      out: ByteArrayOutputStream,
      kind: Int,
      body: Array[Byte],
      extra: Array[Byte] = Array.emptyByteArray,
      data: Array[Byte] = Array.emptyByteArray
  ): Unit =
    // All numbers here are below 128, which RAR 5 stores as one byte.
    val sizes = (if extra.nonEmpty then Array(extra.length.toByte) else Array.emptyByteArray) ++
      (if data.nonEmpty then Array(data.length.toByte) else Array.emptyByteArray)
    val flags  = (if extra.nonEmpty then 1 else 0) | (if data.nonEmpty then 2 else 0)
    val fields = Array[Byte](kind.toByte, flags.toByte) ++ sizes ++ body ++ extra
    val header = Array[Byte](fields.length.toByte) ++ fields
    val crc    = new CRC32
    crc.update(header)
    out.write(ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(crc.getValue.toInt).array())
    out.write(header)
    out.write(data)

  private def dosTime(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int): Int =
    ((y - 1980) << 25) | (mo << 21) | (d << 16) | (h << 11) | (mi << 5) | (s / 2)

  /** A small ISO 9660 image: `readme.txt`, `docs/guide.txt`, `docs/deep/data.bin`, optionally
    * with a Joliet tree carrying the lower-case names.
    */
  def iso(file: Path, joliet: Boolean, readme: String, guide: String, data: String): Path =
    val sector = 2048
    val image  = mutable.ArrayBuffer.empty[Array[Byte]]
    def blank  = new Array[Byte](sector)
    (0 until 40).foreach(_ => image += blank)

    // Data extents.
    def place(content: String, at: Int): (Int, Int) =
      val bytes = content.getBytes(UTF_8)
      System.arraycopy(bytes, 0, image(at), 0, bytes.length)
      (at, bytes.length)
    val readmeExt = place(readme, 30)
    val guideExt  = place(guide, 31)
    val dataExt   = place(data, 32)

    def both32(b: Array[Byte], at: Int, v: Int): Unit =
      val le = ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(v).array()
      val be = ByteBuffer.allocate(4).order(java.nio.ByteOrder.BIG_ENDIAN).putInt(v).array()
      System.arraycopy(le, 0, b, at, 4)
      System.arraycopy(be, 0, b, at + 4, 4)

    def record(name: Array[Byte], lba: Int, size: Int, dir: Boolean): Array[Byte] =
      val len0 = 33 + name.length
      val len  = if len0 % 2 == 1 then len0 + 1 else len0
      val r    = new Array[Byte](len)
      r(0) = len.toByte
      both32(r, 2, lba)
      both32(r, 10, size)
      r(18) = 124; r(19) = 5; r(20) = 6; r(21) = 7; r(22) = 8; r(23) = 10; r(24) = 0
      r(25) = (if dir then 2 else 0).toByte
      r(28) = 1; r(31) = 1
      r(32) = name.length.toByte
      System.arraycopy(name, 0, r, 33, name.length)
      r

    def directory(at: Int, parent: Int, children: Seq[Array[Byte]]): Unit =
      val all = Seq(record(Array[Byte](0), at, sector, dir = true), record(Array[Byte](1), parent, sector, dir = true)) ++ children
      var pos = 0
      all.foreach { r =>
        System.arraycopy(r, 0, image(at), pos, r.length)
        pos += r.length
      }

    def isoName(s: String, dir: Boolean): Array[Byte] = (if dir then s.toUpperCase else s.toUpperCase + ";1").getBytes(US_ASCII)
    def jolietName(s: String, dir: Boolean): Array[Byte] = (if dir then s else s + ";1").getBytes(UTF_16BE)

    def tree(names: (String, Boolean) => Array[Byte], root: Int, docs: Int, deep: Int): Unit =
      directory(root, root, Seq(
        record(names("readme.txt", false), readmeExt._1, readmeExt._2, dir = false),
        record(names("docs", true), docs, sector, dir = true)
      ))
      directory(docs, root, Seq(
        record(names("guide.txt", false), guideExt._1, guideExt._2, dir = false),
        record(names("deep", true), deep, sector, dir = true)
      ))
      directory(deep, docs, Seq(record(names("data.bin", false), dataExt._1, dataExt._2, dir = false)))

    tree(isoName, 20, 21, 22)
    if joliet then tree(jolietName, 23, 24, 25)

    def descriptor(at: Int, kind: Int, root: Int): Unit =
      val d = image(at)
      d(0) = kind.toByte
      System.arraycopy("CD001".getBytes(US_ASCII), 0, d, 1, 5)
      d(6) = 1
      if kind != 255 then
        d(128) = 0; d(129) = 8; d(130) = 8; d(131) = 0 // block size 2048, both-endian
        both32(d, 80, image.length)
        val r = record(Array[Byte](0), root, sector, dir = true)
        System.arraycopy(r, 0, d, 156, 34)
        if kind == 2 then
          d(88) = '%'; d(89) = '/'; d(90) = 'E'
    descriptor(16, 1, 20)
    if joliet then
      descriptor(17, 2, 23)
      descriptor(18, 255, 0)
    else descriptor(17, 255, 0)

    Files.write(file, image.flatten.toArray)
