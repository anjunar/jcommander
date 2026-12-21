package com.anjunar.jcommander.platform.linux

import java.io.{ByteArrayOutputStream, EOFException, IOException}
import java.net.{StandardProtocolFamily, UnixDomainSocketAddress}
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets.{US_ASCII, UTF_8}
import java.nio.file.{Files, Path}
import java.util.concurrent.{CompletableFuture, ConcurrentHashMap, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.util.control.NonFatal

/** A long-lived connection to the D-Bus session bus, spoken directly over its Unix socket.
  *
  * Plasma's task manager ties a launcher entry (progress on the task bar button) to the connection
  * that sent it, and drops it as soon as that connection is gone; a `gdbus emit` per update made
  * the bar flash at most. Desktop notifications likewise belong to their sender. Only what
  * JCommander sends is implemented: method calls and signals with the D-Bus types below, and the
  * replies to its own calls. Incoming signals and calls are read and dropped.
  */
final class SessionBus private (channel: SocketChannel) extends AutoCloseable:
  private val serials = new AtomicInteger(0)
  private val pending = new ConcurrentHashMap[Integer, CompletableFuture[SessionBus.Reply]]()
  @volatile private var open = true

  private val reader = Thread.ofPlatform().daemon(true).name("jcommander-dbus").start(() => readLoop())

  /** The name the bus gave this connection (`:1.42`). */
  val uniqueName: String =
    call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "Hello")
      .get(5, TimeUnit.SECONDS)
      .body
      .headOption
      .collect { case name: String => name }
      .getOrElse(throw new IOException("The session bus sent no name"))

  def isOpen: Boolean = open && channel.isOpen

  /** Sends a signal; `values` are written after `signature`. */
  def signal(path: String, interface: String, member: String, signature: String, values: Any*): Unit =
    send(SessionBus.Signal, None, path, interface, member, signature, values, expectReply = false)

  /** Calls a method and completes with its reply, or exceptionally with the error the bus returned. */
  def call(
      destination: String,
      path: String,
      interface: String,
      member: String,
      signature: String = "",
      values: Seq[Any] = Nil
  ): CompletableFuture[SessionBus.Reply] =
    val result = new CompletableFuture[SessionBus.Reply]()
    val serial = send(SessionBus.MethodCall, Some(destination), path, interface, member, signature, values, expectReply = true, Some(result))
    result.whenComplete((_, _) => pending.remove(serial))
    result

  override def close(): Unit =
    open = false
    try channel.close()
    catch case NonFatal(_) => ()
    pending.values.forEach(_.completeExceptionally(new IOException("The session bus connection is closed")))
    pending.clear()

  private def send(
      kind: Int,
      destination: Option[String],
      path: String,
      interface: String,
      member: String,
      signature: String,
      values: Seq[Any],
      expectReply: Boolean,
      reply: Option[CompletableFuture[SessionBus.Reply]] = None
  ): Int =
    val serial = serials.incrementAndGet()
    reply.foreach(future => pending.put(serial, future))
    val bytes = SessionBus.message(kind, serial, destination, path, interface, member, signature, values, expectReply)
    try
      channel.synchronized {
        val buffer = ByteBuffer.wrap(bytes)
        while buffer.hasRemaining do channel.write(buffer)
      }
    catch
      case error: IOException =>
        close()
        throw error
    serial

  private def readLoop(): Unit =
    try
      while open do
        val fixed = SessionBus.readFully(channel, 16)
        val order = if fixed.get(0) == 'B'.toByte then ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        fixed.order(order)
        val kind       = fixed.get(1) & 0xff
        val bodyLength = fixed.getInt(4)
        val fieldsLength = fixed.getInt(12)
        val rest = SessionBus.readFully(channel, SessionBus.padded(fieldsLength, 8) + bodyLength)
        rest.order(order)
        val whole = ByteBuffer.allocate(16 + rest.capacity()).order(order)
        whole.put(fixed.rewind()).put(rest.rewind()).flip()
        if kind == SessionBus.MethodReturn || kind == SessionBus.Error then
          val message = SessionBus.Unmarshaller(whole).message()
          message.replySerial.flatMap(serial => Option(pending.remove(Integer.valueOf(serial)))).foreach { future =>
            if kind == SessionBus.MethodReturn then future.complete(SessionBus.Reply(message.body))
            else future.completeExceptionally(new IOException(s"${message.errorName.getOrElse("D-Bus error")}: ${message.body.headOption.getOrElse("")}"))
          }
    catch case NonFatal(_) => ()
    finally close()

