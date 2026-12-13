import sbt.*
import java.nio.{ByteBuffer, ByteOrder}

/** A Windows resource file (`.res`) with the application icon, which the linker puts into the native image's
  * executable (§13): Explorer, the taskbar and pinned shortcuts show it. Written directly from the `.ico`, without the
  * SDK's resource compiler: every image of the icon becomes an `RT_ICON`, the group that lists them `RT_GROUP_ICON` 1.
  */
object WindowsResources {
  private val RtIcon      = 3
  private val RtGroupIcon = 14

  def iconResource(ico: File, res: File): File = {
    val bytes = IO.readBytes(ico)
    val in    = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    if (in.getShort(0) != 0 || in.getShort(2) != 1) sys.error(s"$ico is no icon file")
    val count = in.getShort(4) & 0xffff
    // ICONDIRENTRY: width, height, colours, reserved (bytes), planes, bit count (words), size, offset (dwords).
    val entries = (0 until count).map { i =>
      val at     = 6 + 16 * i
      val header = bytes.slice(at, at + 12)
      val size   = in.getInt(at + 8)
      val offset = in.getInt(at + 12)
      (header, bytes.slice(offset, offset + size))
    }
    val group = ByteBuffer.allocate(6 + 14 * count).order(ByteOrder.LITTLE_ENDIAN)
    group.putShort(0.toShort).putShort(1.toShort).putShort(count.toShort)
    entries.zipWithIndex.foreach { case ((header, _), i) =>
      group.put(header) // the first 12 bytes of the directory entry, then the resource id instead of the offset
      group.putShort((i + 1).toShort)
    }
    val out = new java.io.ByteArrayOutputStream
    out.write(entry(0, 0, Array.emptyByteArray, 0)) // the empty first entry of every .res file
    entries.zipWithIndex.foreach { case ((_, image), i) => out.write(entry(RtIcon, i + 1, image, 0x1010)) }
    out.write(entry(RtGroupIcon, 1, group.array, 0x1030))
    IO.createDirectory(res.getParentFile)
    IO.write(res, out.toByteArray)
    res
  }

  /** One resource: a 32-byte header with numeric type and name, then the data, padded to four bytes. */
  private def entry(kind: Int, id: Int, data: Array[Byte], flags: Int): Array[Byte] = {
    val padded = (data.length + 3) & ~3
    val b      = ByteBuffer.allocate(32 + padded).order(ByteOrder.LITTLE_ENDIAN)
    b.putInt(data.length).putInt(32)
    b.putShort(0xffff.toShort).putShort(kind.toShort)
    b.putShort(0xffff.toShort).putShort(id.toShort)
    b.putInt(0) // data version
    b.putShort(flags.toShort).putShort((if (kind == 0) 0 else 0x0409).toShort) // memory flags, language
    b.putInt(0).putInt(0) // version, characteristics
    b.put(data)
    b.array
  }
}
