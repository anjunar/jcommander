package com.anjunar.jcommander.vfs.archive

import java.io.{BufferedInputStream, ByteArrayInputStream, EOFException, IOException, InputStream, SequenceInputStream}
import java.nio.charset.{Charset, StandardCharsets}
import java.security.MessageDigest
import java.util.zip.{CRC32, Inflater, InflaterInputStream}
import javax.crypto.{Cipher, Mac}
import javax.crypto.spec.SecretKeySpec

import org.apache.commons.compress.archivers.zip.{ZipArchiveEntry, ZipMethod, ZipShort}
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.deflate64.Deflate64CompressorInputStream

import com.anjunar.jcommander.domain.{Cancel, VfsError, VfsException}

/** Reads encrypted ZIP entries, which Commons Compress does not: the traditional encryption (ZipCrypto,
  * APPNOTE 6.1) and AES as defined by WinZip (AE-1 and AE-2). PKWARE's strong encryption is not supported.
  *
  * @param checkBytes values the last byte of a ZipCrypto header may have if the password is right
  */
private[archive] final class ZipDecryption(entry: ZipArchiveEntry, checkBytes: => Set[Int], raw: () => InputStream):
  import ZipDecryption.*

  private val aes: Option[AesField] =
    if entry.getMethod != ZipMethod.AES_ENCRYPTED.getCode then None
    else Some(AesField.of(entry).getOrElse(throw unsupported))

  /** The compression method below the encryption. */
  private val method: Int = aes.fold(entry.getMethod)(_.method)

  if entry.getGeneralPurposeBit.usesStrongEncryption() then throw unsupported
  if !readable(method) then throw VfsException(VfsError.Unsupported(s"zip compression method ${methodName(method)}"))

  private def unsupported = VfsException(VfsError.Unsupported(s"encrypted entry ${entry.getName}"))

  /** Whether `password` is the right one.
    *
    * @param known whether it was right for another entry. The one check byte of ZipCrypto also fits one in
    *              256 wrong passwords, so a new one has to unpack the content as well.
    */
  def accepts(password: Array[Byte], known: Boolean)(using cancel: Cancel): Boolean =
    decrypt(password) match
      case None => false
      case Some(plain) =>
        val stored = method == ZipMethod.STORED.getCode
        try
          if aes.isEmpty && !(known && stored) then
            // Damaged packed data shows at once, stored data only in the checksum at the end.
            ArchiveIo.probe(content(plain), if stored then Long.MaxValue else ArchiveIo.ProbeSize)
          true
        catch case _: IOException | _: IllegalArgumentException => false
        finally plain.close()

  /** The content; `password` has to be one that [[accepts]] confirmed. */
  def open(password: Array[Byte]): InputStream =
    val plain = decrypt(password).getOrElse(throw new IOException("wrong password"))
    try content(plain)
    catch
      case t: Throwable =>
        plain.close()
        throw t

  private def content(plain: InputStream): InputStream =
    val unpacked = ZipMethod.getMethodByCode(method) match
      case ZipMethod.STORED => plain
      case ZipMethod.DEFLATED =>
        val inflater = new Inflater(true)
        // Without a zlib header the inflater wants one more byte behind the data.
        new InflaterInputStream(new SequenceInputStream(plain, new ByteArrayInputStream(new Array[Byte](1))), inflater):
          override def close(): Unit =
            try super.close()
            finally inflater.end()
      case ZipMethod.ENHANCED_DEFLATED => new Deflate64CompressorInputStream(plain)
      case _                           => new BZip2CompressorInputStream(plain)
    // AE-2 leaves out the checksum, since the authentication code covers the data.
    val crc = if aes.exists(_.version != 1) then None else Some(entry.getCrc)
    new VerifiedStream(unpacked, plain, entry.getSize, crc)

  /** The decrypted, still packed data, or nothing if the password is certainly wrong. */
  private def decrypt(password: Array[Byte]): Option[InputStream] =
    val in = new BufferedInputStream(raw(), BufferSize)
    try
      val result = aes match
        case Some(field) => AesStream.open(in, entry.getCompressedSize, field, password)
        case None        => ZipCryptoStream.open(in, password, checkBytes)
      if result.isEmpty then in.close()
      result
    catch
      case t: Throwable =>
        in.close()
        throw t

