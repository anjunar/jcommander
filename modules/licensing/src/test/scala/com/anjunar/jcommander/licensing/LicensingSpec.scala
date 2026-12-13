package com.anjunar.jcommander.licensing

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.LocalDate
import java.util.Base64

import org.scalatest.funsuite.AnyFunSuite

final class LicensingSpec extends AnyFunSuite:
  private val shop    = Ed25519.generate()
  private val forger  = Ed25519.generate()
  private val today   = LocalDate.of(2026, 12, 8)
  private val license = License("JC-20261208-7KQ2MX", "Anna Muster", "anna@example.org", today)

  private def folder(): Path = Files.createTempDirectory("jcommander-licensing")

  test("a signed key reads back, also broken over lines and indented as in an e-mail"):
    val key = LicenseKey.sign(license, shop.getPrivate)
    assert(key.startsWith(LicenseKey.Prefix))
    assert(LicenseKey.read(key, shop.getPublic) == Right(license))
    val wrapped = key.grouped(40).mkString("\n   ")
    assert(LicenseKey.read(s"  $wrapped \r\n", shop.getPublic) == Right(license))
    val ending = license.copy(expires = Some(today.plusYears(1)), email = "")
    assert(LicenseKey.read(LicenseKey.sign(ending, shop.getPrivate), shop.getPublic) == Right(ending))

  test("a changed, forged or garbled key is invalid"):
    val key = LicenseKey.sign(license, shop.getPrivate)
    val Array(_, body, signature) = key.split('.')
    val payload = new String(Base64.getUrlDecoder.decode(body), UTF_8).replace("Anna Muster", "Eve Muster")
    val changed = LicenseKey.Prefix + Base64.getUrlEncoder.withoutPadding.encodeToString(payload.getBytes(UTF_8)) + "." + signature
    assert(LicenseKey.read(changed, shop.getPublic) == Left(LicenseProblem.Invalid))
    assert(LicenseKey.read(LicenseKey.sign(license, forger.getPrivate), shop.getPublic) == Left(LicenseProblem.Invalid))
    for garbage <- Seq("", "JC1.", "JC1.abc", "JC1.a.b.c", "hello world", key.drop(1), key + "x", "JC1.!!.??") do
      assert(LicenseKey.read(garbage, shop.getPublic) == Left(LicenseProblem.Invalid), garbage)

  test("a key with a restriction this version does not know is invalid"):
    val payload = "product=JCommander\nid=X\nname=Anna\nemail=\nissued=2026-12-08\ndevice=ABCD"
    val signed  = LicenseKey.Prefix + Base64.getUrlEncoder.withoutPadding.encodeToString(payload.getBytes(UTF_8))
    val key     = signed + "." + Base64.getUrlEncoder.withoutPadding.encodeToString(Ed25519.sign(signed.getBytes(UTF_8), shop.getPrivate))
    assert(LicenseKey.read(key, shop.getPublic) == Left(LicenseProblem.Invalid))

  test("expiry and revocation"):
    val ending = license.copy(expires = Some(today))
    assert(LicenseRules.check(ending, today) == Right(ending))
    assert(LicenseRules.check(ending, today.plusDays(1)) == Left(LicenseProblem.Expired(today)))
    assert(LicenseRules.check(license, today, revoked = Set(license.id)) == Left(LicenseProblem.Revoked))

  test("the trial counts 30 days from the first start and keeps them in both ledgers"):
    val dir     = folder()
    val ledgers = Seq(dir.resolve("a").resolve("trial.dat"), dir.resolve("b").resolve("trial.dat"))
    assert(Trial.evaluate(ledgers, today) == TrialState(today, today))
    assert(Trial.evaluate(ledgers, today).daysLeft == 30)
    assert(ledgers.forall(Files.isRegularFile(_)))
    val later = Trial.evaluate(ledgers, today.plusDays(12))
    assert(later.daysLeft == 18 && !later.over && later.endsOn == today.plusDays(30))
    assert(Trial.evaluate(ledgers, today.plusDays(30)).over)

  test("deleting one ledger or setting the clock back gives no days back"):
    val dir     = folder()
    val ledgers = Seq(dir.resolve("a.dat"), dir.resolve("b.dat"))
    Trial.evaluate(ledgers, today)
    Trial.evaluate(ledgers, today.plusDays(10))
    Files.delete(ledgers.head)
    assert(Trial.evaluate(ledgers, today.plusDays(10)).daysLeft == 20)
    assert(Files.isRegularFile(ledgers.head), "the deleted ledger is written again")
    assert(Trial.evaluate(ledgers, today.plusDays(2)).daysLeft == 20, "the clock set back")

  test("an edited ledger ends the trial, unless another one is intact"):
    val dir     = folder()
    val ledgers = Seq(dir.resolve("a.dat"), dir.resolve("b.dat"))
    Trial.evaluate(ledgers, today)
    val record = Files.readString(ledgers.head, UTF_8).trim
    val edited = record.split(':').updated(1, (today.toEpochDay + 20).toString).mkString(":")
    Files.writeString(ledgers.head, edited)
    assert(Trial.evaluate(ledgers, today.plusDays(5)).daysLeft == 25, "the intact ledger counts")
    Files.writeString(ledgers.head, edited)
    Files.writeString(ledgers(1), edited)
    assert(Trial.evaluate(ledgers, today.plusDays(5)).over)

  test("the stamp of a personal build: appended, read back, replaced, refused on a signed executable"):
    val dir  = folder()
    val exe  = dir.resolve("JCommander.exe")
    val body = Array.tabulate[Byte](3 * 1024 * 1024)(i => (i * 31).toByte)
    Files.write(exe, body)
    assert(BuildStamp.read(exe).isEmpty)
    val first = LicenseKey.sign(license, shop.getPrivate)
    BuildStamp.stamp(exe, first)
    assert(BuildStamp.read(exe).contains(first))
    val second = LicenseKey.sign(license.copy(name = "Bob"), shop.getPrivate)
    BuildStamp.stamp(exe, second)
    assert(BuildStamp.read(exe).contains(second))
    assert(Files.size(exe) == body.length + second.length + 16, "the earlier stamp was replaced")
    // A signature added after stamping sits behind the stamp.
    Files.write(exe, Array.fill[Byte](9000)(7), java.nio.file.StandardOpenOption.APPEND)
    assert(BuildStamp.read(exe).contains(second))
    // A Windows executable whose certificate table is not empty.
    val signed = dir.resolve("signed.exe")
    val header = new Array[Byte](512)
    header(0) = 'M'.toByte; header(1) = 'Z'.toByte; header(0x3c) = 0x80.toByte
    header(0x80) = 'P'.toByte; header(0x81) = 'E'.toByte
    val optional = 0x80 + 4 + 20
    header(optional) = 0x0b; header(optional + 1) = 0x02 // PE32+
    header(optional + 112 + 4 * 8 + 4) = 0x10 // size of the certificate table
    Files.write(signed, header)
    assertThrows[java.io.IOException](BuildStamp.stamp(signed, first))

  test("a stamp counts before a stored key, and a broken one falls back to the trial with its reason"):
    val stamp = LicenseKey.sign(license, shop.getPrivate)
    val key   = LicenseKey.sign(license.copy(id = "KEY-1"), shop.getPrivate)
    def trial = TrialState(today.minusDays(3), today)
    val byStamp = LicenseCheck.evaluate(Some(stamp), Some(key), Some(shop.getPublic), today, trial)
    assert(byStamp == LicenseCheck(LicenseStatus.Licensed(license, LicenseSource.Build), None))
    val byKey = LicenseCheck.evaluate(None, Some(key), Some(shop.getPublic), today, trial)
    assert(byKey.status == LicenseStatus.Licensed(license.copy(id = "KEY-1"), LicenseSource.Key))
    val forged = LicenseKey.sign(license, forger.getPrivate)
    val inTrial = LicenseCheck.evaluate(None, Some(forged), Some(shop.getPublic), today, trial)
    assert(inTrial == LicenseCheck(LicenseStatus.Trial(27, today.plusDays(27)), Some(LicenseProblem.Invalid)))
    val over = LicenseCheck.evaluate(None, None, Some(shop.getPublic), today, TrialState(today.minusDays(40), today))
    assert(over == LicenseCheck(LicenseStatus.Expired(today.minusDays(10)), None))
    assert(!over.status.usable && inTrial.status.usable)
    assert(LicenseCheck.evaluate(Some(stamp), None, None, today, trial).status.isInstanceOf[LicenseStatus.Trial])

  test("the build knows its version and commit"):
    val build = BuildInfo.current
    assert(build.version != "unknown")
    assert(build.commit != "unknown")
    assert(build.id.startsWith(build.version + "+"))
