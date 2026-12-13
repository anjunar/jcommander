package com.anjunar.jcommander.domain

import org.scalatest.funsuite.AnyFunSuite

final class ChecksumsSpec extends AnyFunSuite:
  private val sha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
  private val md5    = "900150983cd24fb0d6963f7d28e17f72"
  private val sha1   = "a9993e364706816aba3e25717850c26c9cd0d89d"

  test("the name of a checksum file tells the algorithm"):
    assert(HashAlgorithm.ofFileName("ubuntu.iso.sha256").contains(HashAlgorithm.Sha256))
    assert(HashAlgorithm.ofFileName("files.SHA1").contains(HashAlgorithm.Sha1))
    assert(HashAlgorithm.ofFileName("release.sha512sum").contains(HashAlgorithm.Sha512))
    assert(HashAlgorithm.ofFileName("SHA256SUMS").contains(HashAlgorithm.Sha256))
    assert(HashAlgorithm.ofFileName("MD5SUMS.txt").contains(HashAlgorithm.Md5))
    assert(HashAlgorithm.ofFileName("SHA1SUMS").contains(HashAlgorithm.Sha1))
    assert(HashAlgorithm.ofFileName("readme.txt").isEmpty)
    assert(HashAlgorithm.ofTag("SHA-256").contains(HashAlgorithm.Sha256))
    assert(HashAlgorithm.ofTag("MD5").contains(HashAlgorithm.Md5))
    assert(HashAlgorithm.ofTag("SHA384").isEmpty)
    assert(HashAlgorithm.ofLength(40).contains(HashAlgorithm.Sha1))
    assert(HashAlgorithm.ofLength(96).isEmpty)

  test("reads GNU and BSD lines, escaped names and Windows folders, and skips the rest"):
    val text =
      s"# made by hand\r\n" +
        s"$sha256  ubuntu.iso\r\n" +
        s"${md5.toUpperCase} *docs\\guide.pdf\r\n" +
        s"\\$sha1  back\\\\slash\\nline.txt\r\n" +
        s"SHA256 (photos/a b.jpg) = $sha256\n" +
        s"SHA384 (big.bin) = $sha256\n" +
        "\n" +
        "; a comment\n" +
        "not a checksum line\n" +
        s"$sha1 single-space.txt"
    val entries = ChecksumFile.parse(text)
    assert(
      entries == Vector(
        ChecksumEntry("ubuntu.iso", sha256, Some(HashAlgorithm.Sha256)),
        ChecksumEntry("docs/guide.pdf", md5, Some(HashAlgorithm.Md5)),
        ChecksumEntry("back\\slash\nline.txt", sha1, Some(HashAlgorithm.Sha1)),
        ChecksumEntry("photos/a b.jpg", sha256, Some(HashAlgorithm.Sha256), Some("SHA256")),
        ChecksumEntry("big.bin", sha256, None, Some("SHA384")), // the tag and the length disagree
        ChecksumEntry("single-space.txt", sha1, Some(HashAlgorithm.Sha1))
      )
    )

  test("writes lines sha256sum -c reads back, escaping what needs it"):
    val listed = Seq("a.txt" -> sha256, "sub/b c.txt" -> md5, "odd\\name\n.txt" -> sha1)
    val text   = ChecksumFile.render(listed)
    assert(text.linesIterator.toVector.take(2) == Vector(s"$sha256 *a.txt", s"$md5 *sub/b c.txt"))
    assert(text.linesIterator.toVector(2) == s"\\$sha1 *odd\\\\name\\n.txt")
    assert(text.endsWith("\n"))
    assert(ChecksumFile.parse(text).map(entry => entry.name -> entry.hex) == listed.toVector)
    assert(ChecksumFile.render(Nil).isEmpty)

  test("listed names resolve below the folder of the checksum file"):
    val folder = Location(RootRef.Local, VfsPath.of("C:/Downloads"))
    assert(ChecksumFile.resolve(folder, "a.iso") == folder / "a.iso")
    assert(ChecksumFile.resolve(folder, "./sub/b.txt") == folder / "sub" / "b.txt")
    assert(ChecksumFile.resolve(folder, "../x.txt") == Location(RootRef.Local, VfsPath.of("C:/x.txt")))
    assert(ChecksumFile.resolve(folder, "D:\\Tools\\t.exe") == Location(RootRef.Local, VfsPath.of("D:/Tools/t.exe")))
    val archive = Location(RootRef.Archive(folder / "pack.zip"), VfsPath.of("inner"))
    assert(ChecksumFile.resolve(archive, "/top.txt") == Location(archive.root, VfsPath.of("top.txt")))

  test("a pasted hash is found in what was copied around it"):
    assert(Checksums.parseHash(sha256).contains(sha256))
    assert(Checksums.parseHash(s"  ${sha256.toUpperCase}\n").contains(sha256))
    assert(Checksums.parseHash(md5.grouped(2).mkString(" ")).contains(md5))
    assert(Checksums.parseHash(md5.grouped(2).mkString(":")).contains(md5))
    assert(Checksums.parseHash(s"sha256:$sha256").contains(sha256))
    assert(Checksums.parseHash(s"SHA1: $sha1").contains(sha1))
    assert(Checksums.parseHash(s"$sha256  ubuntu-26.04-desktop-amd64.iso").contains(sha256))
    assert(Checksums.parseHash("").isEmpty)
    assert(Checksums.parseHash("deadbeef").isEmpty)
    assert(Checksums.parseHash(sha256 + "0").isEmpty)
    assert(Checksums.parseHash("not a hash at all").isEmpty)
    assert(Checksums.hex(Array[Byte](0, 15, -1)) == "000fff")
