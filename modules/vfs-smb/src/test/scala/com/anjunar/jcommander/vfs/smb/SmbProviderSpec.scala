package com.anjunar.jcommander.vfs.smb

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import scala.collection.mutable
import scala.util.Using

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.{SMB2MessageCommandCode, SMBApiException}

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.{ScriptedInteraction, VfsProviderContractSuite}

final class SmbProviderSpec extends VfsProviderContractSuite:

  private final class Vault extends SecretStore:
    val values = mutable.Map.empty[String, String]
    override def supported: Boolean = true
    override def load(key: String): Option[Array[Char]] = synchronized(values.get(key).map(_.toCharArray))
    override def store(key: String, secret: Array[Char]): Unit = synchronized(values.update(key, new String(secret)))
    override def remove(key: String): Unit = synchronized(values.remove(key))

  private final class Setup(val server: MemorySmbServer, val provider: SmbVfsProvider, val interaction: ScriptedInteraction, val vault: Vault):
    val root: RootRef = RootRef.Remote("smb", "nas")
    val profiles: mutable.Map[String, RemoteEndpoint] = mutable.Map.empty

  /** A provider whose connections go to `server`; signing in checks the password "secret" as a server would. */
  private def withServer(storeSecret: Boolean = true)(run: Setup => Unit): Unit =
    val server      = new MemorySmbServer("Public", "Other")
    val interaction = new ScriptedInteraction
    val vault       = new Vault
    var setup: Setup | Null = null
    val profiles = new RemoteProfiles:
      override def find(id: String): Option[RemoteEndpoint] = setup.nn.profiles.get(id)
    val provider = new SmbVfsProvider(profiles, interaction, vault)
    provider.connector = Some { (_, login) =>
      login.login(password => Option.when(String(password) == "secret")(()))(using Cancel.Uncancelled)
      server
    }
    setup = new Setup(server, provider, interaction, vault)
    setup.nn.profiles("nas") = RemoteEndpoint("nas", "nas.local", 445, "FIRMA\\tester", RemoteAuth.Password,
      directory = Some("Public"), protocol = "smb")
    if storeSecret then vault.store("smb:nas", "secret".toCharArray)
    run(setup.nn)

  override protected def withProviderSandbox(run: (VfsProvider, RootRef, VfsPath) => Unit): Unit =
    withServer() { setup =>
      given Cancel = Cancel.Uncancelled
      Using.resource(setup.provider.open(setup.root))(_.createDirectory(VfsPath(Seq("Public", "work"))))
      run(setup.provider, setup.root, VfsPath(Seq("Public", "work")))
    }

  private def write(session: VfsSession, path: VfsPath, text: String, mode: WriteMode = WriteMode.CreateNew)(using Cancel): Unit =
    Using.resource(session.write(path, mode))(_.writeAll(text.getBytes(UTF_8)))

  private def read(session: VfsSession, path: VfsPath)(using Cancel): String =
    Using.resource(session.read(path))(ch => new String(ch.readAllBytes(Int.MaxValue), UTF_8))

  test("the root shows the profile's share; others open by their path; renames stay within one share"):
    withServer() { setup =>
      given Cancel = Cancel.Uncancelled
      Using.resource(setup.provider.open(setup.root)) { session =>
        assert(session.list(VfsPath.Root).flatten.map(_.name).toVector == Vector("Public"))
        assert(session.stat(VfsPath(Seq("Other"))).kind == EntryKind.Directory)
        val a = VfsPath(Seq("Public", "a.txt"))
        write(session, a, "eins")
        assert(intercept[VfsException](session.rename(a, VfsPath(Seq("Other", "a.txt")))).error.isInstanceOf[VfsError.Unsupported])
        assert(!session.tryMove(a, VfsPath(Seq("Other", "a.txt"))))
        assert(session.tryMove(a, VfsPath(Seq("Public", "b.txt"))))
        assert(read(session, VfsPath(Seq("Public", "b.txt"))) == "eins")
        assert(intercept[VfsException](session.list(VfsPath(Seq("Missing")))).error.isInstanceOf[VfsError.NotFound])
      }
      assert(setup.server.closed)
    }

  test("append, overwrite, ranged reads, the copy's time and replacing commits"):
    withServer() { setup =>
      given Cancel = Cancel.Uncancelled
      Using.resource(setup.provider.open(setup.root)) { session =>
        val file = VfsPath(Seq("Public", "log.txt"))
        write(session, file, "eins")
        write(session, file, " zwei", WriteMode.Append)
        assert(read(session, file) == "eins zwei")
        write(session, file, "neu", WriteMode.Overwrite)
        assert(read(session, file) == "neu")

        write(session, file, "0123456789", WriteMode.Overwrite)
        val random = session.openRandom(file).get
        try
          assert(random.size == 10L)
          val buffer = ByteBuffer.allocate(4)
          assert(random.read(6L, buffer) == 4)
          assert(new String(buffer.array(), UTF_8) == "6789")
          assert(random.read(10L, ByteBuffer.allocate(4)) == -1)
        finally random.close()

        val time = Instant.parse("2025-05-05T05:05:05Z")
        session.preserveCopyMetadata(file, Entry("log.txt", EntryKind.File, Some(10L), Some(time)))
        assert(session.stat(file).modified.contains(time))

        val staged = VfsPath(Seq("Public", ".jcommander-1.part"))
        write(session, staged, "fertig")
        assert(intercept[VfsException](session.commitCopy(staged, file, replace = false)).error.isInstanceOf[VfsError.AlreadyExists])
        session.commitCopy(staged, file, replace = true)
        assert(read(session, file) == "fertig")
        assert(setup.server.fileBytes("Public", ".jcommander-1.part").isEmpty)
        assert(session.list(VfsPath(Seq("Public"))).flatten.map(_.name).toVector == Vector("log.txt"))
        assert(intercept[VfsException](session.list(file)).error.isInstanceOf[VfsError.NotDirectory])
      }
    }

  test("a broken connection is opened again once; twice in a row is a lost connection"):
    withServer() { setup =>
      given Cancel = Cancel.Uncancelled
      Using.resource(setup.provider.open(setup.root)) { session =>
        setup.server.failNext.enqueue(SmbStatus.Connection)
        assert(session.list(VfsPath(Seq("Public"))).flatten.isEmpty)
        assert(setup.server.resets == 1)
        setup.server.failNext.enqueue(SmbStatus.Connection, SmbStatus.Connection)
        assert(intercept[VfsException](session.list(VfsPath(Seq("Public")))).error.isInstanceOf[VfsError.ConnectionLost])
      }
    }

  test("what the server says becomes the file system's error"):
    withServer() { setup =>
      given Cancel = Cancel.Uncancelled
      Using.resource(setup.provider.open(setup.root)) { session =>
        val path = VfsPath(Seq("Public", "x"))
        def failing(status: SmbStatus): VfsError =
          setup.server.failNext.enqueue(status)
          intercept[VfsException](session.stat(path)).error
        assert(failing(SmbStatus.AccessDenied) == VfsError.AccessDenied("/Public/x"))
        assert(failing(SmbStatus.InUse) == VfsError.InUse("/Public/x"))
        assert(failing(SmbStatus.NoSpace) == VfsError.NoSpace("/Public/x"))
        assert(failing(SmbStatus.InvalidName) == VfsError.InvalidName("/Public/x"))
        assert(failing(SmbStatus.LogonFailure) == VfsError.AuthFailed("password rejected"))
        assert(failing(SmbStatus.Other).isInstanceOf[VfsError.IoFailure])
      }
    }

  test("the password comes from the user when the vault has none; a wrong one is asked again"):
    withServer(storeSecret = false) { setup =>
      given Cancel = Cancel.Uncancelled
      setup.interaction.secretAnswers.enqueue(SecretAnswer("falsch".toCharArray, remember = false))
      setup.interaction.secretAnswers.enqueue(SecretAnswer("secret".toCharArray, remember = true))
      Using.resource(setup.provider.open(setup.root))(_ => ())
      assert(setup.interaction.secretRequests.map(r => (r.user, r.failedBefore)) == Seq(("FIRMA\\tester", false), ("FIRMA\\tester", true)))
      assert(setup.vault.values.get("smb:nas").contains("secret"))
    }

  test("accounts with a domain, and the status codes of the server"):
    assert(SmbjServer.account("FIRMA\\anna") == ("FIRMA", "anna"))
    assert(SmbjServer.account(" anna ") == ("", "anna"))
    assert(SmbjServer.account("anna@firma.local") == ("", "anna@firma.local"))
    def status(code: NtStatus) = SmbjServer.statusOf(new SMBApiException(code.getValue, SMB2MessageCommandCode.SMB2_CREATE, null))
    assert(status(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND) == SmbStatus.NotFound)
    assert(status(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND) == SmbStatus.NotFound)
    assert(status(NtStatus.STATUS_BAD_NETWORK_NAME) == SmbStatus.NotFound)
    assert(status(NtStatus.STATUS_ACCESS_DENIED) == SmbStatus.AccessDenied)
    assert(status(NtStatus.STATUS_OBJECT_NAME_COLLISION) == SmbStatus.Exists)
    assert(status(NtStatus.STATUS_DIRECTORY_NOT_EMPTY) == SmbStatus.NotEmpty)
    assert(status(NtStatus.STATUS_SHARING_VIOLATION) == SmbStatus.InUse)
    assert(status(NtStatus.STATUS_DISK_FULL) == SmbStatus.NoSpace)
    assert(status(NtStatus.STATUS_LOGON_FAILURE) == SmbStatus.LogonFailure)
    assert(status(NtStatus.STATUS_NETWORK_NAME_DELETED) == SmbStatus.Connection)
    assert(SmbjServer.statusOf(new SMBApiException(0xc0000044L, SMB2MessageCommandCode.SMB2_WRITE, null)) == SmbStatus.NoSpace)
    assert(SmbjServer.failure(new java.io.IOException("reset"), "x").asInstanceOf[SmbFailure].status == SmbStatus.Connection)

  test("with smbj: a closed port is a lost connection, shown when the server is opened"):
    val free = new java.net.ServerSocket(0)
    val port = free.getLocalPort
    free.close()
    val interaction = new ScriptedInteraction
    val endpoint    = RemoteEndpoint("closed", "127.0.0.1", port, "tester", RemoteAuth.Password, directory = Some("Public"), protocol = "smb")
    val provider = new SmbVfsProvider(
      new RemoteProfiles:
        override def find(id: String): Option[RemoteEndpoint] = Option.when(id == "closed")(endpoint)
      ,
      interaction,
      new Vault
    )
    provider.settings = SmbSettings(connectTimeoutSeconds = 5, timeoutSeconds = 5)
    val error = intercept[VfsException](provider.open(RootRef.Remote("smb", "closed"))(using Cancel.Uncancelled)).error
    assert(error.isInstanceOf[VfsError.ConnectionLost], error)
    assert(interaction.secretRequests.isEmpty)

  /** Against a real server, when `JCOMMANDER_SMB_TEST` names one: `user:password@host/share` (the folder `jcommander-test`
    * in it is created and removed).
    */
  test("with smbj against a real server (optional)"):
    val target = sys.env.get("JCOMMANDER_SMB_TEST").filter(_.contains("@"))
    assume(target.isDefined, "JCOMMANDER_SMB_TEST is not set")
    val spec                 = target.get
    val (account, location)  = spec.splitAt(spec.lastIndexOf('@'))
    val (user, password)     = account.splitAt(account.indexOf(':'))
    val Array(host, share)   = location.drop(1).split("/", 2)
    val vault                = new Vault
    vault.store("smb:live", password.drop(1).toCharArray)
    val endpoint = RemoteEndpoint("live", host, 445, user, RemoteAuth.Password, directory = Some(share), protocol = "smb")
    val provider = new SmbVfsProvider(
      new RemoteProfiles:
        override def find(id: String): Option[RemoteEndpoint] = Option.when(id == "live")(endpoint)
      ,
      new ScriptedInteraction,
      vault
    )
    given Cancel = Cancel.Uncancelled
    Using.resource(provider.open(RootRef.Remote("smb", "live"))) { session =>
      val dir = VfsPath(Seq(share, "jcommander-test"))
      session.createDirectory(dir)
      try
        write(session, dir / "hallo.txt", "Hallo SMB")
        assert(read(session, dir / "hallo.txt") == "Hallo SMB")
        session.rename(dir / "hallo.txt", dir / "welt.txt")
        assert(session.list(dir).flatten.map(_.name).toVector == Vector("welt.txt"))
        session.delete(dir / "welt.txt")
      finally session.delete(dir)
    }
