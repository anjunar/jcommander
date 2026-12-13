package com.anjunar.jcommander.licensetool

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.{Files, LinkOption, Path, Paths, StandardCopyOption}
import java.security.{PrivateKey, SecureRandom}
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import com.anjunar.jcommander.licensing.{BuildStamp, Ed25519, License, LicenseConfig, LicenseKey, LicenseRules}

/** The seller's tool (§18), run from the repository with `sbt --server "licenseTool/run <command> …"`; never part of
  * JCommander itself.
  *
  * {{{
  * keygen [--dir <folder>] [--install]       new key pair; the private key stays in <folder> (~/.jcommander-license)
  * issue --name <name> [--email <mail>] [--id <id>] [--expires <yyyy-mm-dd>] [--key <private.key>]
  *                                           prints a license key
  * personalize --name … [--email …] [--id …] [--expires …] [--key …] [--image <folder>] [--out <folder>]
  *                                           copies the native image, stamps the buyer's license into its executable
  * inspect <file>                            whom an executable was built for, and which build it is
  * }}}
  */
object LicenseTool:
  private val defaultFolder = Paths.get(System.getProperty("user.home"), ".jcommander-license")

  def main(args: Array[String]): Unit =
    val exit =
      try
        args.toList match
          case "keygen" :: rest      => keygen(Options(rest)); 0
          case "issue" :: rest       => println(issue(Options(rest))._2); 0
          case "personalize" :: rest => personalize(Options(rest)); 0
          case "inspect" :: file :: Nil => inspect(Paths.get(file))
          case _ =>
            System.err.println(usage)
            2
      catch
        case failure: IllegalArgumentException =>
          System.err.println(failure.getMessage)
          2
        case NonFatal(failure) =>
          System.err.println(s"Failed: $failure")
          1
    System.exit(exit)

  private val usage =
    """Usage:
      |  keygen [--dir <folder>] [--install]
      |  issue --name <name> [--email <mail>] [--id <id>] [--expires <yyyy-mm-dd>] [--key <private.key>]
      |  personalize --name <name> [--email …] [--id …] [--expires …] [--key …] [--image <folder>] [--out <folder>]
      |  inspect <executable>""".stripMargin

  /** `--name value` pairs and bare flags. */
  private final case class Options(values: Map[String, String], flags: Set[String]):
    def get(name: String): Option[String] = values.get(name).map(_.trim).filter(_.nonEmpty)
    def required(name: String): String = get(name).getOrElse(throw new IllegalArgumentException(s"--$name is missing\n$usage"))

  private object Options:
    def apply(args: List[String]): Options =
      def loop(rest: List[String], values: Map[String, String], flags: Set[String]): Options = rest match
        case s"--$name" :: value :: tail if !value.startsWith("--") => loop(tail, values + (name -> value), flags)
        case s"--$name" :: tail                                     => loop(tail, values, flags + name)
        case other :: _ => throw new IllegalArgumentException(s"Unexpected argument: $other\n$usage")
        case Nil        => new Options(values, flags)
      loop(args, Map.empty, Set.empty)

  // --- keygen ---------------------------------------------------------------------------------------------------

  private def keygen(options: Options): Unit =
    val folder  = options.get("dir").map(Paths.get(_)).getOrElse(defaultFolder)
    val secret  = folder.resolve("private.key")
    val public  = folder.resolve("public.key")
    if Files.exists(secret) then
      throw new IllegalArgumentException(
        s"$secret exists already. Keys issued with it stop working with a new pair: move it away yourself first."
      )
    val pair = Ed25519.generate()
    Files.createDirectories(folder)
    Files.writeString(secret, Ed25519.encode(pair.getPrivate) + "\n", UTF_8)
    Files.writeString(public, Ed25519.encode(pair.getPublic) + "\n", UTF_8)
    restrict(secret)
    println(s"Private key: $secret  (keep it safe and out of the repository; whoever has it can issue licenses)")
    println(s"Public key:  ${Ed25519.encode(pair.getPublic)}")
    if options.flags.contains("install") then
      val properties = Option(System.getProperty("jcommander.licenseProperties")).map(Paths.get(_))
        .getOrElse(throw new IllegalArgumentException("--install needs -Djcommander.licenseProperties (set by build.sbt)"))
      val lines = Files.readAllLines(properties, UTF_8).asScala.map { line =>
        if line.startsWith("publicKey=") then s"publicKey=${Ed25519.encode(pair.getPublic)}" else line
      }
      Files.writeString(properties, lines.mkString("", "\n", "\n"), UTF_8)
      println(s"Written to $properties: rebuild JCommander so that it knows the new key.")

  /** Only the owner may read the private key, where the file system knows owners (POSIX). */
  private def restrict(file: Path): Unit =
    try Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
    catch case _: UnsupportedOperationException => ()

  // --- issue ------------------------------------------------------------------------------------------------------

  private def privateKey(options: Options): PrivateKey =
    val file = options.get("key").map(Paths.get(_))
      .orElse(sys.env.get("JCOMMANDER_LICENSE_KEY").filter(_.nonEmpty).map(Paths.get(_)))
      .getOrElse(defaultFolder.resolve("private.key"))
    if !Files.isRegularFile(file) then throw new IllegalArgumentException(s"No private key at $file: run keygen first")
    Ed25519.privateKey(Files.readString(file, UTF_8))

  private def issue(options: Options): (License, String) =
    val license = License(
      id = options.get("id").getOrElse(newId()),
      name = options.required("name"),
      email = options.get("email").getOrElse(""),
      issued = LocalDate.now(),
      expires = options.get("expires").map(LocalDate.parse)
    )
    val key = LicenseKey.sign(license, privateKey(options))
    // The key must open this very build; a mismatch means the build carries another public key.
    LicenseConfig.publicKey match
      case Some(public) if LicenseKey.read(key, public).isRight => ()
      case Some(_) => System.err.println("Warning: the public key of this build does not match the private key used.")
      case None    => System.err.println("Warning: this build has no public key yet (keygen --install).")
    (license, key)

  /** `JC-20261208-7KQ2MX`: the day and six random letters and digits, easy to read out on the phone. */
  private def newId(): String =
    val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    val random   = new SecureRandom
    val suffix   = (1 to 6).map(_ => alphabet(random.nextInt(alphabet.length))).mkString
    s"JC-${LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE)}-$suffix"

  // --- personalize ----------------------------------------------------------------------------------------------------

  private def personalize(options: Options): Unit =
    val image = options.get("image").map(Paths.get(_)).getOrElse(Paths.get("target", "native-image"))
    val executable = Seq("JCommander.exe", "JCommander").map(image.resolve).find(Files.isRegularFile(_))
      .getOrElse(throw new IllegalArgumentException(s"No JCommander executable in $image: build it with sbt nativeImage"))
    val (license, key) = issue(options)
    val out    = options.get("out").map(Paths.get(_)).getOrElse(Paths.get("target", "customers")).resolve(license.id)
    val copy   = out.resolve("image")
    if Files.exists(out) then throw new IllegalArgumentException(s"$out exists already")
    Files.createDirectories(copy)
    Files.list(image).iterator().asScala.filter(Files.isRegularFile(_, LinkOption.NOFOLLOW_LINKS)).foreach { file =>
      Files.copy(file, copy.resolve(file.getFileName), StandardCopyOption.COPY_ATTRIBUTES)
    }
    val stamped = copy.resolve(executable.getFileName)
    BuildStamp.stamp(stamped, key)
    Files.writeString(
      out.resolve("license.txt"),
      Seq(
        s"License number: ${license.id}",
        s"Licensed to:    ${license.name}",
        s"E-mail:         ${license.email}",
        s"Issued:         ${license.issued}",
        s"Expires:        ${license.expires.fold("never")(_.toString)}",
        "",
        "License key:",
        key,
        ""
      ).mkString("\n"),
      UTF_8
    )
    println(s"Personal build of ${license.name} (${license.id}): $stamped")
    println(s"License key and details: ${out.resolve("license.txt")}")

  // --- inspect --------------------------------------------------------------------------------------------------------

  private def inspect(file: Path): Int =
    if !Files.isRegularFile(file) then throw new IllegalArgumentException(s"No file at $file")
    buildOf(file) match
      case Some(build) => println(s"Build:    $build")
      case None        => println("Build:    not found")
    BuildStamp.read(file) match
      case None =>
        println("Stamp:    none (a general build, the trial)")
        0
      case Some(key) =>
        val verdict = LicenseConfig.publicKey.toRight("this build of the tool has no public key")
          .flatMap(public => LicenseKey.read(key, public).left.map(_ => "signature does not fit: forged or another key pair"))
        verdict match
          case Right(license) =>
            println(s"Stamp:    licensed to ${license.name} <${license.email}>, license ${license.id}, issued ${license.issued}")
            license.expires.foreach(last => println(s"Expires:  $last"))
            if LicenseRules.revoked.contains(license.id) then println("Revoked:  yes")
            0
          case Left(reason) =>
            println(s"Stamp:    present but not valid ($reason)")
            println(s"Key:      $key")
            3

  /** The build ID in an executable: the `build.properties` of the licensing module it carries as a resource. */
  private def buildOf(file: Path): Option[String] =
    val text  = new String(Files.readAllBytes(file), ISO_8859_1)
    val at    = text.indexOf("\ncommit=")
    if at < 0 then None
    else
      val start = text.lastIndexOf("version=", at)
      val end   = text.indexOf('\n', text.indexOf("\nbuilt=", at) + 1)
      Option.when(start >= 0 && end > start && end - start < 200)(text.substring(start, end).trim.replace('\n', ' '))
