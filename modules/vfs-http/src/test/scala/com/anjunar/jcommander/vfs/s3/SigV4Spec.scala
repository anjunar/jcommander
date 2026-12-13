package com.anjunar.jcommander.vfs.s3

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*

/** The examples of the AWS documentation "Signature Calculations for the Authorization Header". */
final class SigV4Spec extends AnyFunSuite:
  private val accessKey = "AKIAIOSFODNN7EXAMPLE"
  private def secret    = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY".toCharArray
  private val time      = Instant.parse("2013-05-24T00:00:00Z")
  private val host      = "examplebucket.s3.amazonaws.com"

  private def signatureOf(authorization: String): String = authorization.split("Signature=").last

  test("GET object with a range"):
    val authorization = SigV4.authorization(
      "GET", "/test.txt", Seq.empty,
      Seq("Host" -> host, "Range" -> "bytes=0-9", "x-amz-content-sha256" -> SigV4.EmptyHash, "x-amz-date" -> "20130524T000000Z"),
      SigV4.EmptyHash, accessKey, secret, "us-east-1", time
    )
    assert(authorization ==
      "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, " +
      "SignedHeaders=host;range;x-amz-content-sha256;x-amz-date, " +
      "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41")

  test("PUT object: the payload hash, a date header and a key with a character to encode"):
    val payload = SigV4.sha256Hex("Welcome to Amazon S3.".getBytes(UTF_8))
    assert(payload == "44ce7dd67c959e0d3524ffac1771dfbba87d2b6b4b4e99e42034a8b803f8b072")
    val authorization = SigV4.authorization(
      "PUT", "/" + SigV4.encodePath("test$file.text"), Seq.empty,
      Seq(
        "Date" -> "Fri, 24 May 2013 00:00:00 GMT", "Host" -> host, "x-amz-content-sha256" -> payload,
        "x-amz-date" -> "20130524T000000Z", "x-amz-storage-class" -> "REDUCED_REDUNDANCY"
      ),
      payload, accessKey, secret, "us-east-1", time
    )
    assert(authorization.contains("SignedHeaders=date;host;x-amz-content-sha256;x-amz-date;x-amz-storage-class"))
    assert(signatureOf(authorization) == "98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd")

  test("GET with sub-resource and with query parameters"):
    val headers = Seq("Host" -> host, "x-amz-content-sha256" -> SigV4.EmptyHash, "x-amz-date" -> "20130524T000000Z")
    val lifecycle = SigV4.authorization("GET", "/", Seq("lifecycle" -> ""), headers, SigV4.EmptyHash, accessKey, secret, "us-east-1", time)
    assert(signatureOf(lifecycle) == "fea454ca298b7da1c68078a5d1bdbfbbe0d65c699e0f91ac7a200a0136783543")
    val list = SigV4.authorization("GET", "/", Seq("prefix" -> "J", "max-keys" -> "2"), headers, SigV4.EmptyHash, accessKey, secret, "us-east-1", time)
    assert(signatureOf(list) == "34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7")

  test("encoding: unreserved characters stay, the rest as UTF-8 percent escapes; keys keep their slashes"):
    assert(SigV4.encode("a b+c/ä~") == "a%20b%2Bc%2F%C3%A4~")
    assert(SigV4.encodePath("photos/2026/a b.jpg") == "photos/2026/a%20b.jpg")
    assert(SigV4.canonicalQuery(Seq("prefix" -> "a/b", "delimiter" -> "/", "list-type" -> "2")) ==
      "delimiter=%2F&list-type=2&prefix=a%2Fb")

final class S3ClientSpec extends AnyFunSuite:

  test("the region in the host names of AWS and compatible services"):
    assert(S3Client.regionOf("s3.amazonaws.com").contains("us-east-1"))
    assert(S3Client.regionOf("s3.eu-central-1.amazonaws.com").contains("eu-central-1"))
    assert(S3Client.regionOf("s3-eu-west-1.amazonaws.com").contains("eu-west-1"))
    assert(S3Client.regionOf("s3.dualstack.us-west-2.amazonaws.com").contains("us-west-2"))
    assert(S3Client.regionOf("s3.eu-central-2.wasabisys.com").contains("eu-central-2"))
    assert(S3Client.regionOf("s3.us-west-004.backblazeb2.com").contains("us-west-004"))
    assert(S3Client.regionOf("0123abcd.r2.cloudflarestorage.com").contains("auto"))
    assert(S3Client.regionOf("fra1.digitaloceanspaces.com").contains("fra1"))
    assert(S3Client.regionOf("fsn1.your-objectstorage.com").contains("fsn1"))
    assert(S3Client.regionOf("minio.local").isEmpty)
    assert(S3Client.regionOf("192.168.1.20").isEmpty)

  test("buckets that can be a host name"):
    assert(S3Client.virtualHostable("my-bucket-2026"))
    assert(!S3Client.virtualHostable("my.bucket"))
    assert(!S3Client.virtualHostable("MyBucket"))
    assert(!S3Client.virtualHostable(""))

  test("S3 errors as file system errors"):
    def error(status: Int, code: String) = S3Client.domainError(S3Error(status, code, "", None), "/b/k")
    assert(error(404, "NoSuchKey") == VfsError.NotFound("/b/k"))
    assert(error(404, "NoSuchBucket") == VfsError.NotFound("/b/k"))
    assert(error(403, "SignatureDoesNotMatch") == VfsError.AuthFailed("access key rejected"))
    assert(error(403, "InvalidAccessKeyId") == VfsError.AuthFailed("access key rejected"))
    assert(error(403, "AccessDenied") == VfsError.AccessDenied("/b/k"))
    assert(error(409, "BucketNotEmpty") == VfsError.DirectoryNotEmpty("/b/k"))
    assert(error(409, "BucketAlreadyOwnedByYou") == VfsError.AlreadyExists("/b/k"))
    assert(error(400, "InvalidBucketName") == VfsError.InvalidName("/b/k"))
    assert(error(500, "InternalError").isInstanceOf[VfsError.IoFailure])

  test("an error body with the region of the bucket"):
    val body =
      """<?xml version="1.0" encoding="UTF-8"?>
        |<Error><Code>AuthorizationHeaderMalformed</Code><Message>wrong region</Message><Region>eu-west-1</Region></Error>
        |""".stripMargin.getBytes(UTF_8)
    assert(S3Error.of(400, body, None) == S3Error(400, "AuthorizationHeaderMalformed", "wrong region", Some("eu-west-1")))
    assert(S3Error.of(301, Array.emptyByteArray, Some("ap-south-1")).region.contains("ap-south-1"))
    assert(S3Xml.parse("no xml".getBytes(UTF_8)).isEmpty)
