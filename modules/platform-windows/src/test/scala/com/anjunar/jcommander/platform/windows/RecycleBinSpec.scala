package com.anjunar.jcommander.platform.windows

import java.nio.{ByteBuffer, ByteOrder}
import java.nio.charset.StandardCharsets.UTF_16LE
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.Comparator

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.{VfsError, VfsException}

final class RecycleBinSpec extends AnyFunSuite:
  private val deleted = Instant.parse("2026-12-08T09:30:15.1234567Z")

  test("records of Windows 10 and of Vista to 8.1 give the original path and the time"):
    assert(RecycleBin.parse(RecycleBin.render("C:\\Users\\ana\\Bericht 1.pdf", 42, deleted)).contains("C:\\Users\\ana\\Bericht 1.pdf" -> deleted))
    val old = ByteBuffer.allocate(24 + 520).order(ByteOrder.LITTLE_ENDIAN)
    old.putLong(1L).putLong(7L).putLong(RecycleBin.toFileTime(deleted)).put("D:\\alt.txt".getBytes(UTF_16LE))
    assert(RecycleBin.parse(old.array()).contains("D:\\alt.txt" -> deleted))
    assert(RecycleBin.parse(Array.fill[Byte](10)(0)).isEmpty)
    assert(RecycleBin.parse(RecycleBin.render("C:\\x", 0, deleted).updated(0, 9.toByte)).isEmpty)
    assert(RecycleBin.fromFileTime(RecycleBin.toFileTime(Instant.EPOCH)) == Instant.EPOCH)

  test("the newest entry of a place recycled since the undo point goes back, the record with it"):
    withTemp { dir =>
      val bin = Files.createDirectories(dir.resolve("bin"))
      val place = dir.resolve("docs").resolve("a.txt")
      def recycle(suffix: String, content: String, at: Instant): Unit =
        Files.write(bin.resolve(s"$$I$suffix.txt"), RecycleBin.render(place.toString, content.length, at))
        Files.writeString(bin.resolve(s"$$R$suffix.txt"), content)
      recycle("AAAAAA", "older", deleted.minusSeconds(60))
      recycle("BBBBBB", "newer", deleted)
      recycle("CCCCCC", "elsewhere", deleted)
      Files.write(bin.resolve("$ICCCCCC.txt"), RecycleBin.render(dir.resolve("other.txt").toString, 1, deleted))

      // Only entries recycled since the undo point count (two seconds of slack)
      assert(!RecycleBin.restore(place, deleted.plusSeconds(5), Seq(bin)))
      assert(RecycleBin.restore(place, deleted.minusSeconds(1), Seq(bin)))
      assert(Files.readString(place) == "newer")
      assert(!Files.exists(bin.resolve("$IBBBBBB.txt")) && !Files.exists(bin.resolve("$RBBBBBB.txt")))
      // The folder it was in came back with it; what stands there now stays
      assert(intercept[VfsException](RecycleBin.restore(place, deleted.minusSeconds(120), Seq(bin))).error.isInstanceOf[VfsError.AlreadyExists])
      Files.delete(place)
      // Upper and lower case of the recorded path do not matter
      Files.write(bin.resolve("$IAAAAAA.txt"), RecycleBin.render(place.toString.toUpperCase, 5, deleted.minusSeconds(60)))
      assert(RecycleBin.restore(place, deleted.minusSeconds(120), Seq(bin)))
      assert(Files.readString(place) == "older")
      assert(!RecycleBin.restore(place, deleted.minusSeconds(120), Seq(bin, dir.resolve("missing"))))
    }

  private def withTemp(test: Path => Unit): Unit =
    val dir = Files.createTempDirectory("jcommander-bin-")
    try test(dir)
    finally
      val walk = Files.walk(dir)
      try walk.sorted(Comparator.reverseOrder()).forEach(Files.deleteIfExists(_))
      finally walk.close()
