package com.anjunar.jcommander.licensing

import java.nio.charset.StandardCharsets.{US_ASCII, UTF_8}
import java.security.{GeneralSecurityException, Key, KeyFactory, KeyPair, KeyPairGenerator, PrivateKey, PublicKey, Signature}
import java.security.spec.{PKCS8EncodedKeySpec, X509EncodedKeySpec}
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.Base64

/** A license of JCommander: whom it was sold to, when, and until when it holds (none: for ever). The `id` is the
  * shop's number of the purchase; it names the license in the shop, in support and in [[LicenseRules.revoked]].
  */
final case class License(
    id: String,
    name: String,
    email: String,
    issued: LocalDate,
    expires: Option[LocalDate] = None
)

/** Why a license key does not unlock JCommander. */
enum LicenseProblem:
  /** No license key at all, or one whose signature does not fit: mistyped, changed or forged. */
  case Invalid

  /** The license held until `on`. */
  case Expired(on: LocalDate)

  /** The license was refunded or passed on, and a later release stopped it. */
  case Revoked

/** Ed25519 keys and signatures through the JDK (SunEC), which the native image carries (§13 "Native Image"). The
  * shop holds the private key; the application only knows the public one.
  */
object Ed25519:
  private val Algorithm = "Ed25519"

  def generate(): KeyPair = KeyPairGenerator.getInstance(Algorithm).generateKeyPair()

  /** A public key in its X.509 form, Base64 encoded, as [[encode]] writes it. */
  def publicKey(base64: String): PublicKey =
    KeyFactory.getInstance(Algorithm).generatePublic(new X509EncodedKeySpec(Base64.getDecoder.decode(base64.trim)))

  /** A private key in its PKCS #8 form, Base64 encoded, as [[encode]] writes it. */
  def privateKey(base64: String): PrivateKey =
    KeyFactory.getInstance(Algorithm).generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder.decode(base64.trim)))

  def encode(key: Key): String = Base64.getEncoder.encodeToString(key.getEncoded)

  def sign(data: Array[Byte], key: PrivateKey): Array[Byte] =
    val signature = Signature.getInstance(Algorithm)
    signature.initSign(key)
    signature.update(data)
    signature.sign()

  def verify(data: Array[Byte], signed: Array[Byte], key: PublicKey): Boolean =
    try
      val signature = Signature.getInstance(Algorithm)
      signature.initVerify(key)
      signature.update(data)
      signature.verify(signed)
    catch case _: GeneralSecurityException => false

/** The text form of a license, the license key: `JC1.<payload>.<signature>`, both parts Base64url without padding.
  * The payload is UTF-8 text, one `name=value` per line (`product`, `id`, `name`, `email`, `issued`, `expires`); the
  * Ed25519 signature covers the ASCII text `JC1.<payload>`. White space in a key does not count, so that a key broken
  * over several lines of an e-mail still reads.
  *
  * The shop (Anjunar Stack) issues keys in this form; ARCHITECTURE.md §18 describes it for that side.
  */
object LicenseKey:
  val Prefix  = "JC1."
  val Product = "JCommander"

  private val encoder = Base64.getUrlEncoder.withoutPadding()
  private val decoder = Base64.getUrlDecoder

  /** The key of `license`, signed with the shop's private key. */
  def sign(license: License, key: PrivateKey): String =
    val signed = Prefix + encoder.encodeToString(payload(license).getBytes(UTF_8))
    signed + "." + encoder.encodeToString(Ed25519.sign(signed.getBytes(US_ASCII), key))

  /** The license `text` stands for, if its signature fits `key`. Neither expiry nor revocation count here: see
    * [[LicenseRules.check]].
    */
  def read(text: String, key: PublicKey): Either[LicenseProblem, License] =
    val compact = normalize(text)
    if !compact.startsWith(Prefix) then Left(LicenseProblem.Invalid)
    else
      compact.drop(Prefix.length).split('.') match
        case Array(body, signature) =>
          val verified =
            try Ed25519.verify((Prefix + body).getBytes(US_ASCII), decoder.decode(signature), key)
            catch case _: IllegalArgumentException => false
          if !verified then Left(LicenseProblem.Invalid)
          else parse(new String(decoder.decode(body), UTF_8)).toRight(LicenseProblem.Invalid)
        case _ => Left(LicenseProblem.Invalid)

  /** `text` without white space: how a pasted key is compared and stored. */
  def normalize(text: String): String = text.filterNot(_.isWhitespace)

  private def payload(license: License): String =
    val fields =
      Seq(
        "product" -> Product,
        "id"      -> license.id,
        "name"    -> license.name,
        "email"   -> license.email,
        "issued"  -> license.issued.toString
      ) ++ license.expires.map(date => "expires" -> date.toString)
    fields.foreach { (field, value) =>
      require(!value.exists(c => c == '\n' || c == '\r'), s"The $field of a license is one line")
    }
    require(license.id.trim.nonEmpty && license.name.trim.nonEmpty, "A license needs an id and a name")
    fields.map((field, value) => s"$field=${value.trim}").mkString("\n")

  /** Fields this version does not know make the key invalid: a later key may restrict more (a device, a version), and
    * an older JCommander must not take it as unrestricted.
    */
  private val Known = Set("product", "id", "name", "email", "issued", "expires")

  private def parse(text: String): Option[License] =
    val fields = text.split('\n').toSeq.filter(_.nonEmpty).map { line =>
      val at = line.indexOf('=')
      if at <= 0 then ("", "") else (line.take(at), line.drop(at + 1))
    }
    val values = fields.toMap
    def date(raw: String): Option[LocalDate] =
      try Some(LocalDate.parse(raw))
      catch case _: DateTimeParseException => None
    // Some(None): no end; None: an end that is no date.
    val expires = values.get("expires").fold[Option[Option[LocalDate]]](Some(None))(raw => date(raw).map(Some(_)))
    if fields.exists((field, _) => !Known.contains(field)) || values.size != fields.size then None
    else
      for
        _      <- values.get("product").filter(_ == Product)
        id     <- values.get("id").filter(_.nonEmpty)
        name   <- values.get("name").filter(_.nonEmpty)
        issued <- values.get("issued").flatMap(date)
        end    <- expires
      yield License(id, name, values.getOrElse("email", ""), issued, end)

/** What makes a correctly signed license count on a given day. */
object LicenseRules:
  /** IDs of licenses that were refunded or leaked. A release lists them here so that their keys and personal builds
    * stop working from then on.
    */
  val revoked: Set[String] = Set.empty

  def check(license: License, today: LocalDate, revoked: Set[String] = revoked): Either[LicenseProblem, License] =
    if revoked.contains(license.id) then Left(LicenseProblem.Revoked)
    else
      license.expires match
        case Some(last) if today.isAfter(last) => Left(LicenseProblem.Expired(last))
        case _                                 => Right(license)
