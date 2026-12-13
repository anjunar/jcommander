package com.anjunar.jcommander.vfs.webdav

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant

import org.scalatest.funsuite.AnyFunSuite

final class WebDavAuthSpec extends AnyFunSuite:

  private def digestParams(header: String): Map[String, String] =
    Challenge.parse(header).head.params

  test("challenges: several in one header, quoted values with commas and escapes, a token68 scheme"):
    val all = Challenge.parseAll(Seq(
      """Digest realm="a, b", qop="auth,auth-int", nonce="abc\"d", algorithm=SHA-256, Basic realm="files"""",
      "Negotiate YIIGhgYGKwYBBQUC=="
    ))
    assert(all.map(_.scheme) == Vector("digest", "basic", "negotiate"))
    assert(all(0).params == Map("realm" -> "a, b", "qop" -> "auth,auth-int", "nonce" -> "abc\"d", "algorithm" -> "SHA-256"))
    assert(all(1).param("realm").contains("files"))
    assert(WebDavAuth.Digest.supports(all(0)))
    assert(!WebDavAuth.Digest.supports(Challenge("digest", Map("nonce" -> "n", "algorithm" -> "SHA-512-256"))))
    assert(!WebDavAuth.Digest.supports(Challenge("digest", Map("nonce" -> "n", "qop" -> "auth-int"))))

  test("Digest answers as in RFC 7616 §3.9.1, with MD5 and SHA-256; the password stays after the sign-in clears it"):
    val challenge = (algorithm: String) => Challenge("digest", Map(
      "realm" -> "http-auth@example.org", "qop" -> "auth, auth-int", "algorithm" -> algorithm,
      "nonce" -> "7ypf/xlj9XXwfDPEoM4URrv/xwf94BcCAzFZH4GiTo0v", "opaque" -> "FQhe/qaU925kfnzjCev0ciny7QMkPqMAFRtzCUYo5tdS"
    ))
    for (algorithm, expected) <- Seq(
        "MD5"     -> "8ca523f5e9506fed4657c9700eebdbec",
        "SHA-256" -> "753927fa0e85d155564e2e272a28d1802ca10daf4496794697cf8db5856cb6c1"
      )
    do
      val password = "Circle of Life".toCharArray
      val digest   = new WebDavAuth.Digest(challenge(algorithm), "Mufasa", password)
      java.util.Arrays.fill(password, '\u0000')
      digest.cnonces = () => "f2/wE4q74E6zIJEtWaHKaf5wv/H5QzzpXusqGemxURZJ"
      val header = digest.header("GET", "/dir/index.html")
      assert(header.startsWith("Digest "))
      val params = digestParams(header)
      assert(params("response") == expected, algorithm)
      assert(params("nc") == "00000001")
      assert(params("qop") == "auth")
      assert(params("uri") == "/dir/index.html")
      assert(params("opaque") == "FQhe/qaU925kfnzjCev0ciny7QMkPqMAFRtzCUYo5tdS")
      assert(digestParams(digest.header("GET", "/dir/index.html"))("nc") == "00000002")

  test("Digest is preferred to Basic; Basic carries user and password"):
    val basic = Challenge("basic", Map("realm" -> "x"))
    val digest = Challenge("digest", Map("nonce" -> "n", "realm" -> "x"))
    assert(WebDavAuth.choose(Seq(basic, digest), "u", "p".toCharArray).exists(_.isInstanceOf[WebDavAuth.Digest]))
    val chosen = WebDavAuth.choose(Seq(basic), "anna", "geheim".toCharArray).get
    assert(chosen.header("GET", "/") == "Basic " + java.util.Base64.getEncoder.encodeToString("anna:geheim".getBytes(UTF_8)))
    assert(WebDavAuth.choose(Seq(Challenge("negotiate", Map.empty)), "u", "p".toCharArray).isEmpty)

final class MultistatusSpec extends AnyFunSuite:

  test("responses stream one by one; only properties found count; hrefs are decoded paths"):
    val answer =
      """<?xml version="1.0" encoding="utf-8"?>
        |<d:multistatus xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns">
        |  <d:response>
        |    <d:href>/remote.php/dav/files/anna/Fotos/</d:href>
        |    <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype>
        |      <d:getlastmodified>Tue, 08 Dec 2026 08:00:00 GMT</d:getlastmodified></d:prop>
        |      <d:status>HTTP/1.1 200 OK</d:status></d:propstat>
        |    <d:propstat><d:prop><d:getcontentlength/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
        |  </d:response>
        |  <d:response>
        |    <d:href>https://cloud.example.org/remote.php/dav/files/anna/Fotos/Gr%C3%BC%C3%9Fe%20%2350%25.jpg</d:href>
        |    <d:propstat><d:prop><d:resourcetype/><d:getcontentlength>1234</d:getcontentlength>
        |      <oc:fileid>7</oc:fileid></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
        |  </d:response>
        |</d:multistatus>
        |""".stripMargin
    val reader = new Multistatus(new ByteArrayInputStream(answer.getBytes(UTF_8)))
    try
      val folder = reader.next().get
      assert(folder == DavResource(Vector("remote.php", "dav", "files", "anna", "Fotos"), collection = true, None,
        Some(Instant.parse("2026-12-08T08:00:00Z"))))
      val file = reader.next().get
      assert(file.segments.last == "Grüße #50%.jpg")
      assert(!file.collection && file.size.contains(1234L) && file.modified.isEmpty)
      assert(reader.next().isEmpty)
    finally reader.close()

  test("a DTD is not read: no entities from outside"):
    val answer =
      """<?xml version="1.0"?>
        |<!DOCTYPE m [<!ENTITY x SYSTEM "file:///etc/passwd">]>
        |<d:multistatus xmlns:d="DAV:"><d:response><d:href>/a/&x;</d:href></d:response></d:multistatus>
        |""".stripMargin
    val reader = new Multistatus(new ByteArrayInputStream(answer.getBytes(UTF_8)))
    try
      val result = scala.util.Try(reader.next())
      assert(result.toOption.flatten.forall(r => !r.segments.mkString.contains("root")))
    finally reader.close()