private[archive] object ZipDecryption:
  private val BufferSize = 64 * 1024

  private def readable(method: Int): Boolean =
    Seq(ZipMethod.STORED, ZipMethod.DEFLATED, ZipMethod.ENHANCED_DEFLATED, ZipMethod.BZIP2).exists(_.getCode == method)

  def methodName(code: Int): String = Option(ZipMethod.getMethodByCode(code)).fold(code.toString)(_.toString)

  /** The bytes a password can stand for. The format does not define the encoding: current tools use
    * UTF-8, older ones the code page of the system.
    */
  def encodings(password: String): Seq[Array[Byte]] =
    val charsets = StandardCharsets.UTF_8 +: Seq("windows-1252", "IBM850", "IBM437").filter(Charset.isSupported).map(Charset.forName)
    charsets.filter(_.newEncoder().canEncode(password)).map(password.getBytes(_).toSeq).distinct.map(_.toArray)

  private def readFully(in: InputStream, length: Int): Array[Byte] =
    val bytes = in.readNBytes(length)
    if bytes.length < length then throw new EOFException("encrypted entry is cut off")
    bytes

  /** The extra field 0x9901 of an entry that is encrypted with AES. */
  private final case class AesField(version: Int, keyLength: Int, method: Int):
    def saltLength: Int = keyLength / 2

  private object AesField:
    private val Id = new ZipShort(0x9901)

    def of(entry: ZipArchiveEntry): Option[AesField] =
      Option(entry.getExtraField(Id)).map(_.getCentralDirectoryData).filter(_.length >= 7).flatMap { data =>
        def short(at: Int) = (data(at) & 0xff) | (data(at + 1) & 0xff) << 8
        val strength       = data(4).toInt
        Option.when(strength >= 1 && strength <= 3)(AesField(short(0), 8 + 8 * strength, short(5)))
      }

  /** Checks size, checksum and, by reading `source` to its end, the authentication code. */
  private final class VerifiedStream(in: InputStream, source: InputStream, size: Long, crc: Option[Long]) extends InputStream:
    private val checksum = new CRC32
    private var count    = 0L
    private var ended    = false

    override def read(): Int =
      val one = new Array[Byte](1)
      if read(one, 0, 1) < 0 then -1 else one(0) & 0xff

    override def read(b: Array[Byte], off: Int, len: Int): Int =
      if len == 0 then 0
      else if ended then -1
      else
        val n = in.read(b, off, len)
        if n > 0 then
          checksum.update(b, off, n)
          count += n
        else if n < 0 then
          source.transferTo(java.io.OutputStream.nullOutputStream())
          if size >= 0 && count != size || crc.exists(_ != checksum.getValue) then throw new IOException("checksum error in encrypted entry")
          ended = true
        n

    override def close(): Unit =
      try in.close()
      finally source.close()

  private object ZipCryptoStream:
    private val HeaderLength = 12

    private val table: Array[Int] = Array.tabulate(256) { n =>
      (0 until 8).foldLeft(n)((c, _) => if (c & 1) != 0 then (c >>> 1) ^ 0xedb88320 else c >>> 1)
    }

    def open(in: InputStream, password: Array[Byte], checkBytes: Set[Int]): Option[InputStream] =
      val stream = new ZipCryptoStream(in, password, table)
      val header = readFully(stream, HeaderLength)
      Option.when(checkBytes.contains(header.last & 0xff))(stream)

  private final class ZipCryptoStream(in: InputStream, password: Array[Byte], table: Array[Int]) extends InputStream:
    private var key0 = 0x12345678
    private var key1 = 0x23456789
    private var key2 = 0x34567890
    password.foreach(update)

    private def update(b: Byte): Unit =
      key0 = (key0 >>> 8) ^ table((key0 ^ b) & 0xff)
      key1 = (key1 + (key0 & 0xff)) * 134775813 + 1
      key2 = (key2 >>> 8) ^ table((key2 ^ (key1 >>> 24)) & 0xff)

    private def plain(b: Byte): Byte =
      val t      = (key2 | 2) & 0xffff
      val result = (b ^ ((t * (t ^ 1)) >>> 8)).toByte
      update(result)
      result

    override def read(): Int =
      val b = in.read()
      if b < 0 then b else plain(b.toByte) & 0xff

    override def read(b: Array[Byte], off: Int, len: Int): Int =
      val n = in.read(b, off, len)
      var i = off
      while i < off + n do
        b(i) = plain(b(i))
        i += 1
      n

    override def close(): Unit = in.close()

  private object AesStream:
    private val Iterations     = 1000
    private val VerifierLength = 2
    val MacLength              = 10

    def open(in: InputStream, packedSize: Long, field: AesField, password: Array[Byte]): Option[InputStream] =
      val salt     = readFully(in, field.saltLength)
      val verifier = readFully(in, VerifierLength)
      val length   = packedSize - field.saltLength - VerifierLength - MacLength
      if length < 0 then throw new EOFException("encrypted entry is cut off")
      val keys = derive(password, salt, 2 * field.keyLength + VerifierLength)
      Option.when(MessageDigest.isEqual(verifier, keys.takeRight(VerifierLength))) {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keys, 0, field.keyLength, "AES"))
        new AesStream(in, length, cipher, hmac(keys.slice(field.keyLength, 2 * field.keyLength)))
      }

    private def hmac(key: Array[Byte]): Mac =
      val mac = Mac.getInstance("HmacSHA1")
      // An empty key is not allowed; zeros are the same to HMAC.
      mac.init(new SecretKeySpec(if key.isEmpty then new Array[Byte](1) else key, "HmacSHA1"))
      mac

    /** PBKDF2 with HMAC-SHA1. The one of the JDK takes characters and always encodes them as UTF-8. */
    private def derive(password: Array[Byte], salt: Array[Byte], length: Int): Array[Byte] =
      val mac = hmac(password)
      Iterator.from(1).map { block =>
        mac.update(salt)
        var u      = mac.doFinal(Array[Byte](0, 0, 0, block.toByte))
        val result = u.clone()
        var round  = 1
        while round < Iterations do
          u = mac.doFinal(u)
          var i = 0
          while i < result.length do
            result(i) = (result(i) ^ u(i)).toByte
            i += 1
          round += 1
        result
      }.take((length + mac.getMacLength - 1) / mac.getMacLength).flatten.take(length).toArray

  /** AES in counter mode with a little-endian counter that starts at 1, which the JDK does not offer. */
  private final class AesStream(in: InputStream, length: Long, cipher: Cipher, mac: Mac) extends InputStream:
    private val counters  = new Array[Byte](4096)
    private val key       = new Array[Byte](4096)
    private var used      = key.length
    private var counter   = 0L
    private var remaining = length
    private var verified  = false

    private def nextKey(): Unit =
      var block = 0
      while block < counters.length do
        counter += 1
        var i = 0
        while i < 8 do
          counters(block + i) = (counter >>> (8 * i)).toByte
          i += 1
        block += 16
      cipher.update(counters, 0, counters.length, key, 0)
      used = 0

    override def read(): Int =
      val one = new Array[Byte](1)
      if read(one, 0, 1) < 0 then -1 else one(0) & 0xff

    override def read(b: Array[Byte], off: Int, len: Int): Int =
      if len == 0 then 0
      else if remaining == 0 then
        if !verified then
          if !MessageDigest.isEqual(readFully(in, AesStream.MacLength), mac.doFinal().take(AesStream.MacLength)) then
            throw new IOException("authentication code of encrypted entry is wrong")
          verified = true
        -1
      else
        val n = in.read(b, off, math.min(len.toLong, remaining).toInt)
        if n < 0 then throw new EOFException("encrypted entry is cut off")
        mac.update(b, off, n)
        remaining -= n
        var i = off
        while i < off + n do
          if used == key.length then nextKey()
          b(i) = (b(i) ^ key(used)).toByte
          used += 1
          i += 1
        n

    override def close(): Unit = in.close()
