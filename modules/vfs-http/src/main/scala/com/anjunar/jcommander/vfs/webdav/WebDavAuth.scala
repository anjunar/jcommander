package com.anjunar.jcommander.vfs.webdav

import java.nio.charset.StandardCharsets.UTF_8
import java.security.{MessageDigest, SecureRandom}
import java.util.{Base64, HexFormat, Locale}

/** One challenge of a `WWW-Authenticate` header: the scheme (lower case) and its parameters (keys in lower case). */
private[webdav] final case class Challenge(scheme: String, params: Map[String, String]):
  def param(name: String): Option[String] = params.get(name)

private[webdav] object Challenge:
  /** All challenges of the given header values; several may share one value, separated by commas (RFC 9110 §11.6.1). */
  def parseAll(values: Seq[String]): Vector[Challenge] = values.toVector.flatMap(parse)

  def parse(value: String): Vector[Challenge] =
    val out    = Vector.newBuilder[Challenge]
    var scheme = Option.empty[String]
    var params = Map.empty[String, String]
    var i      = 0
    val n      = value.length

    def skipSpaces(): Unit = while i < n && (value.charAt(i) == ' ' || value.charAt(i) == '\t') do i += 1
    def token(): String =
      val start = i
      while i < n && !" \t,=\"".contains(value.charAt(i)) do i += 1
      value.substring(start, i)
    def quoted(): String =
      val b = new java.lang.StringBuilder
      i += 1 // opening quote
      while i < n && value.charAt(i) != '"' do
        if value.charAt(i) == '\\' && i + 1 < n then i += 1
        b.append(value.charAt(i))
        i += 1
      i += 1 // closing quote
      b.toString
    def finish(): Unit = scheme.foreach(s => out += Challenge(s, params))

    while i < n do
      skipSpaces()
      while i < n && value.charAt(i) == ',' do
        i += 1
        skipSpaces()
      if i < n then
        val word = token()
        skipSpaces()
        if i < n && value.charAt(i) == '=' && word.nonEmpty then
          i += 1
          skipSpaces()
          val v = if i < n && value.charAt(i) == '"' then quoted() else token()
          // A token68 (`Negotiate abc==`) ends in "=": it belongs to no parameter.
          if scheme.isDefined then params += word.toLowerCase(Locale.ROOT) -> v
        else if word.nonEmpty then
          finish()
          scheme = Some(word.toLowerCase(Locale.ROOT))
          params = Map.empty
        else i += 1
    finish()
    out.result()

/** How requests sign in: Basic, or Digest (RFC 7616: MD5, SHA-256, their `-sess` forms, `qop=auth`). */
private[webdav] sealed trait WebDavAuth:
  /** The `Authorization` value for `method` on `requestTarget` (path and query). */
  def header(method: String, requestTarget: String): String

private[webdav] object WebDavAuth:
  /** The scheme to use for the server's challenges, strongest known first; `None` when none is supported. */
  def choose(challenges: Seq[Challenge], user: String, password: Array[Char]): Option[WebDavAuth] =
    challenges.find(c => c.scheme == "digest" && Digest.supports(c)).map(c => new Digest(c, user, password))
      .orElse(challenges.find(_.scheme == "basic").map(_ => new Basic(user, password)))

  final class Basic(user: String, password: Array[Char]) extends WebDavAuth:
    private val value = "Basic " + Base64.getEncoder.encodeToString(s"$user:${String(password)}".getBytes(UTF_8))
    override def header(method: String, requestTarget: String): String = value

  /** Keeps its own copy of the password: the sign-in clears the one it was given. */
  final class Digest(initial: Challenge, user: String, secret: Array[Char]) extends WebDavAuth:
    private val password  = secret.clone()
    private var challenge = initial
    private var count     = 0

    /** Test hook: the client nonce of the next requests. */
    private[webdav] var cnonces: () => String = () => Digest.cnonce()

    /** A fresh nonce from a `stale=true` challenge: the password is still right. */
    def renew(next: Challenge): Unit = synchronized {
      challenge = next
      count = 0
    }

    private def algorithm: String = challenge.param("algorithm").getOrElse("MD5").toUpperCase(Locale.ROOT)

    private def hash(text: String): String =
      val name = if algorithm.startsWith("SHA-256") then "SHA-256" else "MD5"
      HexFormat.of().formatHex(MessageDigest.getInstance(name).digest(text.getBytes(UTF_8)))

    override def header(method: String, requestTarget: String): String = synchronized {
      count += 1
      val realm  = challenge.param("realm").getOrElse("")
      val nonce  = challenge.param("nonce").getOrElse("")
      val qop    = challenge.param("qop").map(_.split(',').map(_.trim.toLowerCase(Locale.ROOT)).toSeq)
      val auth   = qop.exists(_.contains("auth"))
      val nc     = f"$count%08x"
      val cnonce = cnonces()
      val a1 =
        val base = hash(s"$user:$realm:${String(password)}")
        if algorithm.endsWith("-SESS") then hash(s"$base:$nonce:$cnonce") else base
      val a2       = hash(s"$method:$requestTarget")
      val response = if auth then hash(s"$a1:$nonce:$nc:$cnonce:auth:$a2") else hash(s"$a1:$nonce:$a2")
      val parts = Vector(
        s"""username="${Digest.escape(user)}"""",
        s"""realm="${Digest.escape(realm)}"""",
        s"""nonce="${Digest.escape(nonce)}"""",
        s"""uri="${Digest.escape(requestTarget)}"""",
        s"""response="$response"""",
        s"algorithm=${challenge.param("algorithm").getOrElse("MD5")}"
      ) ++ (if auth then Vector("qop=auth", s"nc=$nc", s"""cnonce="$cnonce"""") else Vector.empty) ++
        challenge.param("opaque").map(o => s"""opaque="${Digest.escape(o)}"""").toVector
      "Digest " + parts.mkString(", ")
    }

  object Digest:
    private val random = new SecureRandom()

    def supports(challenge: Challenge): Boolean =
      val algorithm = challenge.param("algorithm").getOrElse("MD5").toUpperCase(Locale.ROOT)
      val qopOk     = challenge.param("qop").forall(_.split(',').map(_.trim.toLowerCase(Locale.ROOT)).contains("auth"))
      Set("MD5", "MD5-SESS", "SHA-256", "SHA-256-SESS").contains(algorithm) && qopOk && challenge.param("nonce").isDefined

    def cnonce(): String =
      val bytes = new Array[Byte](12)
      random.nextBytes(bytes)
      HexFormat.of().formatHex(bytes)

    def escape(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"")
