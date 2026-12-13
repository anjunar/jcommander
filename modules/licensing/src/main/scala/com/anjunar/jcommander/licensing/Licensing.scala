package com.anjunar.jcommander.licensing

import java.io.{IOException, InputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.security.{GeneralSecurityException, PublicKey}
import java.time.LocalDate
import java.util.Properties

/** Where a license came from: the stamp of a personal build or a key entered in the license dialog. */
enum LicenseSource:
  case Build, Key

/** Whether JCommander may be used, and why. */
enum LicenseStatus:
  case Licensed(license: License, source: LicenseSource)
  case Trial(daysLeft: Int, endsOn: LocalDate)
  case Expired(endedOn: LocalDate)

  /** Licensed or still in the trial; an expired trial asks for a license before anything else. */
  def usable: Boolean = this match
    case _: Expired => false
    case _          => true

/** The status and, unless licensed, why a stamp or stored key did not count. */
final case class LicenseCheck(status: LicenseStatus, problem: Option[LicenseProblem])

object LicenseCheck:
  /** Licensed by the stamp of the build, else by the stored key, else the trial. `trial` is only worked out when no
    * license counts.
    */
  def evaluate(
      stamp: Option[String],
      storedKey: Option[String],
      publicKey: Option[PublicKey],
      today: LocalDate,
      trial: => TrialState
  ): LicenseCheck =
    def license(text: String): Either[LicenseProblem, License] =
      publicKey
        .toRight(LicenseProblem.Invalid)
        .flatMap(LicenseKey.read(text, _))
        .flatMap(LicenseRules.check(_, today))
    val fromStamp = stamp.map(text => license(text).map(LicenseStatus.Licensed(_, LicenseSource.Build)))
    val fromKey   = storedKey.map(text => license(text).map(LicenseStatus.Licensed(_, LicenseSource.Key)))
    val tried     = (fromStamp ++ fromKey).toSeq
    tried.collectFirst { case Right(licensed) => licensed } match
      case Some(licensed) => LicenseCheck(licensed, None)
      case None =>
        val state  = trial
        val status = if state.over then LicenseStatus.Expired(state.endsOn) else LicenseStatus.Trial(state.daysLeft, state.endsOn)
        LicenseCheck(status, tried.collectFirst { case Left(problem) => problem })

/** The facts of this build, written by the build (`build.properties`, see build.sbt): version, commit and time. The
  * build ID tells every build apart by how it was compiled; the license dialog shows it.
  */
final case class BuildInfo(version: String, commit: String, built: String):
  def id: String = s"$version+$commit.$built"

object BuildInfo:
  lazy val current: BuildInfo =
    val values = Resources.properties("build.properties")
    def value(name: String) = Option(values.getProperty(name)).map(_.trim).filter(_.nonEmpty).getOrElse("unknown")
    BuildInfo(value("version"), value("commit"), value("built"))

/** What the build ships for licensing (`license.properties`): the shop's public key and the address where a license
  * is bought. Both may be empty while the shop does not exist; then no key counts and nothing can be bought.
  */
object LicenseConfig:
  private lazy val values = Resources.properties("license.properties")

  lazy val publicKey: Option[PublicKey] =
    Option(values.getProperty("publicKey")).map(_.trim).filter(_.nonEmpty).flatMap { encoded =>
      try Some(Ed25519.publicKey(encoded))
      catch case _: GeneralSecurityException | _: IllegalArgumentException => None
    }

  lazy val purchaseUrl: Option[String] =
    Option(values.getProperty("purchaseUrl")).map(_.trim).filter(_.nonEmpty)

private object Resources:
  def properties(name: String): Properties =
    val properties = new Properties
    val stream: InputStream | Null = classOf[BuildInfo].getResourceAsStream(name)
    if stream != null then
      try properties.load(new java.io.InputStreamReader(stream, UTF_8))
      catch case _: IOException => ()
      finally stream.close()
    properties
