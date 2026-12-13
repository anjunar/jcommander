package com.anjunar.jcommander.vfs.sftp

import java.nio.file.{Files, Path, Paths}
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import scala.collection.mutable
import scala.util.control.NonFatal

import com.jcraft.jsch.*

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*

/** Collaborators of a connection, injected into the provider. */
private[sftp] final case class SftpContext(
    interaction: Interaction,
    secrets: SecretStore,
    knownHosts: KnownHostsFiles,
    settings: SftpSettings
)

/** One held SSH connection of a session (§4.3) plus a small pool of SFTP channels.
  *
  * `ChannelSftp` is not thread-safe, so every operation leases a channel exclusively; streams keep
  * their lease until closed. The pool grows up to `maxChannels`; further callers wait (cancellable).
  * When the connection dropped, the next lease reconnects transparently, using the credentials of
  * the first successful login kept in memory, so the user is normally not asked again.
  */
private[sftp] final class SftpConnection(val endpoint: RemoteEndpoint, ctx: SftpContext):
  import SftpConnection.*

  private val port: Int    = if endpoint.port > 0 then endpoint.port else 22
  private val connectLock  = new AnyRef
  private val poolLock    = new AnyRef
  private val acceptedOnce = ConcurrentHashMap.newKeySet[String]()

  @volatile private var session: Session | Null = null
  @volatile private var generation: Long        = 0L
  @volatile private var closed: Boolean         = false

  private val idle    = mutable.ArrayDeque.empty[Lease]
  private var leased  = 0
  private var cachedSecret: Option[Array[Char]] = None

  final class Lease(val channel: ChannelSftp, val generation: Long):
    def alive: Boolean = channel.isConnected && !channel.isClosed && sessionAlive(generation)

  private def sessionAlive(gen: Long): Boolean =
    val s = session
    s != null && gen == generation && s.isConnected

  def isOpen: Boolean = !closed

  // --- connection ---

  /** Connects if there is no live SSH session (first open or after a drop). */
  def ensureConnected()(using Cancel): Unit = connectLock.synchronized {
    summon[Cancel].check()
    if closed then throw VfsException(VfsError.ConnectionLost("session closed"))
    val current = session
    if current == null || !current.isConnected then
      if current != null then
        try current.disconnect()
        catch case NonFatal(_) => ()
      val fresh = establish()
      poolLock.synchronized {
        generation += 1
        session = fresh
      }
  }

  /** Drops the SSH session of `gen` so the next lease reconnects. */
  def invalidate(gen: Long): Unit = connectLock.synchronized {
    if gen == generation then
      val s = session
      if s != null then
        try s.disconnect()
        catch case NonFatal(_) => ()
  }

  private def establish()(using Cancel): Session =
    val jsch     = new JSch()
    val verifier = new VerifyingHostKeyRepository(ctx.knownHosts, ctx.interaction, endpoint.host, port, acceptedOnce)
    val prompter = endpoint.auth match
      case RemoteAuth.Password => new SecretPrompter(SecretKind.Password, s"sftp:${endpoint.id}")
      case RemoteAuth.Key      => new SecretPrompter(SecretKind.KeyPassphrase, s"sftp:${endpoint.id}:passphrase")
      case RemoteAuth.Agent    => new SecretPrompter(SecretKind.Password, "", disabled = true)

    val preferred = endpoint.auth match
      case RemoteAuth.Password => "password,keyboard-interactive"
      case RemoteAuth.Key      =>
        addKeyIdentities(jsch)
        "publickey"
      case RemoteAuth.Agent =>
        val connector = agentConnector().getOrElse(throw VfsException(VfsError.AuthFailed("agent unavailable")))
        jsch.setIdentityRepository(new AgentIdentityRepository(connector))
        "publickey"

    val s =
      try jsch.getSession(endpoint.user, endpoint.host, port)
      catch case e: JSchException => throw VfsException(VfsError.ConnectionLost(SftpSupport.message(e)), e)
    s.setHostKeyRepository(verifier)
    s.setUserInfo(prompter)
    s.setConfig("StrictHostKeyChecking", "yes")
    s.setConfig("PreferredAuthentications", preferred)
    s.setDaemonThread(true)
    s.setServerAliveInterval(ctx.settings.serverAliveIntervalMillis)
    s.setServerAliveCountMax(ctx.settings.serverAliveCountMax)

    val hook = SftpSupport.onCancel(() => s.disconnect())
    try
      s.connect(ctx.settings.connectTimeoutMillis)
      prompter.succeeded()
      s
    catch
      case NonFatal(e) =>
        try s.disconnect()
        catch case NonFatal(_) => ()
        throw translateConnectFailure(e, verifier, prompter)
    finally hook.close()

  private def translateConnectFailure(e: Throwable, verifier: VerifyingHostKeyRepository, prompter: SecretPrompter)(using
      Cancel
  ): VfsException =
    val where = s"${endpoint.host}:$port"
    if summon[Cancel].isCancelled then VfsException(VfsError.Cancelled, e)
    else if verifier.rejected then VfsException(VfsError.AuthFailed("host key rejected"), e)
    else if prompter.cancelled then VfsException(VfsError.Cancelled, e)
    else if prompter.exhausted then
      val what = if prompter.kind == SecretKind.Password then "password rejected" else "passphrase rejected"
      VfsException(VfsError.AuthFailed(what), e)
    else
      e match
        case v: VfsException                    => v
        case r: JSchRevokedHostKeyException     => VfsException(VfsError.AuthFailed("host key revoked"), r)
        case h: JSchHostKeyException            => VfsException(VfsError.AuthFailed("host key rejected"), h)
        case j: JSchException if Option(j.getMessage).exists(_.startsWith("Auth")) =>
          val detail = endpoint.auth match
            case RemoteAuth.Password => "password rejected"
            case RemoteAuth.Key      => "public key rejected"
            case RemoteAuth.Agent    => "no agent key accepted"
          VfsException(VfsError.AuthFailed(detail), j)
        case j: JSchException =>
          val cause = Option(j.getCause).map(SftpSupport.message).map(c => s" ($c)").getOrElse("")
          VfsException(VfsError.ConnectionLost(s"cannot connect to $where: ${SftpSupport.message(j)}$cause"), j)
        case other =>
          VfsException(VfsError.ConnectionLost(s"cannot connect to $where: ${SftpSupport.message(other)}"), other)

  private def expandHome(raw: String): Path =
    val home = System.getProperty("user.home", ".")
    if raw == "~" then Paths.get(home)
    else if raw.startsWith("~/") || raw.startsWith("~\\") then Paths.get(home, raw.substring(2))
    else Paths.get(raw)

  private def addKeyIdentities(jsch: JSch): Unit =
    val candidates = endpoint.keyFile.map(_.trim).filter(_.nonEmpty) match
      case Some(file) =>
        val path = expandHome(file)
        if !Files.isRegularFile(path) then throw VfsException(VfsError.AuthFailed(s"key file not found: $file"))
        Seq(path)
      case None =>
        DefaultKeyNames.map(ctx.settings.userSshDirectory.resolve).filter(Files.isRegularFile(_))
    if candidates.isEmpty then throw VfsException(VfsError.AuthFailed("no private key found"))
    candidates.foreach { path =>
      try jsch.addIdentity(path.toString)
      catch
        case e: JSchException =>
          throw VfsException(VfsError.AuthFailed(s"cannot read key ${path.getFileName}: ${SftpSupport.message(e)}"), e)
    }

  /** Agent without extra native dependencies: the OpenSSH agent's named pipe on Windows (plain file
    * I/O), `SSH_AUTH_SOCK` through the JDK's Unix-domain sockets elsewhere. Pageant is not used.
    */
  private def agentConnector(): Option[AgentConnector] =
    try
      val windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")
      if windows then
        val c = new WindowsSSHAgentConnector()
        Option.when(c.isAvailable)(c)
      else
        sys.env.get("SSH_AUTH_SOCK").filter(_.nonEmpty).flatMap { socket =>
          val c = new SSHAgentConnector(new UnixDomainSocketFactory(), Paths.get(socket))
          Option.when(c.isAvailable)(c)
        }
    catch
      case NonFatal(_)     => None
      case _: LinkageError => None

  // --- channel pool ---

  /** Leases an exclusive SFTP channel, connecting or reconnecting first if needed. */
  def lease()(using Cancel): Lease =
    var attempt = 0
    var result: Lease | Null = null
    while result == null do
      ensureConnected()
      val (reused, gen, current) = reserve()
      if reused != null then result = reused
      else
        try
          val ch = current.nn.openChannel("sftp").asInstanceOf[ChannelSftp]
          ch.connect(ctx.settings.connectTimeoutMillis)
          result = new Lease(ch, gen)
        catch
          case NonFatal(e) =>
            poolLock.synchronized {
              leased -= 1
              poolLock.notifyAll()
            }
            summon[Cancel].check()
            if attempt == 0 && !sessionAlive(gen) then
              attempt += 1
              invalidate(gen)
            else throw VfsException(VfsError.ConnectionLost(s"cannot open SFTP channel: ${SftpSupport.message(e)}"), e)
    result.nn

  /** Takes an idle channel or reserves a slot for a new one; waits while the pool is exhausted. */
  private def reserve()(using Cancel): (Lease | Null, Long, Session | Null) = poolLock.synchronized {
    var out: (Lease | Null, Long, Session | Null) | Null = null
    while out == null do
      summon[Cancel].check()
      if closed then throw VfsException(VfsError.ConnectionLost("session closed"))
      while idle.nonEmpty && !idle.head.alive do
        val stale = idle.removeHead()
        try stale.channel.disconnect()
        catch case NonFatal(_) => ()
      if idle.nonEmpty then
        leased += 1
        out = (idle.removeHead(), generation, session)
      else if leased < ctx.settings.maxChannels then
        leased += 1
        out = (null, generation, session)
      else poolLock.wait(200)
    out.nn
  }

  /** Returns a channel; broken or stale channels are closed instead of pooled. */
  def release(lease: Lease, broken: Boolean): Unit =
    val keep = poolLock.synchronized {
      leased -= 1
      val ok = !broken && !closed && lease.alive && idle.size < ctx.settings.maxIdleChannels
      if ok then idle.append(lease)
      poolLock.notifyAll()
      ok
    }
    if !keep then
      try lease.channel.disconnect()
      catch case NonFatal(_) => ()

  def close(): Unit =
    val (channels, s) = poolLock.synchronized {
      closed = true
      val all = idle.toVector
      idle.clear()
      poolLock.notifyAll()
      (all, session)
    }
    channels.foreach(l =>
      try l.channel.disconnect()
      catch case NonFatal(_) => ()
    )
    if s != null then
      try s.disconnect()
      catch case NonFatal(_) => ()

  // --- secrets ---

  /** Supplies passwords or key passphrases to JSch (after the host key was checked): first the one
    * from an earlier login of this connection, then the stored one, then up to three prompts. A
    * stored secret that fails is removed from the [[SecretStore]].
    */
  private final class SecretPrompter(val kind: SecretKind, storeKey: String, disabled: Boolean = false)
      extends UserInfo,
        UIKeyboardInteractive:

    private enum Source:
      case Memory, Stored
      case Asked(remember: Boolean)

    @volatile var cancelled: Boolean = false
    @volatile var exhausted: Boolean = false

    private var current: Array[Char] | Null = null
    private var source: Source              = Source.Memory
    private var triedMemory                 = false
    private var triedStore                  = false
    private var asks                        = 0
    private var failedBefore                = false

    private def nextSecret(): Boolean = synchronized {
      if disabled || cancelled || exhausted then false
      else
        if current != null then
          failedBefore = true
          source match
            case Source.Stored =>
              try ctx.secrets.remove(storeKey)
              catch case NonFatal(_) => ()
            case Source.Memory => SftpConnection.this.synchronized { cachedSecret = None }
            case _             => ()
          current = null
        val memory = SftpConnection.this.synchronized(cachedSecret)
        if !triedMemory && memory.isDefined then
          triedMemory = true
          current = memory.get.clone()
          source = Source.Memory
          true
        else
          triedMemory = true
          val stored =
            if triedStore || !ctx.secrets.supported then None
            else
              triedStore = true
              try ctx.secrets.load(storeKey)
              catch case NonFatal(_) => None
          stored match
            case Some(secret) =>
              current = secret
              source = Source.Stored
              true
            case None =>
              if asks >= MaxPrompts then
                exhausted = true
                false
              else
                asks += 1
                val request = SecretRequest(endpoint.id, endpoint.user, endpoint.host, kind, failedBefore)
                val answer =
                  try ctx.interaction.askSecret(request)
                  catch case NonFatal(_) => None
                answer match
                  case Some(a) =>
                    current = a.secret.clone()
                    source = Source.Asked(a.remember)
                    true
                  case None =>
                    cancelled = true
                    false
    }

    /** Called after a successful login: keeps the secret for reconnects and stores it if wanted. */
    def succeeded(): Unit = synchronized {
      val secret = current
      if secret != null then
        SftpConnection.this.synchronized { cachedSecret = Some(secret.clone()) }
        source match
          case Source.Asked(true) if ctx.secrets.supported =>
            try ctx.secrets.store(storeKey, secret.clone())
            catch case NonFatal(_) => ()
          case _ => ()
    }

    private def currentString: String | Null = synchronized {
      val c = current
      if c == null then null else new String(c)
    }

    override def getPassphrase: String | Null = currentString
    override def getPassword: String | Null   = currentString

    override def promptPassword(message: String): Boolean =
      kind == SecretKind.Password && nextSecret()

    override def promptPassphrase(message: String): Boolean =
      kind == SecretKind.KeyPassphrase && nextSecret()

    override def promptYesNo(message: String): Boolean = false

    override def showMessage(message: String): Unit = ()

    override def promptKeyboardInteractive(
        destination: String,
        name: String,
        instruction: String,
        prompt: Array[String],
        echo: Array[Boolean]
    ): Array[String] | Null =
      if prompt == null || prompt.isEmpty then Array.empty[String]
      else if kind == SecretKind.Password && prompt.length == 1 && !echo(0) && nextSecret() then
        Array(currentString.nn)
      else null

private[sftp] object SftpConnection:
  val MaxPrompts: Int              = 3
  val DefaultKeyNames: Seq[String] = Seq("id_ed25519", "id_ecdsa", "id_rsa")
