package com.anjunar.jcommander.core

import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.spi.testkit.ManualAppThread
import com.anjunar.jcommander.state.*
import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.reflection.Reflection

final class RemoteProfilesSpec extends AnyFunSuite:

  test("a profile added on the App thread is found by the first lookup from a connecting thread"):
    val tempCfg   = Files.createTempFile("jc-remote-cfg", ".json")
    val appThread = new ManualAppThread()
    try
      StartupConfig.install(StartupConfig(configFileOverride = Some(tempCfg)))
      CdiTestKit
        .of(Reflection.of[JsonStateCodec], Reflection.of[DefaultStateStore])
        .mock[AppThread](appThread)
        .run { container =>
          val store = container.select[StateStore].get
          store.initializeOnAppThread()
          val profiles = new StateRemoteProfiles(store, appThread)
          // As `remote.connect` does it: the profile joins the state, then a background thread connects.
          store.state.remotes.add(RemoteProfile("nas", "127.0.0.1", 2222, "tester", "password"))

          val found = new AtomicReference[Option[RemoteEndpoint]](None)
          val connecting = Thread.ofPlatform().start(() => found.set(profiles.find("nas")))
          while connecting.isAlive do
            appThread.runAll()
            connecting.join(10)
          assert(found.get.map(endpoint => (endpoint.host, endpoint.port, endpoint.auth)) ==
            Some(("127.0.0.1", 2222, RemoteAuth.Password)))

          // Later profiles reach the snapshot through the subscription.
          store.state.remotes.add(RemoteProfile("backup", "10.0.0.2"))
          assert(profiles.find("backup").map(_.host) == Some("10.0.0.2"))

          // The protocol, TLS and region reach the provider; an unknown protocol is SFTP.
          store.state.remotes.add(RemoteProfile("bucket", "s3.example.org", 443, "AKIA", "password", directory = "photos", protocol = "s3", tls = false, region = " eu-west-1 "))
          store.state.remotes.add(RemoteProfile("odd", "odd.local", protocol = "gopher"))
          assert(profiles.find("bucket").map(e => (e.protocol, e.tls, e.region, e.directory)) ==
            Some(("s3", false, Some("eu-west-1"), Some("photos"))))
          assert(profiles.find("odd").map(_.protocol) == Some("sftp"))
          store.close()
        }
    finally
      StartupConfig.install(StartupConfig())
      Files.deleteIfExists(tempCfg)

  test("each protocol opens where its servers keep their files and shows the usual port only when it differs"):
    val sftp   = RemoteProfile("nas", "nas.local", 22, "admin", directory = "/srv/data")
    val webdav = RemoteProfile("cloud", "cloud.example.org", 443, "anna", directory = "remote.php/dav/files/anna", protocol = "webdav")
    val smb    = RemoteProfile("share", "fileserver", 445, "FIRMA\\anna", directory = "Public\\Photos", protocol = "smb")
    val s3     = RemoteProfile("bucket", "minio.local", 9000, "AKIA", directory = "photos/2026", protocol = "s3", tls = false)

    assert(RemoteCommands.startOf(sftp) == Location(RootRef.Remote("sftp", "nas"), VfsPath(Seq("srv", "data"))))
    assert(RemoteCommands.startOf(webdav) == Location(RootRef.Remote("webdav", "cloud"), VfsPath(Seq.empty)))
    assert(RemoteCommands.startOf(smb) == Location(RootRef.Remote("smb", "share"), VfsPath(Seq("Public", "Photos"))))
    assert(RemoteCommands.startOf(s3) == Location(RootRef.Remote("s3", "bucket"), VfsPath(Seq("photos", "2026"))))
    assert(RemoteCommands.startOf(s3.copy(directory = "")) == Location(RootRef.Remote("s3", "bucket"), VfsPath(Seq.empty)))

    assert(RemoteCommands.address(sftp) == "admin@nas.local")
    assert(RemoteCommands.address(sftp.copy(port = 2222)) == "admin@nas.local:2222")
    assert(RemoteCommands.address(webdav) == "webdav://anna@cloud.example.org")
    assert(RemoteCommands.address(webdav.copy(tls = false)) == "webdav://anna@cloud.example.org:443")
    assert(RemoteCommands.address(smb) == "smb://FIRMA\\anna@fileserver")
    assert(RemoteCommands.address(s3) == "s3://AKIA@minio.local:9000")

    assert(RemoteCommands.Protocols.map(RemoteCommands.defaultPort(_, tls = true)) == Seq(22, 443, 445, 443))
    assert(RemoteCommands.defaultPort("webdav", tls = false) == 80)
