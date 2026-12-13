package com.anjunar.jcommander.vfs.s3

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.{Instant, ZoneOffset}
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

import com.anjunar.jcommander.vfs.http.HttpSupport

/** AWS Signature Version 4 for S3 (header form): what AWS, MinIO, Ceph, Wasabi, Backblaze B2 and others accept. */
object SigV4:
  val EmptyHash: String = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

  private val DateTime = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

  def amzDate(time: Instant): String = DateTime.format(time)

  def sha256Hex(bytes: Array[Byte]): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

  def sha256Hex(bytes: Array[Byte], offset: Int, length: Int): String =
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(bytes, offset, length)
    HexFormat.of().formatHex(digest.digest())

  private def hmac(key: Array[Byte], text: String): Array[Byte] =
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(key, "HmacSHA256"))
    mac.doFinal(text.getBytes(UTF_8))

  /** A path segment or query part as SigV4 wants it: everything but `A-Za-z0-9-._~` percent-encoded. */
  def encode(text: String): String = HttpSupport.encode(text)

  /** An object key in the path: like [[encode]], but `/` stays. */
  def encodePath(key: String): String = HttpSupport.encode(key, "/")

  def canonicalQuery(query: Seq[(String, String)]): String =
    query.map((k, v) => encode(k) -> encode(v)).sorted.map((k, v) => s"$k=$v").mkString("&")

  /** The `Authorization` value. `headers` are the headers to sign (with `host`, `x-amz-date` and
    * `x-amz-content-sha256`); `canonicalUri` is the encoded path as sent.
    */
  def authorization(
      method: String,
      canonicalUri: String,
      query: Seq[(String, String)],
      headers: Seq[(String, String)],
      payloadHash: String,
      accessKey: String,
      secret: Array[Char],
      region: String,
      time: Instant,
      service: String = "s3"
  ): String =
    val normalized = headers
      .map((k, v) => k.toLowerCase(java.util.Locale.ROOT) -> v.trim.replaceAll(" +", " "))
      .sortBy(_._1)
    val signedHeaders = normalized.map(_._1).mkString(";")
    val canonical = Seq(
      method,
      canonicalUri,
      canonicalQuery(query),
      normalized.map((k, v) => s"$k:$v\n").mkString,
      signedHeaders,
      payloadHash
    ).mkString("\n")
    val date  = amzDate(time)
    val day   = date.take(8)
    val scope = s"$day/$region/$service/aws4_request"
    val toSign = Seq("AWS4-HMAC-SHA256", date, scope, sha256Hex(canonical.getBytes(UTF_8))).mkString("\n")
    val key =
      val secretBytes = ("AWS4" + String(secret)).getBytes(UTF_8)
      try hmac(hmac(hmac(hmac(secretBytes, day), region), service), "aws4_request")
      finally java.util.Arrays.fill(secretBytes, 0.toByte)
    val signature = HexFormat.of().formatHex(hmac(key, toSign))
    s"AWS4-HMAC-SHA256 Credential=$accessKey/$scope, SignedHeaders=$signedHeaders, Signature=$signature"
