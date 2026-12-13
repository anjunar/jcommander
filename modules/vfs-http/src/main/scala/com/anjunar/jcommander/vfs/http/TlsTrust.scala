package com.anjunar.jcommander.vfs.http

import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.security.{KeyStore, MessageDigest}
import java.security.cert.{CertificateException, X509Certificate}
import java.util.Base64
import javax.net.ssl.*
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.{HostKeyDecision, HostKeyQuestion, Interaction}

/** Certificates the user trusted for servers whose certificate the system does not trust (a NAS with a self-signed
  * certificate, an internal CA), one line `host:port SHA256:…` each, next to `known_hosts` of SFTP.
  */
final class KnownCertificates(file: Path):
  private def key(host: String, port: Int): String = s"${host.toLowerCase(java.util.Locale.ROOT)}:$port"

  def lookup(host: String, port: Int): Option[String] = synchronized {
    lines().collectFirst { case (k, print) if k == key(host, port) => print }
  }

  def remember(host: String, port: Int, fingerprint: String): Unit = synchronized {
    val kept    = lines().filterNot(_._1 == key(host, port))
    val content = (kept :+ (key(host, port) -> fingerprint)).map((k, v) => s"$k $v").mkString("", "\n", "\n")
    Option(file.getParent).foreach(Files.createDirectories(_))
    val temporary = file.resolveSibling(file.getFileName.toString + ".tmp")
    Files.writeString(temporary, content, UTF_8)
    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
  }

  private def lines(): Vector[(String, String)] =
    if !Files.isRegularFile(file) then Vector.empty
    else
      Files.readAllLines(file, UTF_8).asScala.toVector.flatMap { line =>
        line.trim.split("\\s+") match
          case Array(k, v) if !k.startsWith("#") => Some(k -> v)
          case _                                  => None
      }

/** The TLS trust of one server (§4.4): the system's trust store with host name check, and where that fails because of
  * the certificate, the certificate the user accepted, by its SHA-256 fingerprint, as with SSH host keys. The question
  * is asked before the first request, on the calling (background) thread; the HTTP client then only compares.
  */
final class TlsTrust(known: KnownCertificates, interaction: Interaction, settings: HttpSettings):

  /** The context for connections to `host:port`. */
  def contextFor(host: String, port: Int)(using Cancel): SSLContext =
    TlsTrust.context(accepted(host, port).toSet)

  /** The fingerprint of the certificate the user accepted, `None` when the system trusts the server anyway. */
  private def accepted(host: String, port: Int)(using cancel: Cancel): Option[String] =
    try
      handshake(host, port, TlsTrust.context(Set.empty))
      None
    catch
      case e: SSLException if TlsTrust.certificateProblem(e) =>
        val chain       = capture(host, port)
        val fingerprint = TlsTrust.fingerprint(chain.head)
        known.lookup(host, port) match
          case Some(print) if print == fingerprint => Some(fingerprint)
          case previous =>
            cancel.check()
            val question = HostKeyQuestion(host, port, HostKeyQuestion.TlsCertificate, fingerprint, previous)
            val decision =
              try interaction.trustHostKey(question)
              catch case NonFatal(_) => HostKeyDecision.Reject
            decision match
              case HostKeyDecision.Reject => throw VfsException(VfsError.AuthFailed("certificate rejected"))
              case HostKeyDecision.AcceptOnce => Some(fingerprint)
              case HostKeyDecision.AcceptAndRemember =>
                try known.remember(host, port, fingerprint)
                catch case NonFatal(_) => ()
                Some(fingerprint)
      case e: VfsException => throw e
      case NonFatal(e) =>
        throw HttpSupport.failure(java.net.URI.create(s"https://${HttpSupport.authority(host, port, tls = true)}/"), host, e)

  /** The certificate chain of the server, read without trusting it. */
  private def capture(host: String, port: Int)(using Cancel): Vector[X509Certificate] =
    val recorder = new TlsTrust.Recorder
    val context  = SSLContext.getInstance("TLS")
    context.init(null, Array[TrustManager](recorder), null)
    try handshake(host, port, context, verifyHost = false)
    catch case e: SSLException if recorder.chain.nonEmpty => ()
    if recorder.chain.isEmpty then throw VfsException(VfsError.ConnectionLost(s"$host:$port sent no certificate"))
    recorder.chain

  private def handshake(host: String, port: Int, context: SSLContext, verifyHost: Boolean = true)(using Cancel): Unit =
    val plain = new Socket()
    val hook  = HttpSupport.onCancel(() => HttpSupport.closeQuietly(plain))
    try
      plain.connect(new InetSocketAddress(host, port), settings.connectTimeoutMillis)
      plain.setSoTimeout(settings.connectTimeoutMillis)
      val socket = context.getSocketFactory.createSocket(plain, host, port, true).asInstanceOf[SSLSocket]
      try
        if verifyHost then
          val parameters = socket.getSSLParameters
          parameters.setEndpointIdentificationAlgorithm("HTTPS")
          socket.setSSLParameters(parameters)
        socket.startHandshake()
      finally HttpSupport.closeQuietly(socket)
    catch
      case NonFatal(e) if summon[Cancel].isCancelled => throw VfsException(VfsError.Cancelled, e)
    finally
      hook.close()
      HttpSupport.closeQuietly(plain)