object SessionBus:
  private[linux] val MethodCall   = 1
  private[linux] val MethodReturn = 2
  private[linux] val Error        = 3
  private[linux] val Signal       = 4

  final case class Reply(body: Seq[Any])

  /** A D-Bus object path, written with type `o`. */
  final case class ObjectPath(value: String)

  /** A value of a variant (`v`) with its own signature. */
  final case class Variant(signature: String, value: Any)

  /** Connects to the session bus of `DBUS_SESSION_BUS_ADDRESS`, or `None` when there is none to reach. */
  def connect(): Option[SessionBus] =
    connect(sys.env.get("DBUS_SESSION_BUS_ADDRESS"), sys.env.get("XDG_RUNTIME_DIR"))

  /** Connects to the bus of a D-Bus address (`unix:path=…`). */
  def connect(address: Option[String], runtimeDir: Option[String]): Option[SessionBus] =
    socketPath(address, runtimeDir).flatMap { path =>
      try
        val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
        try
          channel.connect(UnixDomainSocketAddress.of(path))
          authenticate(channel, uid)
          Some(new SessionBus(channel))
        catch
          case NonFatal(_) =>
            channel.close()
            None
      catch case NonFatal(_) => None
    }

  /** The socket of the first `unix:path=` address; an abstract socket cannot be opened from Java, then
    * the bus of the user session in `$XDG_RUNTIME_DIR/bus` is tried.
    */
  def socketPath(address: Option[String], runtimeDir: Option[String]): Option[Path] =
    val listed = address.toSeq.flatMap(_.split(';')).flatMap { entry =>
      entry.split(":", 2) match
        case Array("unix", parameters) =>
          parameters.split(',').collectFirst { case s"path=$path" => Path.of(unescape(path)) }
        case _ => None
    }
    listed.headOption.orElse(runtimeDir.map(dir => Path.of(dir, "bus")).filter(Files.exists(_)))

  /** Undoes the `%xx` escapes of D-Bus addresses. */
  private def unescape(value: String): String =
    val out = new ByteArrayOutputStream
    var i = 0
    while i < value.length do
      if value.charAt(i) == '%' && i + 2 < value.length then
        out.write(Integer.parseInt(value.substring(i + 1, i + 3), 16))
        i += 3
      else
        out.write(value.substring(i, i + 1).getBytes(UTF_8))
        i += 1
    new String(out.toByteArray, UTF_8)

  private def uid: Option[Int] =
    try Some(Files.getAttribute(Path.of("/proc/self"), "unix:uid").asInstanceOf[Integer].intValue)
    catch case NonFatal(_) => None

  /** SASL `EXTERNAL`: the bus knows the peer's user from the socket, the client names it in hex. */
  private[linux] def authenticate(channel: SocketChannel, uid: Option[Int]): Unit =
    def write(text: String): Unit =
      val buffer = ByteBuffer.wrap(text.getBytes(US_ASCII))
      while buffer.hasRemaining do channel.write(buffer)
    def line(): String =
      val out = new StringBuilder
      val one = ByteBuffer.allocate(1)
      while !out.endsWith("\r\n") do
        one.clear()
        if channel.read(one) < 0 then throw new EOFException("The session bus closed the connection")
        out.append((one.get(0) & 0xff).toChar)
      out.dropRight(2).toString
    write("\u0000")
    uid match
      case Some(id) => write(s"AUTH EXTERNAL ${hex(id.toString)}\r\n")
      case None     => write("AUTH EXTERNAL\r\n")
    var answer = line()
    if answer.startsWith("DATA") then
      write("DATA\r\n")
      answer = line()
    if !answer.startsWith("OK") then throw new IOException(s"The session bus refused: $answer")
    write("BEGIN\r\n")

  private def hex(text: String): String = text.getBytes(US_ASCII).map(b => f"$b%02x").mkString

  private[linux] def padded(length: Int, alignment: Int): Int = (length + alignment - 1) / alignment * alignment

  private def readFully(channel: SocketChannel, length: Int): ByteBuffer =
    val buffer = ByteBuffer.allocate(length)
    while buffer.hasRemaining do
      if channel.read(buffer) < 0 then throw new EOFException("The session bus closed the connection")
    buffer.flip()
    buffer

  // --- wire format ---------------------------------------------------------------------------

  /** One message in little-endian byte order. */
  private[linux] def message(
      kind: Int,
      serial: Int,
      destination: Option[String],
      path: String,
      interface: String,
      member: String,
      signature: String,
      values: Seq[Any],
      expectReply: Boolean
  ): Array[Byte] =
    val body = Marshaller()
    body.values(signature, values)
    val fields = Seq.newBuilder[(Int, Variant)]
    fields += 1 -> Variant("o", ObjectPath(path))
    fields += 2 -> Variant("s", interface)
    fields += 3 -> Variant("s", member)
    destination.foreach(name => fields += 6 -> Variant("s", name))
    if signature.nonEmpty then fields += 8 -> Variant("g", signature)
    val header = Marshaller()
    header.byte('l'.toByte)
    header.byte(kind.toByte)
    header.byte((if expectReply then 0 else 1).toByte) // NO_REPLY_EXPECTED
    header.byte(1)
    header.uint32(body.size)
    header.uint32(serial)
    header.value("a(yv)", fields.result().map((code, variant) => Seq(code.toByte, variant)))
    header.align(8)
    header.bytes ++ body.bytes

  /** Writes D-Bus values; offsets count from the start of the message, so header and body each start
    * at an 8-byte boundary.
    */
  private[linux] final class Marshaller:
    private val out = new ByteArrayOutputStream
    private def le(value: Long, size: Int): Unit =
      var i = 0
      while i < size do
        out.write(((value >>> (8 * i)) & 0xff).toInt)
        i += 1

    def size: Int = out.size
    def bytes: Array[Byte] = out.toByteArray

    def align(alignment: Int): Unit =
      while out.size % alignment != 0 do out.write(0)

    def byte(value: Byte): Unit = out.write(value & 0xff)

    def uint32(value: Int): Unit =
      align(4)
      le(value.toLong & 0xffffffffL, 4)

    private def string(value: String): Unit =
      val data = value.getBytes(UTF_8)
      uint32(data.length)
      out.write(data)
      out.write(0)

    private def signatureValue(value: String): Unit =
      val data = value.getBytes(US_ASCII)
      out.write(data.length)
      out.write(data)
      out.write(0)

    def values(signature: String, values: Seq[Any]): Unit =
      val types = SessionBus.split(signature)
      require(types.size == values.size, s"Signature $signature does not match ${values.size} values")
      types.zip(values).foreach((tpe, value) => this.value(tpe, value))

    def value(tpe: String, value: Any): Unit = tpe.head match
      case 'y' => byte(value.asInstanceOf[Byte])
      case 'b' => uint32(if value.asInstanceOf[Boolean] then 1 else 0)
      case 'i' => uint32(value.asInstanceOf[Int])
      case 'u' => uint32(value.asInstanceOf[Int])
      case 'x' | 't' =>
        align(8)
        le(value.asInstanceOf[Long], 8)
      case 'd' =>
        align(8)
        le(java.lang.Double.doubleToRawLongBits(value.asInstanceOf[Double]), 8)
      case 's' => string(value.asInstanceOf[String])
      case 'o' =>
        string(value match
          case ObjectPath(path) => path
          case other            => other.toString
        )
      case 'g' => signatureValue(value.asInstanceOf[String])
      case 'v' =>
        val variant = value.asInstanceOf[Variant]
        signatureValue(variant.signature)
        this.value(variant.signature, variant.value)
      case 'a' =>
        val element = tpe.substring(1)
        val items: Seq[Any] = value match
          case map: Map[?, ?] => map.toSeq.map((k, v) => Seq(k, v))
          case seq: Seq[?]    => seq
          case other          => throw new IllegalArgumentException(s"No array: $other")
        uint32(0)
        val lengthAt = out.size - 4
        align(SessionBus.alignment(element))
        val start = out.size
        items.foreach(item => this.value(element, item))
        val length = out.size - start
        val all = out.toByteArray
        all(lengthAt) = (length & 0xff).toByte
        all(lengthAt + 1) = ((length >>> 8) & 0xff).toByte
        all(lengthAt + 2) = ((length >>> 16) & 0xff).toByte
        all(lengthAt + 3) = ((length >>> 24) & 0xff).toByte
        out.reset()
        out.write(all)
      case '(' | '{' =>
        align(8)
        val members = SessionBus.split(tpe.substring(1, tpe.length - 1))
        val parts = value.asInstanceOf[Seq[Any]]
        members.zip(parts).foreach((member, part) => this.value(member, part))
      case other => throw new IllegalArgumentException(s"Unsupported D-Bus type $other")

  /** Reads the header fields and body of one message (the replies JCommander waits for). */
  private[linux] final class Unmarshaller(buffer: ByteBuffer):
    final case class Message(replySerial: Option[Int], errorName: Option[String], body: Seq[Any])

    private def align(alignment: Int): Unit =
      buffer.position(padded(buffer.position(), alignment))

    private def readValue(tpe: String): Any = tpe.head match
      case 'y' => buffer.get()
      case 'b' => align(4); buffer.getInt() != 0
      case 'n' | 'q' => align(2); buffer.getShort()
      case 'i' | 'u' | 'h' => align(4); buffer.getInt()
      case 'x' | 't' => align(8); buffer.getLong()
      case 'd' => align(8); buffer.getDouble()
      case 's' | 'o' =>
        align(4)
        val length = buffer.getInt()
        val data = new Array[Byte](length)
        buffer.get(data)
        buffer.get()
        new String(data, UTF_8)
      case 'g' =>
        val length = buffer.get() & 0xff
        val data = new Array[Byte](length)
        buffer.get(data)
        buffer.get()
        new String(data, US_ASCII)
      case 'v' =>
        val signature = readValue("g").asInstanceOf[String]
        Variant(signature, readValue(signature))
      case 'a' =>
        align(4)
        val length = buffer.getInt()
        val element = tpe.substring(1)
        align(alignment(element))
        val end = buffer.position() + length
        val items = Seq.newBuilder[Any]
        while buffer.position() < end do items += readValue(element)
        items.result()
      case '(' | '{' =>
        align(8)
        split(tpe.substring(1, tpe.length - 1)).map(readValue)
      case other => throw new IllegalArgumentException(s"Unsupported D-Bus type $other")

    def message(): Message =
      buffer.position(12)
      val fields = readValue("a(yv)").asInstanceOf[Seq[Seq[Any]]]
      align(8)
      def field(code: Int): Option[Any] =
        fields.collectFirst { case Seq(c: Byte, Variant(_, value)) if c == code => value }
      val signature = field(8).map(_.toString).getOrElse("")
      val body = split(signature).map(readValue)
      Message(field(5).collect { case serial: Int => serial }, field(4).map(_.toString), body)

  /** The complete types of a signature: `sa{sv}u` is `s`, `a{sv}`, `u`. */
  private[linux] def split(signature: String): Seq[String] =
    val types = Seq.newBuilder[String]
    var i = 0
    while i < signature.length do
      val end = completeType(signature, i)
      types += signature.substring(i, end)
      i = end
    types.result()

  private def completeType(signature: String, start: Int): Int = signature.charAt(start) match
    case 'a' => completeType(signature, start + 1)
    case open @ ('(' | '{') =>
      val close = if open == '(' then ')' else '}'
      var depth = 0
      var i = start
      var done = false
      while !done do
        val c = signature.charAt(i)
        if c == '(' || c == '{' then depth += 1
        else if c == ')' || c == '}' then depth -= 1
        i += 1
        if depth == 0 then done = true
      i
    case _ => start + 1

  private[linux] def alignment(tpe: String): Int = tpe.head match
    case 'y' | 'g' | 'v' => 1
    case 'n' | 'q'       => 2
    case 'x' | 't' | 'd' | '(' | '{' => 8
    case _               => 4
