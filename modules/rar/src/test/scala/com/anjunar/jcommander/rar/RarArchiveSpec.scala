package com.anjunar.jcommander.rar

import java.io.{ByteArrayOutputStream, OutputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.concurrent.{Callable, Executors}
import scala.jdk.CollectionConverters.*
import scala.util.Using

import org.scalatest.funsuite.AnyFunSuite

/** Reads the test archives of rars. Every archive carries checksums of its content, which
  * `extract` verifies, so these tests mostly count entries and bytes.
  */
class RarArchiveSpec extends AnyFunSuite:

  private def fixture(name: String): Path = Path.of(getClass.getResource(s"/rars/$name").toURI)

  private def open(name: String, password: String = ""): RarArchive =
    RarArchive.open(fixture(name), Option(password).filter(_.nonEmpty))

  private def read(archive: RarArchive, entry: RarEntry): Array[Byte] =
    val out = new ByteArrayOutputStream
    archive.extract(entry, out)
    out.toByteArray

  private def readText(archive: RarArchive, name: String): String =
    new String(read(archive, archive.entries.find(_.name == name).get), UTF_8)

  private def problem(body: => Any): RarProblem = intercept[RarException](body).problem

  private def withCopy[A](names: String*)(body: Path => A): A =
    val dir = Files.createTempDirectory("jc-rar-test")
    try
      names.foreach(name => Files.copy(fixture(name), dir.resolve(fixture(name).getFileName.toString)))
      body(dir)
    finally
      Using.resource(Files.list(dir))(_.iterator.asScala.toVector).foreach(Files.delete)
      Files.delete(dir)

  /** Path, password, number of entries, number of volumes. */
  private val archives = Seq(
    ("rar13/README.RAR", "", 1, 1),
    ("rar13/README_store.rar", "", 1, 1),
    ("rar13/README_password=password.rar", "password", 1, 1),
    ("rar13/CMULTIV.RAR", "", 1, 8),
    ("rar13/EMPTY.RAR", "", 1, 1),
    ("rar13/SOLID.RAR", "", 3, 1),
    ("rar13/encrypted_split/ESPLIT.RAR", "password", 1, 3),
    ("rar15_40/rar154/audio_win_names_unpack15.rar", "", 2, 1),
    ("rar15_40/rar154/doc_154_best.rar", "", 17, 1),
    ("rar15_40/rar154/readme_154_password.rar", "password", 1, 1),
    ("rar15_40/final_match_overrun/rar15.rar", "", 2, 1),
    ("rar15_40/final_match_overrun/rar20.rar", "", 2, 1),
    ("rar15_40/final_match_overrun/rar29.rar", "", 2, 1),
    ("rar15_40/rar250/AUDIO.RAR", "", 1, 1),
    ("rar15_40/rar250/SOLID.RAR", "", 2, 1),
    ("rar15_40/rar250/unpack20_audio_text.rar", "", 2, 1),
    ("rar15_40/rar250/unpack20_keep_tables.rar", "", 2, 1),
    ("rar15_40/rar250/unpack20_multiblock.rar", "", 1, 1),
    ("rar15_40/solid_early_end_rar20.rar", "", 5, 1),
    ("rar15_40/zero_fill/rar20.rar", "", 1, 1),
    ("rar15_40/zero_fill/rar29.rar", "", 1, 1),
    ("rar15_40/ppmd/ppmd_escape_rar300.rar", "", 1, 1),
    ("rar15_40/ppmd/ppmd_lorem_rar300.rar", "", 1, 1),
    ("rar15_40/ppmd/ppmd_lz_match_rar300.rar", "", 1, 1),
    ("rar15_40/ppmd/ppmd_mixed_rar300.rar", "", 2, 1),
    ("rar15_40/ppmd/ppmd_solid_rar300.rar", "", 2, 1),
    ("rar15_40/ppmd/ppmd_solid_restarts_rar393.rar", "", 8, 1),
    ("rar15_40/rarvm/delta_64_channels.rar", "", 1, 1),
    ("rar15_40/rarvm/ppmd_embedded_vm_filter.rar", "", 1, 1),
    ("rar15_40/rarvm/solid_e8_filter_member_offset.rar", "", 2, 1),
    ("rar15_40/rarvm/x86_e8e9_64k_blocks_rar602.rar", "", 1, 1),
    ("rar15_40/rar300/rarvm_audio_stereo_rar300.rar", "", 1, 1),
    ("rar15_40/rar300/rarvm_delta_4ch_rar300.rar", "", 1, 1),
    ("rar15_40/rar300/rarvm_itanium_synthetic_rar300.rar", "", 1, 1),
    ("rar15_40/rar300/rarvm_rgb_gradient_rar300.rar", "", 1, 1),
    ("rar15_40/rar300/rarvm_x86_e8_rar300.rar", "", 1, 1),
    ("rar15_40/rar300/rarvm_x86_e8e9_rar300.rar", "", 1, 1),
    ("rar15_40/rar300/solid_rar300.rar", "", 3, 1),
    ("rar15_40/rar300/with_comment_rar300.rar", "", 1, 1),
    ("rar15_40/rar300/with_recovery_rar300.rar", "", 1, 1),
    ("rar15_40/rar300/encrypted_newnaming_rar300.part01.rar", "password", 1, 2),
    ("rar15_40/rar300/header_encrypted_multivol_rar300.rar", "password", 1, 2),
    ("rar15_40/encrypted/header_rar420_password.rar", "password", 1, 1),
    ("rar15_40/encrypted/rar4_encrypted_files_and_dirs.rar", "test", 6, 1),
    ("rar50/crc32_wrong_beside_blake2sp.rar", "", 1, 1),
    ("rar50/empty_file.rar", "", 1, 1),
    ("rar50/encrypted_members_multivol.part1.rar", "password", 4, 4),
    ("rar50/filter_arm.rar", "", 1, 1),
    ("rar50/filter_delta.rar", "", 1, 1),
    ("rar50/filter_e8.rar", "", 1, 1),
    ("rar50/filter_e8e9.rar", "", 1, 1),
    ("rar50/final_match_overrun.rar", "", 2, 1),
    ("rar50/header_encrypted.rar", "password", 1, 1),
    ("rar50/htb_multivol_hp.part1.rar", "password", 1, 4),
    ("rar50/m1_fastest.rar", "", 1, 1),
    ("rar50/m3_default.rar", "", 1, 1),
    ("rar50/m5_max.rar", "", 1, 1),
    ("rar50/password_aes.rar", "password", 1, 1),
    ("rar50/password_crc32.rar", "password", 1, 1),
    ("rar50/rar723_rar5_compat_solid.rar", "", 3, 1),
    ("rar50/rar723_unix_qo_rr_comment.rar", "", 2, 1),
    ("rar50/solid.rar", "", 2, 1),
    ("rar50/solid_multivol.part01.rar", "", 2, 6),
    ("rar50/stored_blake2.rar", "", 1, 1),
    ("rar50/zero_fill_out_of_window.rar", "", 1, 1),
    ("rar50/zeroed_password_check.rar", "secret", 1, 1)
  )

  for (name, password, entries, volumes) <- archives do
    test(s"reads $name"):
      val archive = open(name, password)
      assert(archive.entries.size == entries)
      assert(archive.volumes.size == volumes)
      archive.entries.filterNot(_.isDirectory).foreach { entry =>
        assert(entry.size.contains(read(archive, entry).length.toLong))
      }

  test("tells names, times and attributes"):
    val dos = open("rar13/WITHDIR.RAR").entries
    assert(dos.map(e => (e.name, e.isDirectory)) == Vector(("SUBDIR", true), ("SUBDIR/INNER.TXT", false)))
    assert(dos.last.dosAttributes == 0x20 && dos.last.unixMode.isEmpty)

    val windows = open("rar50/m3_default.rar").entries.head
    assert(windows.modified.exists(_.isAfter(Instant.parse("2026-01-01T00:00:00Z"))))

    val unix = open("rar15_40/encrypted/rar4_encrypted_files_and_dirs.rar", "test").entries
    assert(unix.map(_.name) == Vector("exe/test.exe", "jpg/test.jpg", "тест.txt", "Empty", "exe", "jpg"))
    assert(unix.head.isEncrypted && unix.head.unixMode.contains(0x81b4) && unix.last.isDirectory)

    val mixed = open("rar15_40/encrypted/rar4_mixed_visible_names_password.rar").entries
    assert(mixed.map(e => (e.name, e.isEncrypted)) == Vector(("1File.txt", false), ("2中文.txt", true), ("3Sec.txt", true)))

    // The fraction does not depend on the time zone that DOS times are in.
    assert(open("rar15_40/rar420/ext_time_rar420.rar").entries.head.modified.map(_.getNano).contains(704088300))

  test("names without Unicode are read as UTF-8 or else as code page 850"):
    val name = "Größe ÄÖÜ é.txt"
    assert(Headers.legacyName(name.getBytes("IBM850")) == name)
    assert(Headers.legacyName(name.getBytes(UTF_8)) == name)

  test("reads links and copies"):
    val archive = open("rar50/flat_links.rar")
    val links   = archive.entries.flatMap(e => e.link.map(e.name -> _)).toMap
    assert(links("a/sym.txt") == RarLink.Symbolic("../c/target.txt"))
    assert(links("b/hard.txt") == RarLink.Hard("c/target.txt"))
    assert(links("b/copy.txt") == RarLink.Copy("c/target.txt"))
    assert(readText(archive, "b/hard.txt") == readText(archive, "c/target.txt"))
    assert(readText(archive, "b/copy.txt") == readText(archive, "c/target.txt"))
    assert(readText(archive, "a/sym.txt").isEmpty)

  test("solid archives can be read in any order and from several threads"):
    val archive  = open("rar15_40/ppmd/ppmd_solid_restarts_rar393.rar")
    val expected = archive.entries.map(e => read(archive, e).toVector)
    archive.entries.reverse.foreach(e => assert(read(archive, e).toVector == expected(e.index)))
    val pool = Executors.newFixedThreadPool(4)
    try
      val tasks: Seq[Callable[Boolean]] =
        Seq.tabulate(16)(i => () => read(archive, archive.entries(i % 8)).toVector == expected(i % 8))
      assert(pool.invokeAll(tasks.asJava).asScala.forall(_.get()))
    finally pool.shutdownNow()

  test("a later volume opens the whole set"):
    val archive = open("rar50/solid_multivol.part04.rar")
    assert(archive.volumes.map(_.getFileName.toString) == (1 to 6).map(i => s"solid_multivol.part0$i.rar"))
    assert(archive.volumes == open("rar50/solid_multivol.part01.rar").volumes)
    assert(open("rar13/CMULTIV.R03").volumes.size == 8)

  test("a missing volume fails only the entries that need it"):
    withCopy("rar50/encrypted_members_multivol.part1.rar", "rar50/encrypted_members_multivol.part2.rar") { dir =>
      val archive = RarArchive.open(dir.resolve("encrypted_members_multivol.part1.rar"), Some("password"))
      val (complete, cut) = archive.entries.partition(_.isComplete)
      assert(complete.nonEmpty && cut.size == 1)
      complete.foreach(read(archive, _))
      assert(problem(read(archive, cut.head)) == RarProblem.MissingVolume)
    }

  test("passwords: missing and wrong ones are told apart"):
    assert(problem(open("rar50/header_encrypted.rar")) == RarProblem.PasswordRequired)
    assert(problem(open("rar50/header_encrypted.rar", "nope")) == RarProblem.WrongPassword)
    assert(problem(open("rar15_40/encrypted/header_rar420_password.rar")) == RarProblem.PasswordRequired)
    assert(problem(open("rar15_40/encrypted/header_rar420_password.rar", "nope")) == RarProblem.WrongPassword)
    for name <- Seq(
        "rar50/password_aes.rar",
        "rar50/zeroed_password_check.rar",
        "rar15_40/encrypted/rar4_encrypted_files_and_dirs.rar",
        "rar15_40/rar154/readme_154_password.rar",
        "rar13/README_password=password.rar"
      )
    do
      val locked = open(name)
      assert(problem(read(locked, locked.entries.head)) == RarProblem.PasswordRequired, name)
      val wrong = open(name, "nope")
      assert(problem(read(wrong, wrong.entries.head)) == RarProblem.WrongPassword, name)

  test("damage and unknown formats are reported"):
    withCopy("rar50/m3_default.rar", "rar50/stored_blake2.rar") { dir =>
      val packed = dir.resolve("m3_default.rar")
      val data   = RarArchive.open(packed).entries.head.records.head.data
      Files.write(packed, Files.readAllBytes(packed).take((data.start + data.length / 2).toInt))
      val cut = RarArchive.open(packed)
      assert(problem(read(cut, cut.entries.head)) == RarProblem.Truncated)

      val stored = dir.resolve("stored_blake2.rar")
      val broken = Files.readAllBytes(stored)
      val first  = RarArchive.open(stored).entries.head.records.head.data.start.toInt
      broken(first) = (broken(first) ^ 1).toByte
      Files.write(stored, broken)
      val changed = RarArchive.open(stored)
      assert(problem(read(changed, changed.entries.head)) == RarProblem.Checksum)

      Files.writeString(stored, "This is no archive")
      assert(problem(RarArchive.open(stored)) == RarProblem.Corrupt)
    }
    for name <- Seq("rar50/algorithm_version_2.rar", "rar15_40/rarvm/generic_static_data_call_ret.rar") do
      val archive = open(name)
      assert(problem(read(archive, archive.entries.head)) == RarProblem.Unsupported, name)

  test("finds the archive behind a self-extracting stub"):
    withCopy("rar50/m3_default.rar") { dir =>
      val plain = dir.resolve("m3_default.rar")
      val sfx   = dir.resolve("setup.exe")
      // A stub may contain the short signature of RAR 1.3 by chance.
      Files.write(sfx, "MZ stub RE~^ stub".getBytes(UTF_8).padTo(5000, 0.toByte) ++ Files.readAllBytes(plain))
      val archive = RarArchive.open(sfx)
      assert(read(archive, archive.entries.head).toVector == read(RarArchive.open(plain), RarArchive.open(plain).entries.head).toVector)
    }

  test("extraction can be cancelled"):
    val archive = open("rar15_40/ppmd/ppmd_lorem_rar300.rar")
    class Cancelled extends RuntimeException
    intercept[Cancelled](archive.extract(archive.entries.head, OutputStream.nullOutputStream(), () => throw new Cancelled))
