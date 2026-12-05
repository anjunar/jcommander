package com.anjunar.jcommander.state

import scala.collection.immutable.VectorMap

/** Minimal, dependency-free RFC 8259 JSON AST parser and pretty-printer with deterministic key
  * order (`VectorMap`) used by the reflection-driven transitional `StateCodec` and JSON migrations
  * (§9.2, §9.3).
  */
enum JsonValue:
  case JNull
  case JBool(value: Boolean)
  case JNum(raw: String)
  case JStr(value: String)
  case JArr(items: Vector[JsonValue])
  case JObj(fields: VectorMap[String, JsonValue])

  def asInt: Option[Int]       = this match { case JNum(r) => r.toIntOption.orElse(r.toDoubleOption.map(_.toInt)); case _ => None }
  def asLong: Option[Long]     = this match { case JNum(r) => r.toLongOption.orElse(r.toDoubleOption.map(_.toLong)); case _ => None }
  def asDouble: Option[Double] = this match { case JNum(r) => r.toDoubleOption; case _ => None }
  def asBoolean: Option[Boolean] = this match { case JBool(b) => Some(b); case _ => None }
  def asString: Option[String]   = this match { case JStr(s) => Some(s); case _ => None }

object JsonAst:

  final class JsonParseException(message: String, val offset: Int)
      extends RuntimeException(s"$message (at offset $offset)")

  def parse(input: String): Either[JsonParseException, JsonValue] =
    try
      val p = new Parser(input)
      p.skipWs()
      val v = p.parseValue()
      p.skipWs()
      if !p.eof then throw JsonParseException(s"Unexpected trailing character '${p.peek}'", p.pos)
      Right(v)
    catch case e: JsonParseException => Left(e)

  def render(value: JsonValue, indentSpaces: Int = 2): String =
    val sb = new java.lang.StringBuilder(512)
    writeValue(sb, value, 0, indentSpaces)
    sb.append('\n')
    sb.toString

  private def writeIndent(sb: java.lang.StringBuilder, depth: Int, indentSpaces: Int): Unit =
    var i = 0
    val n = depth * indentSpaces
    while i < n do
      sb.append(' ')
      i += 1

  private def writeEscapedString(sb: java.lang.StringBuilder, s: String): Unit =
    sb.append('"')
    var i = 0
    while i < s.length do
      s.charAt(i) match
        case '"'  => sb.append("\\\"")
        case '\\' => sb.append("\\\\")
        case '\b' => sb.append("\\b")
        case '\f' => sb.append("\\f")
        case '\n' => sb.append("\\n")
        case '\r' => sb.append("\\r")
        case '\t' => sb.append("\\t")
        case c if c < 0x20 =>
          sb.append(f"\\u${c.toInt}%04x")
        case c =>
          sb.append(c)
      i += 1
    sb.append('"')

  private def isCompactScalarOnly(v: JsonValue): Boolean = v match
    case JsonValue.JNull | JsonValue.JBool(_) | JsonValue.JNum(_) | JsonValue.JStr(_) => true
    case _                                                                            => false

  private def writeValue(
      sb: java.lang.StringBuilder,
      value: JsonValue,
      depth: Int,
      indentSpaces: Int
  ): Unit = value match
    case JsonValue.JNull    => sb.append("null")
    case JsonValue.JBool(b) => sb.append(if b then "true" else "false")
    case JsonValue.JNum(n)  => sb.append(n)
    case JsonValue.JStr(s)  => writeEscapedString(sb, s)
    case JsonValue.JArr(items) =>
      if items.isEmpty then sb.append("[]")
      else if items.forall(isCompactScalarOnly) && items.length <= 6 then
        sb.append("[ ")
        var i = 0
        while i < items.length do
          if i > 0 then sb.append(", ")
          writeValue(sb, items(i), depth + 1, indentSpaces)
          i += 1
        sb.append(" ]")
      else
        sb.append("[\n")
        var i = 0
        while i < items.length do
          if i > 0 then sb.append(",\n")
          writeIndent(sb, depth + 1, indentSpaces)
          writeValue(sb, items(i), depth + 1, indentSpaces)
          i += 1
        sb.append('\n')
        writeIndent(sb, depth, indentSpaces)
        sb.append(']')
    case JsonValue.JObj(fields) =>
      if fields.isEmpty then sb.append("{}")
      else
        sb.append("{\n")
        val iter  = fields.iterator
        var first = true
        while iter.hasNext do
          val (k, v) = iter.next()
          if !first then sb.append(",\n")
          first = false
          writeIndent(sb, depth + 1, indentSpaces)
          writeEscapedString(sb, k)
          sb.append(": ")
          writeValue(sb, v, depth + 1, indentSpaces)
        sb.append('\n')
        writeIndent(sb, depth, indentSpaces)
        sb.append('}')

  private final class Parser(s: String):
    var pos: Int = 0
    val len: Int = s.length

    def eof: Boolean = pos >= len
    def peek: Char   = s.charAt(pos)

    def skipWs(): Unit =
      while pos < len && {
          val c = s.charAt(pos)
          c == ' ' || c == '\t' || c == '\r' || c == '\n'
        }
      do pos += 1

    def parseValue(): JsonValue =
      skipWs()
      if eof then throw JsonParseException("Unexpected end of JSON input", pos)
      peek match
        case '{'                               => parseObject()
        case '['                               => parseArray()
        case '"'                               => JsonValue.JStr(parseString())
        case 't'                               => expectLiteral("true", JsonValue.JBool(true))
        case 'f'                               => expectLiteral("false", JsonValue.JBool(false))
        case 'n'                               => expectLiteral("null", JsonValue.JNull)
        case c if c == '-' || (c >= '0' && c <= '9') => parseNumber()
        case c => throw JsonParseException(s"Unexpected character '$c'", pos)

    private def expectLiteral[A](lit: String, result: A): A =
      if s.regionMatches(pos, lit, 0, lit.length) then
        pos += lit.length
        result
      else throw JsonParseException(s"Expected '$lit'", pos)

    private def parseNumber(): JsonValue =
      val start = pos
      if !eof && peek == '-' then pos += 1
      if eof || !peek.isDigit then throw JsonParseException("Invalid number", pos)
      if peek == '0' then pos += 1
      else while !eof && peek.isDigit do pos += 1
      if !eof && peek == '.' then
        pos += 1
        if eof || !peek.isDigit then throw JsonParseException("Invalid fraction in number", pos)
        while !eof && peek.isDigit do pos += 1
      if !eof && (peek == 'e' || peek == 'E') then
        pos += 1
        if !eof && (peek == '+' || peek == '-') then pos += 1
        if eof || !peek.isDigit then throw JsonParseException("Invalid exponent in number", pos)
        while !eof && peek.isDigit do pos += 1
      JsonValue.JNum(s.substring(start, pos))

    def parseString(): String =
      if eof || peek != '"' then throw JsonParseException("Expected '\"'", pos)
      pos += 1
      val sb = new java.lang.StringBuilder()
      while !eof do
        val c = s.charAt(pos)
        pos += 1
        if c == '"' then return sb.toString
        if c == '\\' then
          if eof then throw JsonParseException("Unterminated escape sequence", pos)
          val esc = s.charAt(pos)
          pos += 1
          esc match
            case '"'  => sb.append('"')
            case '\\' => sb.append('\\')
            case '/'  => sb.append('/')
            case 'b'  => sb.append('\b')
            case 'f'  => sb.append('\f')
            case 'n'  => sb.append('\n')
            case 'r'  => sb.append('\r')
            case 't'  => sb.append('\t')
            case 'u'  =>
              if pos + 4 > len then throw JsonParseException("Invalid unicode escape", pos)
              val hex = s.substring(pos, pos + 4)
              val code =
                try Integer.parseInt(hex, 16)
                catch case _: NumberFormatException => throw JsonParseException(s"Invalid hex '$hex'", pos)
              sb.append(code.toChar)
              pos += 4
            case other => throw JsonParseException(s"Invalid escape '\\$other'", pos - 1)
        else if c < 0x20 then
          throw JsonParseException("Unescaped control character in string", pos - 1)
        else sb.append(c)
      throw JsonParseException("Unterminated string literal", pos)

    private def parseArray(): JsonValue =
      pos += 1
      skipWs()
      if !eof && peek == ']' then
        pos += 1
        JsonValue.JArr(Vector.empty)
      else
        val items = Vector.newBuilder[JsonValue]
        var more  = true
        while more do
          items += parseValue()
          skipWs()
          if eof then throw JsonParseException("Unterminated array", pos)
          peek match
            case ',' =>
              pos += 1
              skipWs()
            case ']' =>
              pos += 1
              more = false
            case c =>
              throw JsonParseException(s"Expected ',' or ']', got '$c'", pos)
        JsonValue.JArr(items.result())

    private def parseObject(): JsonValue =
      pos += 1
      skipWs()
      if !eof && peek == '}' then
        pos += 1
        JsonValue.JObj(VectorMap.empty)
      else
        var map  = VectorMap.empty[String, JsonValue]
        var more = true
        while more do
          skipWs()
          val key = parseString()
          skipWs()
          if eof || peek != ':' then throw JsonParseException("Expected ':' after object key", pos)
          pos += 1
          val value = parseValue()
          map = map.updated(key, value)
          skipWs()
          if eof then throw JsonParseException("Unterminated object", pos)
          peek match
            case ',' =>
              pos += 1
              skipWs()
            case '}' =>
              pos += 1
              more = false
            case c =>
              throw JsonParseException(s"Expected ',' or '}', got '$c'", pos)
        JsonValue.JObj(map)
