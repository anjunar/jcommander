package com.anjunar.jcommander.licensing

import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{AtomicMoveNotSupportedException, Files, Path, StandardCopyOption}
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The trial on `today`: it began on `started` and lasts [[Trial.Days]] days. */
final case class TrialState(started: LocalDate, today: LocalDate):
  def endsOn: LocalDate = started.plusDays(Trial.Days)

  def daysLeft: Int =
    math.max(0, Trial.Days - ChronoUnit.DAYS.between(started, today).toInt)

  def over: Boolean = daysLeft == 0

/** The 30 days of the trial, counted from the first start on this user account.
  *
  * The first day is noted in several ledgers ([[evaluate]]); the earliest one counts, so that deleting one file does
  * not start a new trial. Each ledger also notes the latest day JCommander ran: a clock set back does not give days
  * back. A ledger is sealed with an HMAC: an edited date makes it count as an ended trial. None of this stops someone
  * who deletes every ledger; it keeps the trial honest for everybody else.
  */
object Trial:
  val Days = 30

  private val Version = "1"
  // Not a secret worth the name, only enough that a ledger cannot be edited with a text editor.
  private val Seal = new SecretKeySpec("JCommander trial ledger · seal 1 · 7c1e9a52".getBytes(UTF_8), "HmacSHA256")

  /** Reads the ledgers, works out the trial on `today` and writes the result back to every ledger (best effort: a
    * ledger that cannot be written stays as it was).
    */
  def evaluate(ledgers: Seq[Path], today: LocalDate): TrialState =
    val found    = ledgers.flatMap(read)
    val valid    = found.flatten
    val tampered = found.exists(_.isEmpty)
    val (started, seen) =
      if valid.nonEmpty then (valid.map(_._1).min, valid.map(_._2).max)
      else if tampered then (today.minusDays(Days), today)
      else (today, today)
    val now = Seq(today, seen, started).max
    ledgers.foreach(write(_, started, now))
    TrialState(started, now)

  /** `None`: no ledger at the path; `Some(None)`: one that was changed; `Some(Some((started, seen)))`. */
  private def read(path: Path): Option[Option[(LocalDate, LocalDate)]] =
    try
      if !Files.isRegularFile(path) then None
      else Some(decode(Files.readString(path, UTF_8).trim))
    catch case _: IOException => None

  private def write(path: Path, started: LocalDate, seen: LocalDate): Unit =
    try
      Option(path.getParent).foreach(Files.createDirectories(_))
      val temporary = path.resolveSibling(path.getFileName.toString + ".tmp")
      Files.writeString(temporary, encode(started, seen), UTF_8)
      try Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
      catch case _: AtomicMoveNotSupportedException => Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
    catch case _: IOException => ()

  private[licensing] def encode(started: LocalDate, seen: LocalDate): String =
    val body = s"$Version:${started.toEpochDay}:${seen.toEpochDay}"
    s"$body:${seal(body)}"

  private[licensing] def decode(text: String): Option[(LocalDate, LocalDate)] =
    text.split(':') match
      case Array(Version, started, seen, mac) if seal(s"$Version:$started:$seen") == mac =>
        try Some((LocalDate.ofEpochDay(started.toLong), LocalDate.ofEpochDay(seen.toLong)))
        catch case _: RuntimeException => None
      case _ => None

  private def seal(body: String): String =
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(Seal)
    mac.doFinal(body.getBytes(UTF_8)).map(b => f"${b & 0xff}%02x").mkString
