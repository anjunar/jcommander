package com.anjunar.jcommander.vfs.http

import java.io.FileInputStream
import java.net.InetSocketAddress
import java.nio.file.{Files, Path}
import java.security.KeyStore
import java.util.Comparator
import java.util.concurrent.Executors
import javax.net.ssl.{KeyManagerFactory, SSLContext}
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import com.sun.net.httpserver.{HttpExchange, HttpServer, HttpsConfigurator, HttpsServer}

import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.ScriptedInteraction

/** The vault of a test: secrets in memory. */
final class MemorySecretStore extends SecretStore:
  val values: mutable.Map[String, String] = mutable.Map.empty
  override def supported: Boolean = true
  override def load(key: String): Option[Array[Char]] = synchronized(values.get(key).map(_.toCharArray))
  override def store(key: String, secret: Array[Char]): Unit = synchronized(values.update(key, new String(secret)))
  override def remove(key: String): Unit = synchronized(values.remove(key))

/** Temp directories, the user's answers and the saved servers a provider needs. */
final class HttpFixture extends AutoCloseable:
  val base: Path   = Files.createTempDirectory("jc-http-test")
  val config: Path = Files.createDirectories(base.resolve("config"))
  val cache: Path  = Files.createDirectories(base.resolve("cache"))

  val interaction = new ScriptedInteraction
  val secrets     = new MemorySecretStore
  val profiles: mutable.Map[String, RemoteEndpoint] = mutable.Map.empty

  val directories: AppDirectories = new AppDirectories:
    override def configDirectory: Path = config
    override def cacheDirectory: Path  = cache

  val remoteProfiles: RemoteProfiles = new RemoteProfiles:
    override def find(id: String): Option[RemoteEndpoint] = profiles.synchronized(profiles.get(id))

  def profile(endpoint: RemoteEndpoint): Unit = profiles.synchronized(profiles(endpoint.id) = endpoint)

  def answer(secret: String, remember: Boolean = false): Unit =
    interaction.synchronized(interaction.secretAnswers.enqueue(SecretAnswer(secret.toCharArray, remember)))

  def settings: HttpSettings = HttpSettings(connectTimeoutMillis = 5000, requestTimeoutMillis = 20000, listBatchSize = 3)

  override def close(): Unit = HttpTestKit.deleteTree(base)

object HttpTestKit:
  def deleteTree(root: Path): Unit =
    if Files.exists(root) then
      Files.walk(root).sorted(Comparator.reverseOrder()).forEach(p =>
        try Files.deleteIfExists(p)
        catch case _: Exception => ()
      )

  /** A loopback HTTP server; `secure` serves HTTPS with the key store's certificate. */
  def server(handler: HttpExchange => Unit, secure: Option[SSLContext] = None): HttpServer =
    val address = new InetSocketAddress("127.0.0.1", 0)
    val server = secure match
      case Some(context) =>
        val https = HttpsServer.create(address, 0)
        https.setHttpsConfigurator(new HttpsConfigurator(context))
        https
      case None => HttpServer.create(address, 0)
    server.setExecutor(Executors.newCachedThreadPool())
    server.createContext("/", exchange =>
      try handler(exchange)
      catch
        case e: Throwable =>
          e.printStackTrace()
          try respond(exchange, 500, e.toString.getBytes)
          catch case _: Throwable => ()
      finally exchange.close()
    )
    server.start()
    server

  def respond(exchange: HttpExchange, status: Int, body: Array[Byte] = Array.emptyByteArray, headers: Seq[(String, String)] = Seq.empty): Unit =
    headers.foreach((k, v) => exchange.getResponseHeaders.add(k, v))
    val head = exchange.getRequestMethod == "HEAD"
    if head || status == 204 || status == 304 then
      exchange.sendResponseHeaders(status, -1)
    else if body.isEmpty then exchange.sendResponseHeaders(status, -1)
    else
      exchange.sendResponseHeaders(status, body.length.toLong)
      exchange.getResponseBody.write(body)

  def header(exchange: HttpExchange, name: String): Option[String] =
    Option(exchange.getRequestHeaders.getFirst(name))

  def headers(exchange: HttpExchange): Seq[(String, String)] =
    exchange.getRequestHeaders.asScala.toSeq.flatMap((k, vs) => vs.asScala.map(k -> _))

  /** A self-signed certificate for `localhost` and `127.0.0.1` in a PKCS#12 store, made with the JDK's `keytool`. */
  def selfSigned(dir: Path, name: String = "server", commonName: String = "localhost"): SSLContext =
    val store    = dir.resolve(s"$name.p12")
    val windows  = System.getProperty("os.name").toLowerCase.contains("win")
    val keytool  = Path.of(System.getProperty("java.home"), "bin", if windows then "keytool.exe" else "keytool")
    if !Files.exists(store) then
      val process = new ProcessBuilder(
        keytool.toString, "-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1",
        "-dname", s"CN=$commonName", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "3",
        "-keystore", store.toString, "-storetype", "PKCS12", "-storepass", "changeit", "-keypass", "changeit"
      ).redirectErrorStream(true).start()
      val output = new String(process.getInputStream.readAllBytes())
      if process.waitFor() != 0 then throw new IllegalStateException(s"keytool failed: $output")
    val keys = KeyStore.getInstance("PKCS12")
    val in   = new FileInputStream(store.toFile)
    try keys.load(in, "changeit".toCharArray)
    finally in.close()
    val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    factory.init(keys, "changeit".toCharArray)
    val context = SSLContext.getInstance("TLS")
    context.init(factory.getKeyManagers, null, null)
    context
