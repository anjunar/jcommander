package com.anjunar.jcommander.licensing

import java.io.IOException
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.{US_ASCII, UTF_8}
import java.nio.file.{Path, Paths, StandardOpenOption}
import java.util.zip.CRC32
import scala.jdk.OptionConverters.*

/** The stamp of a personal build: the buyer's license key appended to the finished executable, the watermark of the
  * build. A build for one customer is the general build with its stamp; it starts licensed to that customer and tells
  * whom a copy found elsewhere was sold to ([[read]]). The stamp is signed like any license key, so it cannot be
  * forged; whoever removes it is left with the trial.
  *
  * Layout at the end of the file: `<key, UTF-8> <"JCSTAMP1"> <length of the key, 4 bytes> <CRC-32 of the key,
  * 4 bytes>`, big endian. Windows and Linux load an executable without looking at what follows its sections. A
  * signature (Authenticode) added after stamping goes behind the stamp, which is why [[read]] searches the end of the
  * file rather than reading its last bytes.
  */
object BuildStamp:
  private val Magic      = "JCSTAMP1".getBytes(US_ASCII)
  private val FooterSize = Magic.length + 8
  private val MaxKey     = 16 * 1024
  /** How far from the end a stamp is searched: room for a signature behind it. */
  private val SearchSpan = 1024 * 1024

  /** The license key stamped into `file`, if it has one. */
  def read(file: Path): Option[String] =
    try
      val channel = FileChannel.open(file, StandardOpenOption.READ)
      try
        val (tail, _) = readTail(channel)
        find(tail, tail.length).map(_._1)
      finally channel.close()
    catch case _: IOException => None

  /** Stamps `key` into `file`, replacing a stamp at its end. A signed Windows executable is refused: stamping would
    * break its signature, so stamp first and sign afterwards.
    */
  def stamp(file: Path, key: String): Unit =
    val bytes = LicenseKey.normalize(key).getBytes(UTF_8)
    require(bytes.nonEmpty && bytes.length <= MaxKey, "A stamp holds one license key")
    val channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)
    try
      if authenticodeSigned(channel) then
        throw new IOException(s"$file is signed: stamp it before signing")
      val (tail, offset) = readTail(channel)
      // A stamp right at the end is replaced.
      find(tail, tail.length).filter(_._3 == tail.length).foreach { (_, start, _) =>
        channel.truncate(offset + start)
      }
      val crc = new CRC32
      crc.update(bytes)
      val footer = ByteBuffer.allocate(FooterSize).order(ByteOrder.BIG_ENDIAN)
      footer.put(Magic).putInt(bytes.length).putInt(crc.getValue.toInt).flip()
      channel.position(channel.size())
      channel.write(ByteBuffer.wrap(bytes))
      channel.write(footer)
      channel.force(true)
    finally channel.close()

  /** The last [[SearchSpan]] bytes of `channel` and the position they start at. */
  private def readTail(channel: FileChannel): (Array[Byte], Long) =
    val size   = channel.size()
    val offset = math.max(0L, size - SearchSpan)
    val tail   = ByteBuffer.allocate((size - offset).toInt)
    while tail.hasRemaining && channel.read(tail, offset + tail.position()) > 0 do ()
    (java.util.Arrays.copyOf(tail.array(), tail.position()), offset)

  /** The executable of this process, where a native image finds its own stamp. */
  def ownExecutable: Option[Path] =
    ProcessHandle.current().info().command().toScala.map(Paths.get(_))

  /** The last valid stamp in `data(0 until length)`: its key, where the key starts and where the footer ends. */
  private def find(data: Array[Byte], length: Int): Option[(String, Int, Int)] =
    var at = length - FooterSize
    var found = Option.empty[(String, Int, Int)]
    while found.isEmpty && at >= 0 do
      if matches(data, at) then
        val buffer = ByteBuffer.wrap(data, at + Magic.length, 8).order(ByteOrder.BIG_ENDIAN)
        val size   = buffer.getInt
        val crc    = buffer.getInt
        val start  = at - size
        if size > 0 && size <= MaxKey && start >= 0 then
          val check = new CRC32
          check.update(data, start, size)
          if check.getValue.toInt == crc then
            found = Some((new String(data, start, size, UTF_8), start, at + FooterSize))
      at -= 1
    found

  private def matches(data: Array[Byte], at: Int): Boolean =
    var i = 0
    while i < Magic.length && data(at + i) == Magic(i) do i += 1
    i == Magic.length

  /** Whether `channel` is a Windows executable with a signature (its certificate table is not empty). */
  private def authenticodeSigned(channel: FileChannel): Boolean =
    def littleEndian(position: Long, bytes: Int): Long =
      val buffer = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN)
      if channel.read(buffer, position) < bytes then -1L
      else
        buffer.flip()
        if bytes == 2 then (buffer.getShort & 0xffff).toLong else buffer.getInt & 0xffffffffL
    if littleEndian(0, 2) != 0x5a4d then false // "MZ"
    else
      val pe = littleEndian(0x3c, 4)
      if pe <= 0 || littleEndian(pe, 4) != 0x4550 then false // "PE\0\0"
      else
        val optional    = pe + 4 + 20
        val directories = littleEndian(optional, 2) match
          case 0x20b => optional + 112 // PE32+
          case _     => optional + 96 // PE32
        littleEndian(directories + 4 * 8 + 4, 4) > 0
