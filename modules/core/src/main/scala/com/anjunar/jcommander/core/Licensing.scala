package com.anjunar.jcommander.core

import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{AtomicMoveNotSupportedException, Files, Path, Paths, StandardCopyOption}
import java.time.LocalDate
import java.util.Locale

import com.anjunar.jcommander.licensing.{
  BuildInfo,
  BuildStamp,
  License,
  LicenseCheck,
  LicenseConfig,
  LicenseKey,
  LicenseProblem,
  LicenseRules,
  LicenseSource,
  LicenseStatus,
  Trial
}
import com.anjunar.jcommander.spi.NativeImage
import com.anjunar.jcommander.state.StartupConfig
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty}
import com.anjunar.scalaee.reflection.annotation.reflect

/** Trial and license of this installation (§18): what the stamp of the build, the stored key and the trial ledgers
  * say, worked out on first use.
  */
@reflect
trait LicenseService:
  /** Licensed, in the trial or with the trial over. */
  def status: ReadOnlyProperty[LicenseStatus]

  /** Unless licensed: why a stamp or a stored key did not count. */
  def problem: ReadOnlyProperty[Option[LicenseProblem]]

  def build: BuildInfo

  /** The page where a license is bought, if the build names one. */
  def purchaseUrl: Option[String]

  /** Checks a key the user entered and, if it counts, stores it and licenses JCommander with it. */
  def activate(text: String): Either[LicenseProblem, License]

/** Where the license of the user account lives. The places do not follow `--config`: another configuration file must
  * not start another trial.
  */
final case class LicensePlaces(licenseFile: Path, ledgers: Seq[Path], stampedExecutable: Option[Path])

object LicensePlaces:
  /** `-Djcommander.licenseHome` puts everything into one folder, for tests and `sbt run`; the native image ignores
    * it, so that it is no way to a new trial.
    */
  def forUser(): LicensePlaces =
    Option(System.getProperty("jcommander.licenseHome")).filter(_.nonEmpty && !NativeImage.running) match
      case Some(home) =>
        val folder = Paths.get(home)
        LicensePlaces(
          folder.resolve("license.key"),
          Seq(folder.resolve("config").resolve("trial.dat"), folder.resolve("data").resolve("trial.dat")),
          Option(System.getProperty("jcommander.licenseStamp")).filter(_.nonEmpty).map(Paths.get(_))
        )
      case None =>
        val config = StartupConfig.defaultConfigPath()
        LicensePlaces(
          config.resolveSibling("license.key"),
          Seq(config.resolveSibling("trial.dat"), dataDirectory().resolve("trial.dat")),
          if NativeImage.running then BuildStamp.ownExecutable else None
        )

  /** A second folder of the user's, apart from the configuration: local application data. */
  private def dataDirectory(): Path =
    val os   = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
    val home = Paths.get(System.getProperty("user.home", "."))
    if os.startsWith("windows") then
      Option(System.getenv("LOCALAPPDATA")).filter(_.nonEmpty).map(Paths.get(_))
        .getOrElse(home.resolve("AppData").resolve("Local")).resolve("JCommander")
    else if os.startsWith("mac") || os.startsWith("darwin") then
      home.resolve("Library").resolve("Preferences").resolve("JCommander")
    else
      Option(System.getenv("XDG_DATA_HOME")).filter(_.nonEmpty).map(Paths.get(_))
        .getOrElse(home.resolve(".local").resolve("share")).resolve("jcommander")

@Singleton
class DefaultLicenseService extends LicenseService:
  private val logger = System.getLogger(getClass.getName)
  private lazy val places = LicensePlaces.forUser()

  // Worked out on first use, not when the container starts: tests that never ask leave the ledgers alone.
  private lazy val state: (Property[LicenseStatus], Property[Option[LicenseProblem]]) =
    val result = evaluate()
    (Property(result.status), Property(result.problem))

  override def status: ReadOnlyProperty[LicenseStatus] = state._1

  override def problem: ReadOnlyProperty[Option[LicenseProblem]] = state._2

  override def build: BuildInfo = BuildInfo.current

  override def purchaseUrl: Option[String] = LicenseConfig.purchaseUrl

  override def activate(text: String): Either[LicenseProblem, License] =
    val key = LicenseKey.normalize(text)
    val result =
      LicenseConfig.publicKey
        .toRight(LicenseProblem.Invalid)
        .flatMap(LicenseKey.read(key, _))
        .flatMap(LicenseRules.check(_, LocalDate.now()))
    result.foreach { license =>
      store(key)
      Property.batch {
        state._1.set(LicenseStatus.Licensed(license, LicenseSource.Key))
        state._2.set(None)
      }
    }
    result

  private def evaluate(): LicenseCheck =
    val today = LocalDate.now()
    LicenseCheck.evaluate(
      stamp = places.stampedExecutable.flatMap(BuildStamp.read),
      storedKey = readKey(places.licenseFile),
      publicKey = LicenseConfig.publicKey,
      today = today,
      trial = Trial.evaluate(places.ledgers, today)
    )

  private def readKey(file: Path): Option[String] =
    try Option.when(Files.isRegularFile(file))(Files.readString(file, UTF_8)).map(_.trim).filter(_.nonEmpty)
    catch
      case error: IOException =>
        logger.log(System.Logger.Level.WARNING, s"License key $file cannot be read: $error")
        None

  /** Writes the key atomically; an [[IOException]] reaches the dialog, which says so. */
  private def store(key: String): Unit =
    val file = places.licenseFile
    Option(file.getParent).foreach(Files.createDirectories(_))
    val temporary = file.resolveSibling(file.getFileName.toString + ".tmp")
    Files.writeString(temporary, key + System.lineSeparator(), UTF_8)
    try Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    catch case _: AtomicMoveNotSupportedException => Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)

/** UI port of the license dialog (§18). */
@reflect
trait LicenseDialog:
  /** Shows the license and takes a key. `required` (the trial is over): closing it without a license that counts
    * ends JCommander. Returns whether JCommander may be used afterwards.
    */
  def open(required: Boolean): Boolean

@Singleton
class LicenseCommands(service: LicenseService, dialog: LicenseDialog) extends CommandSet:

  @Command("app.license")
  def showLicense(workspace: Workspace): Unit =
    dialog.open(required = false)

  /** At start, after the window opened: with the trial over, nothing works before a license is entered. */
  def checkOnStartup(workspace: Workspace): Unit =
    if !service.status.get.usable && !dialog.open(required = true) then workspace.requestQuit()