object TlsTrust:
  /** "SHA256:" and the Base64 of the digest of the certificate, as `ssh-keygen -l` writes key fingerprints. */
  def fingerprint(certificate: X509Certificate): String =
    "SHA256:" + Base64.getEncoder.withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded))

  /** Whether the handshake failed over the certificate (untrusted, expired, other name), not the connection. */
  def certificateProblem(error: Throwable): Boolean =
    Iterator.iterate(error)(_.getCause).takeWhile(_ != null).take(8).exists(_.isInstanceOf[CertificateException])

  private lazy val system: X509ExtendedTrustManager =
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    factory.init(null: KeyStore)
    factory.getTrustManagers.collectFirst { case manager: X509ExtendedTrustManager => manager }.get

  /** The system's trust, plus the certificates with these fingerprints. */
  def context(accepted: Set[String]): SSLContext =
    val context = SSLContext.getInstance("TLS")
    context.init(null, Array[TrustManager](new Pinning(system, accepted)), null)
    context

  private final class Pinning(system: X509ExtendedTrustManager, accepted: Set[String]) extends X509ExtendedTrustManager:
    private def orAccepted(chain: Array[X509Certificate])(check: => Unit): Unit =
      try check
      catch
        case e: CertificateException =>
          if chain == null || chain.isEmpty || !accepted.contains(fingerprint(chain(0))) then throw e

    override def checkServerTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit =
      orAccepted(chain)(system.checkServerTrusted(chain, authType, socket))
    override def checkServerTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit =
      orAccepted(chain)(system.checkServerTrusted(chain, authType, engine))
    override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit =
      orAccepted(chain)(system.checkServerTrusted(chain, authType))
    override def checkClientTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit =
      system.checkClientTrusted(chain, authType, socket)
    override def checkClientTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit =
      system.checkClientTrusted(chain, authType, engine)
    override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit =
      system.checkClientTrusted(chain, authType)
    override def getAcceptedIssuers: Array[X509Certificate] = system.getAcceptedIssuers

  /** Accepts any chain and keeps it, to show its fingerprint. */
  private final class Recorder extends X509ExtendedTrustManager:
    @volatile var chain: Vector[X509Certificate] = Vector.empty
    private def record(certificates: Array[X509Certificate]): Unit =
      if certificates != null then chain = certificates.toVector
    override def checkServerTrusted(c: Array[X509Certificate], authType: String, socket: Socket): Unit   = record(c)
    override def checkServerTrusted(c: Array[X509Certificate], authType: String, engine: SSLEngine): Unit = record(c)
    override def checkServerTrusted(c: Array[X509Certificate], authType: String): Unit                    = record(c)
    override def checkClientTrusted(c: Array[X509Certificate], authType: String, socket: Socket): Unit   = ()
    override def checkClientTrusted(c: Array[X509Certificate], authType: String, engine: SSLEngine): Unit = ()
    override def checkClientTrusted(c: Array[X509Certificate], authType: String): Unit                    = ()
    override def getAcceptedIssuers: Array[X509Certificate]                                               = Array.empty
