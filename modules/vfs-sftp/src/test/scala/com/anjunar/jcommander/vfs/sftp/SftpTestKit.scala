package com.anjunar.jcommander.vfs.sftp

import java.nio.file.{Files, Path}
import java.security.{KeyPair, KeyPairGenerator, PublicKey}
import java.util.Comparator
import scala.collection.mutable

import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.sftp.server.SftpSubsystemFactory

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.ScriptedInteraction

/** Embedded MINA SSHD with an SFTP subsystem rooted in a temp directory. */
final class TestSftpServer(root: Path, initialHostKey: KeyPair) extends AutoCloseable:
  @volatile var password: String                    = "secret"
  @volatile var authorizedKey: Option[Array[Byte]] = None

  private val sshd = SshServer.setUpDefaultServer()
  sshd.setHost("127.0.0.1")
  sshd.setPort(0)
  sshd.setKeyPairProvider(KeyPairProvider.wrap(initialHostKey))
  sshd.setPasswordAuthenticator(new PasswordAuthenticator:
    override def authenticate(user: String, pw: String, session: org.apache.sshd.server.session.ServerSession): Boolean =
      user == "tester" && pw == password
  )
  sshd.setPublickeyAuthenticator(new PublickeyAuthenticator:
    override def authenticate(user: String, key: PublicKey, session: org.apache.sshd.server.session.ServerSession): Boolean =
      user == "tester" && authorizedKey.exists(blob => java.util.Arrays.equals(TestSftpServer.blob(key), blob))
  )
  sshd.setSubsystemFactories(java.util.List.of(new SftpSubsystemFactory()))
  sshd.setFileSystemFactory(new VirtualFileSystemFactory(root))
  sshd.start()

  def port: Int = sshd.getPort

  def setHostKey(keyPair: KeyPair): Unit = sshd.setKeyPairProvider(KeyPairProvider.wrap(keyPair))

  /** Closes every SSH session on the server side, simulating a dropped connection. */
  def dropSessions(): Unit =
    sshd.getActiveSessions.forEach(s => s.close(true))
    val deadline = System.currentTimeMillis() + 5000
    while !sshd.getActiveSessions.isEmpty && System.currentTimeMillis() < deadline do Thread.sleep(20)

  def activeSessions: Int = sshd.getActiveSessions.size()

  override def close(): Unit = if sshd.isStarted then sshd.stop(false)

object TestSftpServer:
  // MINA's NIO2 acceptor on Windows reports a harmless "Executor has been shut down" from a JDK
  // thread after stop(); keep the test log readable.
  private val previousHandler = Thread.getDefaultUncaughtExceptionHandler
  Thread.setDefaultUncaughtExceptionHandler { (thread, error) =>
    val harmless = error.isInstanceOf[IllegalStateException] &&
      Option(error.getMessage).exists(_.contains("Executor has been shut down"))
    if !harmless then
      if previousHandler != null then previousHandler.uncaughtException(thread, error)
      else error.printStackTrace()
  }

  def newHostKey(): KeyPair =
    val gen = KeyPairGenerator.getInstance("EC")
    gen.initialize(256)
    gen.generateKeyPair()

  def blob(key: PublicKey): Array[Byte] =
    val buffer = new ByteArrayBuffer()
    buffer.putRawPublicKey(key)
    buffer.getCompactData

final class MemorySecretStore(var supported: Boolean = true) extends SecretStore:
  val values: mutable.Map[String, String] = mutable.Map.empty
  val removed: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty

  override def load(key: String): Option[Array[Char]] = synchronized(values.get(key).map(_.toCharArray))
  override def store(key: String, secret: Array[Char]): Unit = synchronized(values.update(key, new String(secret)))
  override def remove(key: String): Unit = synchronized {
    removed += key
    values.remove(key)
  }

/** One server, temp directories and fakes for the ports the provider needs. */
final class SftpFixture extends AutoCloseable:
  val base: Path       = Files.createTempDirectory("jc-sftp-test")
  val root: Path       = Files.createDirectories(base.resolve("root"))
  val config: Path     = Files.createDirectories(base.resolve("config"))
  val userSsh: Path    = Files.createDirectories(base.resolve("user-ssh"))
  val hostKey: KeyPair = TestSftpServer.newHostKey()
  val server           = new TestSftpServer(root, hostKey)

  val interaction = new ScriptedInteraction
  val secrets     = new MemorySecretStore()
  val profiles: mutable.Map[String, RemoteEndpoint] = mutable.Map.empty

  val directories: AppDirectories = new AppDirectories:
    override def configDirectory: Path = config
    override def cacheDirectory: Path  = base

  val remoteProfiles: RemoteProfiles = new RemoteProfiles:
    override def find(id: String): Option[RemoteEndpoint] = profiles.synchronized(profiles.get(id))

  def provider(): SftpVfsProvider =
    val p = new SftpVfsProvider(remoteProfiles, interaction, secrets, directories)
    p.settings = SftpSettings(
      userSshDirectory = userSsh,
      connectTimeoutMillis = 10000,
      serverAliveIntervalMillis = 5000,
      serverAliveCountMax = 2
    )
    p

  def passwordProfile(id: String = "pw", directory: Option[String] = None): RootRef =
    profiles.synchronized(profiles(id) = RemoteEndpoint(id, "127.0.0.1", server.port, "tester", RemoteAuth.Password, directory = directory))
    RootRef.Remote("sftp", id)

  def keyProfile(id: String, keyFile: Option[String]): RootRef =
    profiles.synchronized(profiles(id) = RemoteEndpoint(id, "127.0.0.1", server.port, "tester", RemoteAuth.Key, keyFile = keyFile))
    RootRef.Remote("sftp", id)

  def answer(secret: String, remember: Boolean = false): Unit =
    interaction.synchronized(interaction.secretAnswers.enqueue(SecretAnswer(secret.toCharArray, remember)))

  def appKnownHosts: Path = config.resolve("known_hosts")

  override def close(): Unit =
    try server.close()
    finally
      Files.walk(base).sorted(Comparator.reverseOrder()).forEach(p =>
        try Files.deleteIfExists(p)
        catch case _: Exception => ()
      )
