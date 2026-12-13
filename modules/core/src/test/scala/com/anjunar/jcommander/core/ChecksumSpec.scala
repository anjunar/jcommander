package com.anjunar.jcommander.core

import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.VfsSession
import com.anjunar.jcommander.spi.testkit.MemoryVfsProvider

final class ChecksumSpec extends AnyFunSuite:
  private val folder = Location(RootRef.Local, VfsPath.of("C:/Data"))

  private def serviceOver(files: MemoryVfsProvider): (ChecksumService, Vfs) =
    val mounts = new MountManager:
      override def withSession[A](root: RootRef)(use: VfsSession => A)(using Cancel): A = use(files.open(root))
      override def close(): Unit = ()
    val vfs = new DefaultVfs(mounts)
    (new DefaultChecksumService(vfs, mounts), vfs)

  private def tree(): MemoryVfsProvider =
    val files = new MemoryVfsProvider(scheme = "file", batchSize = 2)
    files.putText(folder.path / "abc.txt", "abc")
    files.putText(folder.path / "empty.txt", "")
    files.putText(folder.path / "photos" / "b.jpg", "bb")
    files.putText(folder.path / "photos" / "A.jpg", "a")
    files.putText(folder.path / "photos" / "2026" / "c.jpg", "ccc")
    files

  private def item(files: MemoryVfsProvider, name: String): Item =
    given Cancel = Cancel.Uncancelled
    val (_, vfs) = serviceOver(files)
    Item(folder / name, vfs.stat(folder / name))

  test("hashes with the four algorithms and reports the bytes read"):
    given Cancel = Cancel.Uncancelled
    val files       = tree()
    val (service, _) = serviceOver(files)
    val read        = Vector.newBuilder[Long]
    assert(service.hash(folder / "abc.txt", HashAlgorithm.Md5)(read += _) == "900150983cd24fb0d6963f7d28e17f72")
    assert(read.result() == Vector(3L))
    assert(service.hash(folder / "abc.txt", HashAlgorithm.Sha1)(_ => ()) == "a9993e364706816aba3e25717850c26c9cd0d89d")
    assert(
      service.hash(folder / "abc.txt", HashAlgorithm.Sha256)(_ => ()) ==
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    )
    assert(
      service.hash(folder / "abc.txt", HashAlgorithm.Sha512)(_ => ()) ==
        "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f"
    )
    assert(
      service.hash(folder / "empty.txt", HashAlgorithm.Sha256)(_ => ()) ==
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    )
    // Larger than one block: read in several steps.
    val big = Array.tabulate[Byte](ChecksumService.BlockSize * 2 + 17)(i => (i % 251).toByte)
    files.putBytes(folder.path / "big.bin", big)
    val steps = Vector.newBuilder[Long]
    val hex   = service.hash(folder / "big.bin", HashAlgorithm.Sha256)(steps += _)
    assert(hex == Checksums.hex(java.security.MessageDigest.getInstance("SHA-256").digest(big)))
    assert(steps.result().last == big.length.toLong)
    assert(steps.result().size >= 2)

  test("collects files, and folders with everything below them, named relative to the panel"):
    given Cancel = Cancel.Uncancelled
    val files        = tree()
    val (service, _) = serviceOver(files)
    val targets      = service.collect(folder, Seq(item(files, "photos"), item(files, "abc.txt")))
    assert(targets.map(_.name) == Vector("photos/A.jpg", "photos/b.jpg", "photos/2026/c.jpg", "abc.txt"))
    assert(targets.map(_.size) == Vector(1L, 2L, 3L, 3L))
    assert(targets.head.location == folder / "photos" / "A.jpg")
    // Outside the panel's folder (search results) a file keeps its own name.
    assert(ChecksumService.relative(Location(RootRef.Local, VfsPath.of("D:/Other")), folder / "abc.txt") == "abc.txt")

  test("finds files by location, not folders, and stops when cancelled"):
    given Cancel = Cancel.Uncancelled
    val files        = tree()
    val (service, _) = serviceOver(files)
    assert(service.find(folder / "abc.txt").contains(3L))
    assert(service.find(folder / "photos").isEmpty)
    assert(service.find(folder / "nothing.txt").isEmpty)
    val token = new CancelToken
    token.cancel()
    val error = intercept[VfsException](service.hash(folder / "abc.txt", HashAlgorithm.Md5)(_ => ())(using token))
    assert(error.error == VfsError.Cancelled)
    assert(new String(files.open(RootRef.Local).read((folder / "abc.txt").path).readAllBytes(10), UTF_8) == "abc")

