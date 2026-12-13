package com.anjunar.jcommander.state

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.{Location, RootRef, VfsPath}
import com.anjunar.jcommander.spi.testkit.ManualAppThread
import com.anjunar.scalaee.json.mapper.annotation.JsonTypeName
import com.anjunar.scalaee.property.{Property, computed}
import com.anjunar.scalaee.reflection.annotation.reflect

@reflect
@JsonTypeName("sample-list")
final class SampleListViewState extends ViewState:
  val location = Property[Location](Location.home)
  val sort     = Property[SortState](SortState())
  val cursor   = Property[Option[String]](None)

final class StateCodecAndStoreSpec extends AnyFunSuite:

  test("Golden config.json merges into AppState, preserves live bindings in one batch, and writes deterministically"):
    val golden = new String(
      getClass.getResourceAsStream("config.golden.json").readAllBytes(),
      UTF_8
    ).replace("\r\n", "\n")

    val codec = new JsonStateCodec()
    val state = new AppState

    val generalRef = state.settings.get.general.get
    val badge      = computed { s"${generalRef.locale()}:${state.settings.get.panels.get.showHidden()}" }
    var deliveries = 0
    val sub        = badge.onChange { (_, _) => deliveries += 1 }

    // Ensure initial locale differs so merge triggers a change
    generalRef.locale.set("en")
    deliveries = 0

    codec.merge(golden, state)

    // In-place merge kept the exact GeneralSettings instance and delivered once for the batch
    assert(state.settings.get.general.get eq generalRef)
    assert(deliveries == 1)
    assert(badge.get == "de:false")
    sub.close()

    assert(state.settings.get.platform.get.backends.get("fileOperations").contains("win32"))
    assert(state.settings.get.keymap.size == 1)
    assert(state.favorites.size == 1)
    assert(state.favorites(0).location == Location(RootRef.Local, VfsPath(Seq("C:", "Projekte"))))
    assert(state.remotes.size == 1)
    assert(state.remotes(0).host == "nas.local")
    assert(state.remotes(0).protocol == "sftp")
    assert(state.folderSorts.get("file:///C:/Downloads").contains(SortState("date", descending = true)))

    val win   = state.session.get.windows(0)
    val split = win.layout.get.asInstanceOf[SplitLayout]
    val left  = split.first.get.asInstanceOf[PanelLayout]
    val tab0  = left.tabs(0).asInstanceOf[SampleListViewState]
    assert(tab0.location.get == Location(RootRef.Local, VfsPath(Seq("C:", "Projekte"))))
    assert(tab0.cursor.get.contains("build.sbt"))

    // Round-trip: writing and merging into another AppState yields identical serialized output
    val written1 = codec.write(state)
    val state2   = new AppState
    codec.merge(written1, state2)
    val written2 = codec.write(state2)
    assert(written1 == written2)

  test("Codec tolerates unknown fields and unknown ViewState kinds without failing"):
    val codec = new JsonStateCodec()
    val state = new AppState
    state.settings.get.general.get.locale.set("en")

    val futureJson =
      """{
        |  "version": 1,
        |  "unknownTopLevel": { "surprise": 42 },
        |  "settings": {
        |    "general": { "locale": "de", "futureFlag": true }
        |  },
        |  "session": {
        |    "windows": [
        |      {
        |        "layout": {
        |          "kind": "panel",
        |          "id": "solo",
        |          "tabs": [
        |            { "kind": "future-vr-view", "fov": 110 },
        |            { "kind": "sample-list", "location": "file:///C:/Data" }
        |          ]
        |        }
        |      }
        |    ]
        |  }
        |}""".stripMargin

    codec.merge(futureJson, state)
    assert(state.settings.get.general.get.locale.get == "de")
    val panel = state.session.get.windows(0).layout.get.asInstanceOf[PanelLayout]
    assert(panel.id.get == "solo")
    assert(panel.tabs.size == 1)
    assert(panel.tabs(0).asInstanceOf[SampleListViewState].location.get == Location(RootRef.Local, VfsPath(Seq("C:", "Data"))))

  test("The JSON mapper keeps the file format: kind, orientation and locations as text"):
    val codec = new JsonStateCodec()
    val state = new AppState
    val tab   = new SampleListViewState
    tab.location.set(Location(RootRef.Local, VfsPath(Seq("C:", "Data"))))
    val window = new WindowState
    window.layout.get.asInstanceOf[SplitLayout].first.get.asInstanceOf[PanelLayout].tabs.setAll(Seq(tab))
    state.session.get.windows.setAll(Seq(window))
    state.history.get.directories.setAll(Seq(Location(RootRef.Local, VfsPath(Seq("C:", "Projekte")))))

    val written = codec.write(state)
    assert(written.contains("\"version\": 4"))
    assert(written.contains("\"kind\": \"split\""))
    assert(written.contains("\"orientation\": \"horizontal\""))
    assert(written.contains("\"kind\": \"sample-list\""))
    assert(written.contains("\"location\": \"file:///C:/Data\""))
    assert(written.contains("\"file:///C:/Projekte\""))
    assert(written.contains("\"iconStyle\": \"system\""))
    assert(!written.contains("@type"))

    val again = new AppState
    codec.merge(written, again)
    assert(codec.write(again) == written)

  test("Migration 1 → 2 turns the old default theme icons into system icons and leaves a later choice"):
    val codec = new JsonStateCodec(Seq(new SystemIconsByDefault))

    val old = new AppState
    codec.merge("""{ "version": 1, "settings": { "panels": { "iconStyle": "theme", "showHidden": true } } }""", old)
    assert(old.settings.get.panels.get.iconStyle.get == "system")
    assert(old.settings.get.panels.get.showHidden.get)
    assert(old.version.get == 2)

    val chosen = new AppState
    codec.merge("""{ "version": 2, "settings": { "panels": { "iconStyle": "theme" } } }""", chosen)
    assert(chosen.settings.get.panels.get.iconStyle.get == "theme")

  test("Migration 2 → 3 starts the own tools empty; tools round-trip with their placeholders"):
    val codec = new JsonStateCodec(Seq(new SystemIconsByDefault, new CustomToolsAdded))

    val old = new AppState
    codec.merge("""{ "version": 1, "settings": { "panels": { "iconStyle": "theme" } } }""", old)
    assert(old.version.get == 3)
    assert(old.settings.get.tools.isEmpty)
    assert(old.settings.get.panels.get.iconStyle.get == "system")

    val state = new AppState
    state.settings.get.tools.setAll(Seq(
      ToolDefinition("idea", "In IntelliJ öffnen", "idea64", "\"%d\"", key = "Ctrl+Alt+I"),
      ToolDefinition("diff", "WinMerge", "C:/Tools/WinMergeU.exe", "%s", directory = "%t")
    ))
    val written = codec.write(state)
    assert(written.contains("\"tools\": ["))
    assert(written.contains("\"arguments\": \"\\\"%d\\\"\""))
    val again = new AppState
    codec.merge(written, again)
    assert(again.settings.get.tools.snapshot == state.settings.get.tools.snapshot)

  test("Migration 3 → 4 marks saved servers as SFTP; WebDAV, SMB and S3 servers round-trip"):
    val codec = new JsonStateCodec(Seq(new SystemIconsByDefault, new CustomToolsAdded, new RemoteProtocolsAdded))

    val old = new AppState
    codec.merge("""{ "version": 3, "remotes": [ { "id": "nas", "host": "nas.local", "port": 22, "user": "admin" } ] }""", old)
    assert(old.version.get == 4)
    assert(old.remotes.snapshot == Seq(RemoteProfile("nas", "nas.local", 22, "admin")))
    assert(old.remotes(0).protocol == "sftp" && old.remotes(0).tls)

    val state = new AppState
    state.remotes.setAll(Seq(
      RemoteProfile("cloud", "cloud.example.org", 443, "anna", auth = "password", directory = "remote.php/dav/files/anna", protocol = "webdav"),
      RemoteProfile("share", "fileserver", 445, "FIRMA\\anna", auth = "password", directory = "Public/Photos", protocol = "smb"),
      RemoteProfile("bucket", "s3.amazonaws.com", 443, "AKIAEXAMPLE", auth = "password", directory = "photos", protocol = "s3", region = "eu-central-1")
    ))
    val written = codec.write(state)
    assert(written.contains("\"protocol\": \"webdav\""))
    assert(written.contains("\"region\": \"eu-central-1\""))
    val again = new AppState
    codec.merge(written, again)
    assert(again.remotes.snapshot == state.remotes.snapshot)

  test("A value the mapper refuses keeps its default; the rest of the file loads"):
    val codec = new JsonStateCodec()
    val state = new AppState
    codec.merge(
      """{
        |  "version": 2,
        |  "settings": {
        |    "general": { "locale": "de", "restoreSession": "yes" },
        |    "panels": { "showHidden": true }
        |  },
        |  "favorites": [
        |    { "name": "Ohne Ort" },
        |    { "name": "Projekte", "location": "file:///C:/Projekte" },
        |    { "name": "Kaputt", "location": "" }
        |  ],
        |  "history": { "directories": [ "file:///C:/A", 7 ] }
        |}""".stripMargin,
      state
    )
    assert(state.settings.get.general.get.locale.get == "de")
    assert(state.settings.get.general.get.restoreSession.get)
    assert(state.settings.get.panels.get.showHidden.get)
    assert(state.favorites.snapshot.map(_.name) == Seq("Projekte"))
    assert(state.history.get.directories.snapshot == Seq(Location(RootRef.Local, VfsPath(Seq("C:", "A")))))

    intercept[RuntimeException](codec.merge("[1, 2]", new AppState))
    intercept[RuntimeException](codec.merge("{ broken", new AppState))

  test("DefaultStateStore writes atomically with .bak backup and quarantines corrupt config.json"):
    val tempDir    = Files.createTempDirectory("jcommander-state-test")
    val cfgFile    = tempDir.resolve("config.json")
    val appThread  = new ManualAppThread()
    val codec      = new JsonStateCodec()

    try
      StartupConfig.install(StartupConfig(configFileOverride = Some(cfgFile)))

      // 1. Corrupt config is moved aside to .corrupt and defaults remain intact
      Files.writeString(cfgFile, "{ broken json !!!", UTF_8)
      val store1 = new DefaultStateStore(codec, appThread)
      try
        store1.initializeOnAppThread()
        assert(store1.startupWarning.isDefined)
        assert(Files.exists(tempDir.resolve("config.json.corrupt")))
        store1.state.settings.get.general.get.locale.set("de")
        store1.saveNow()
        assert(Files.isRegularFile(cfgFile))

        // Second save creates .bak of previous valid config
        store1.state.settings.get.panels.get.showHidden.set(true)
        store1.saveNow()
        assert(Files.isRegularFile(tempDir.resolve("config.json.bak")))
      finally store1.close()

      // 2. Reloading into a new store restores saved values
      val store2 = new DefaultStateStore(codec, appThread)
      try
        store2.initializeOnAppThread()
        assert(store2.startupWarning.isEmpty)
        assert(store2.state.settings.get.general.get.locale.get == "de")
        assert(store2.state.settings.get.panels.get.showHidden.get)

        // 3. A second instance reads the session but leaves it to the first one.
        val second = new DefaultStateStore(codec, appThread)
        try
          second.initializeOnAppThread()
          assert(second.startupWarning.map(_.key).contains("state.secondInstance"))
          assert(second.state.settings.get.general.get.locale.get == "de")
          second.state.settings.get.general.get.locale.set("en")
          second.saveNow()
          assert(Files.readString(cfgFile).contains("\"de\""))
        finally second.close()
      finally store2.close()

      // 4. Once the owner closed, the next instance owns the session again.
      val store3 = new DefaultStateStore(codec, appThread)
      try
        store3.initializeOnAppThread()
        assert(store3.startupWarning.isEmpty)
      finally store3.close()
    finally
      StartupConfig.install(StartupConfig())
      Files.walk(tempDir).sorted(java.util.Comparator.reverseOrder()).forEach(Files.deleteIfExists(_))
