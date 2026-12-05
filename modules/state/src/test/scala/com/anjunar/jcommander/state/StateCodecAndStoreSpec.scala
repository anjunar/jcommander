package com.anjunar.jcommander.state

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.{Location, RootRef, VfsPath}
import com.anjunar.jcommander.spi.testkit.ManualAppThread
import com.anjunar.scalaee.property.{Property, computed}
import com.anjunar.scalaee.reflection.annotation.reflect

@reflect
@stateKind("sample-list")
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

    val codec = new ReflectiveStateCodec()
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
    val codec = new ReflectiveStateCodec()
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

  test("DefaultStateStore writes atomically with .bak backup and quarantines corrupt config.json"):
    val tempDir    = Files.createTempDirectory("jcommander-state-test")
    val cfgFile    = tempDir.resolve("config.json")
    val appThread  = new ManualAppThread()
    val codec      = new ReflectiveStateCodec()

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
      finally store2.close()
    finally
      StartupConfig.install(StartupConfig())
      Files.walk(tempDir).sorted(java.util.Comparator.reverseOrder()).forEach(Files.deleteIfExists(_))
