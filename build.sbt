scalaVersion := "3.9.0"
organization := "com.anjunar"
version      := "1.1.0"

exportJars := false

lazy val openJfxVersion         = "26.0.2"
lazy val scalaEeCdiVersion      = "1.1.0"
lazy val scalaEePropertyVersion = "1.1.0"
lazy val scalaEeUiVersion       = "1.1.1"
lazy val scalaEeJsonVersion     = "1.1.0"
lazy val emberVersion           = "3.5.0"
lazy val scalaTestVersion       = "3.2.20"
lazy val commonsCompressVersion = "1.28.0"
lazy val xzVersion              = "1.10"
lazy val jschVersion            = "2.28.9"
lazy val sshdVersion            = "2.20.1"
lazy val smbjVersion            = "0.15.0"
lazy val slf4jVersion           = "2.0.17"
lazy val jsvgVersion            = "2.2.0"

/** The languages of the UI (Languages.all in modules/ui): the native image carries the JDK's date and number formats
  * only for these locales. UiTextsSpec checks that the list covers every UI language.
  */
lazy val nativeImageLocales = Seq("en", "de", "es", "fr", "it", "nl", "pl", "pt", "sv", "tr", "cs", "ru", "uk", "ja", "ko", "zh")

/** The name JavaFX gives the windows on Linux (WM_CLASS): the application class that FxRuntime.launch starts. The menu
  * entry names it (StartupWMClass), or the dock shows a running JCommander without its icon. SmokeTestSpec checks it.
  */
lazy val linuxWindowClass = "com.anjunar.scalaee.ui.javafx.component.FxApplicationLauncher"

/** File names on Linux are UTF-8. A native image keeps the encoding of the locale it was built in, and a container has
  * none: without this, umlauts in names are lost.
  */
lazy val utf8Locale: Seq[(String, String)] =
  if (Installers.Os.host == Installers.Os.Linux) Seq("LC_ALL" -> "C.UTF-8") else Nil

def nativeExecutable(base: File): File =
  base / "target" / "native-image" / (if (Installers.Os.host == Installers.Os.Windows) "JCommander.exe" else "JCommander")

lazy val NativeImageSupport = config("nativeImageSupport").hide
lazy val nativeImage        = taskKey[File]("Build the GraalVM native executable of this system into target/native-image")
lazy val buildWindowsNative = taskKey[File]("Build the Windows x64 native library with CMake")
lazy val nativeImageArguments = taskKey[File]("Prepare the native image: libraries, and the argument file for native-image")
lazy val nativeImageSmoke   = taskKey[Unit]("Build the native image and run its smoke test (§14)")
lazy val installer          = taskKey[Seq[File]]("Build the installer of this system from the native image: MSI (WiX 7), DMG or DEB/RPM (§13)")

/** A tool of the JDK that runs sbt (`native-image`), with the Windows suffix if needed. */
def jdkTool(javaHome: Option[File], name: String): String = {
  val windows = sys.props("os.name").toLowerCase(java.util.Locale.ROOT).startsWith("windows")
  val names   = if (windows) Seq(s"$name.exe", s"$name.cmd") else Seq(name)
  val homes   = javaHome.toSeq ++ sys.env.get("JAVA_HOME").map(file).toSeq ++ sys.props.get("java.home").map(file).toSeq
  homes.flatMap(home => names.map(n => home / "bin" / n)).find(_.isFile).map(_.getAbsolutePath).getOrElse(names.head)
}

lazy val openJfxPlatform: String = {
  val os   = sys.props("os.name").toLowerCase(java.util.Locale.ROOT)
  val arch = sys.props("os.arch")
  val arm  = arch == "aarch64" || arch == "arm64"
  if (os.startsWith("windows")) if (arm) "win-aarch64" else "win"
  else if (os.startsWith("mac")) if (arm) "mac-aarch64" else "mac"
  else if (os.startsWith("linux")) if (arm) "linux-aarch64" else "linux"
  else sys.error(s"Unsupported OpenJFX platform: $os ($arch)")
}

lazy val openJfxDependencies: Seq[ModuleID] =
  Seq("javafx-base", "javafx-graphics", "javafx-controls").flatMap { mod =>
    Seq(
      "org.openjfx" % mod % openJfxVersion,
      ("org.openjfx" % mod % openJfxVersion).classifier(openJfxPlatform)
    )
  }

lazy val commonSettings: Seq[Def.Setting[?]] = Seq(
  scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked", "-encoding", "UTF-8"),
  Test / fork       := true,
  Test / javaOptions += "--enable-native-access=ALL-UNNAMED"
)

def cdiLibrarySettings: Seq[Def.Setting[?]] =
  commonSettings ++ Seq(
    cdiApplication  := false,
    reflectionScope := ReflectionScope.Annotated
  )

// --- Pure domain (Scala stdlib only; no JavaFX, no CDI, no Property) ---

lazy val domain = project
  .in(file("modules/domain"))
  .settings(commonSettings)
  .settings(
    name := "jcommander-domain",
    libraryDependencies += "org.scalatest" %% "scalatest-funsuite" % scalaTestVersion % Test
  )

// --- RAR reader (Scala stdlib only; ported from rars, Apache License 2.0, see modules/rar/NOTICE) ---

lazy val rar = project
  .in(file("modules/rar"))
  .settings(commonSettings)
  .settings(
    name := "jcommander-rar",
    libraryDependencies += "org.scalatest" %% "scalatest-funsuite" % scalaTestVersion % Test
  )

// --- Ports & annotations (blocking, no Properties, no JavaFX) ---

lazy val spi = project
  .in(file("modules/spi"))
  .dependsOn(domain)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name := "jcommander-spi",
    libraryDependencies += "org.scalatest" %% "scalatest-funsuite" % scalaTestVersion % Test
  )

lazy val spiTestkit = project
  .in(file("modules/spi-testkit"))
  .dependsOn(spi)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name           := "jcommander-spi-testkit",
    publish / skip := true,
    libraryDependencies += "org.scalatest" %% "scalatest-funsuite" % scalaTestVersion
  )

// --- Property world (scala-ee-property, strictly NO JavaFX on classpath) ---

lazy val state = project
  .in(file("modules/state"))
  .dependsOn(spi, spiTestkit % Test)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name := "jcommander-state",
    libraryDependencies ++= Seq(
      "com.anjunar"   %% "scala-ee-property"    % scalaEePropertyVersion,
      "com.anjunar"   %% "scala-ee-json-mapper" % scalaEeJsonVersion,
      "org.scalatest" %% "scalatest-funsuite"   % scalaTestVersion % Test
    )
  )

lazy val core = project
  .in(file("modules/core"))
  .dependsOn(spi, state, spiTestkit % Test)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name := "jcommander-core",
    libraryDependencies ++= Seq(
      "com.anjunar"   %% "scala-ee-cdi-testkit" % scalaEeCdiVersion % Test,
      "org.scalatest" %% "scalatest-funsuite"   % scalaTestVersion  % Test
    )
  )

lazy val presentation = project
  .in(file("modules/presentation"))
  .dependsOn(core, spiTestkit % Test)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name := "jcommander-presentation",
    libraryDependencies ++= Seq(
      "com.anjunar"   %% "scala-ee-cdi-testkit" % scalaEeCdiVersion % Test,
      "org.scalatest" %% "scalatest-funsuite"   % scalaTestVersion  % Test
    )
  )

// --- Adapters (blocking SPI implementations, no JavaFX) ---

lazy val vfsLocal = project
  .in(file("modules/vfs-local"))
  .dependsOn(spi, spiTestkit % Test)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name := "jcommander-vfs-local",
    libraryDependencies += "org.scalatest" %% "scalatest-funsuite" % scalaTestVersion % Test
  )

lazy val vfsArchive = project
  .in(file("modules/vfs-archive"))
  .dependsOn(spi, rar % "compile->compile;test->test", spiTestkit % Test)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name := "jcommander-vfs-archive",
    libraryDependencies ++= Seq(
      "org.apache.commons" % "commons-compress"   % commonsCompressVersion,
      "org.tukaani"        % "xz"                 % xzVersion,
      "org.scalatest"     %% "scalatest-funsuite" % scalaTestVersion % Test
    )
  )

lazy val vfsSftp = project
  .in(file("modules/vfs-sftp"))
  .dependsOn(spi, spiTestkit % Test)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name := "jcommander-vfs-sftp",
    Test / parallelExecution := false,
    libraryDependencies ++= Seq(
      "com.github.mwiede" % "jsch"               % jschVersion,
      "org.scalatest"    %% "scalatest-funsuite" % scalaTestVersion % Test,
      "org.apache.sshd"   % "sshd-core"          % sshdVersion      % Test,
      "org.apache.sshd"   % "sshd-sftp"          % sshdVersion      % Test,
      "org.slf4j"         % "slf4j-nop"          % "2.0.17"         % Test
    )
  )

lazy val vfsHttp = project
  .in(file("modules/vfs-http"))
  .dependsOn(spi, spiTestkit % Test)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name := "jcommander-vfs-http",
    Test / parallelExecution := false,
    libraryDependencies += "org.scalatest" %% "scalatest-funsuite" % scalaTestVersion % Test
  )

lazy val vfsSmb = project
  .in(file("modules/vfs-smb"))
  .dependsOn(spi, spiTestkit % Test)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name := "jcommander-vfs-smb",
    Test / parallelExecution := false,
    libraryDependencies ++= Seq(
      "com.hierynomus"  % "smbj"               % smbjVersion,
      "org.slf4j"       % "slf4j-nop"          % slf4jVersion,
      "org.scalatest"  %% "scalatest-funsuite" % scalaTestVersion % Test
    )
  )

lazy val platformPortable = project
  .in(file("modules/platform-portable"))
  .dependsOn(spi, spiTestkit % Test)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name := "jcommander-platform-portable",
    libraryDependencies += "org.scalatest" %% "scalatest-funsuite" % scalaTestVersion % Test
  )

// Linux and macOS backends without native code of their own: system programs and pure JVM.
// They compile and test everywhere; the application includes the one of its build system.
lazy val platformLinux = project
  .in(file("modules/platform-linux"))
  .dependsOn(spi, spiTestkit % Test)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name := "jcommander-platform-linux",
    libraryDependencies ++= Seq(
      // SVG icons of the desktop's icon theme (Adwaita, Breeze …): a pure Java renderer without dependencies.
      "com.github.weisj" % "jsvg"               % jsvgVersion,
      "org.scalatest"   %% "scalatest-funsuite" % scalaTestVersion % Test
    )
  )

lazy val platformMacos = project
  .in(file("modules/platform-macos"))
  .dependsOn(spi, spiTestkit % Test)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name := "jcommander-platform-macos",
    libraryDependencies += "org.scalatest" %% "scalatest-funsuite" % scalaTestVersion % Test
  )

lazy val windowsX64: Boolean =
  openJfxPlatform == "win" && Set("amd64", "x86_64", "x64").contains(sys.props("os.arch").toLowerCase(java.util.Locale.ROOT))

lazy val platformWindows = project
  .in(file("modules/platform-windows"))
  .dependsOn(spi)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name := "jcommander-platform-windows",
    libraryDependencies += "org.scalatest" %% "scalatest-funsuite" % scalaTestVersion % Test,
    Compile / sourceGenerators += Def.task {
      WindowsNativeBuild.generateBindings((Compile / sourceManaged).value)
    }.taskValue,
    Compile / resourceGenerators += Def.task {
      WindowsNativeBuild.generateMetadata((Compile / resourceManaged).value)
    }.taskValue,
    Test / javaOptions ++= WindowsNativeBuild.launchOptions((ThisBuild / baseDirectory).value),
    buildWindowsNative := Def.uncached {
      if (!windowsX64) sys.error("The native library currently targets Windows x64.")
      WindowsNativeBuild.build((ThisBuild / baseDirectory).value, streams.value.log)
    }
  )

/** The native library on Windows x64, nothing elsewhere (the task only exists there). */
lazy val windowsLibraryIfAny: Def.Initialize[Task[Option[File]]] = Def.taskDyn {
  if (windowsX64) Def.task(Option((platformWindows / buildWindowsNative).value))
  else Def.task(Option.empty[File])
}

// --- JavaFX world (scala-ee-ui-javafx + scala-ee-property-javafx bridge) ---

lazy val ui = project
  .in(file("modules/ui"))
  .dependsOn(presentation)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name                     := "jcommander-ui",
    Test / parallelExecution := false,
    libraryDependencies ++= Seq(
      "com.anjunar"   %% "scala-ee-ui-javafx-controls" % scalaEeUiVersion,
      "com.anjunar"   %% "scala-ee-ui-javafx-terminal" % scalaEeUiVersion,
      "com.anjunar"   %% "scala-ee-property-javafx" % scalaEePropertyVersion,
      "org.scalatest" %% "scalatest-funsuite"       % scalaTestVersion % Test
    ) ++ openJfxDependencies
  )

lazy val viewer = project
  .in(file("modules/viewer"))
  .dependsOn(ui)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name                     := "jcommander-viewer",
    Test / parallelExecution := false,
    libraryDependencies ++= Seq(
      "com.anjunar"         %% "scala-ee-ui-javafx-richtext" % scalaEeUiVersion,
      "org.commonmark"       % "commonmark"          % "0.24.0",
      "org.jsoup"            % "jsoup"               % "1.18.3",
      "org.snakeyaml"        % "snakeyaml-engine"    % "2.9",
      "org.scalatest"       %% "scalatest-funsuite"  % scalaTestVersion % Test
    ) ++ Seq("jfx-incubator-input", "jfx-incubator-richtext").flatMap { mod =>
      Seq(
        "org.openjfx" % mod % openJfxVersion,
        ("org.openjfx" % mod % openJfxVersion).classifier(openJfxPlatform)
      )
    }
  )

// The Word and Markdown editors on Ember (§10.1). The viewer stays free of Ember; Ember brings its own modules along.
lazy val document = project
  .in(file("modules/document"))
  .dependsOn(viewer, spiTestkit % Test)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name                     := "jcommander-document",
    Test / parallelExecution := false,
    libraryDependencies ++= Seq("docx", "fx-document-control", "fx-page", "fx-ribbon", "fx-review", "fx-handles", "fx-control", "icons", "page-actions",
      "review-actions", "autocorrect", "templates", "languages").map(module => "com.anjunar" %% s"scala-ee-ui-ember-$module" % emberVersion),
    libraryDependencies += "org.scalatest" %% "scalatest-funsuite" % scalaTestVersion % Test
  )

// --- Application assembly (cdiApplication := true) ---

lazy val app = {
  val application = Project("app", file("modules/app"))
  .configs(NativeImageSupport)
  .dependsOn(viewer, document, vfsLocal, vfsArchive, vfsSftp, vfsHttp, vfsSmb, platformPortable, spiTestkit % Test)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(commonSettings)
  .settings(
    name                     := "jcommander-app",
    cdiApplication           := true,
    reflectionScope          := ReflectionScope.Annotated,
    Compile / mainClass      := Some("com.anjunar.jcommander.app.Main"),
    Compile / run / fork     := true,
    Compile / run / javaOptions += "--enable-native-access=ALL-UNNAMED",
    Compile / run / javaOptions ++= (if (windowsX64) WindowsNativeBuild.launchOptions((ThisBuild / baseDirectory).value) else Nil),
    Test / parallelExecution := false,
    Test / javaOptions ++= (if (windowsX64) WindowsNativeBuild.launchOptions((ThisBuild / baseDirectory).value) else Nil),
    // The window header is a JavaFX preview that Main enables before JavaFX starts. In the test JVM JavaFX may
    // load earlier (other suites, the startup test looking for the window), so it is on from the start there.
    Test / javaOptions ++= Seq("-Djavafx.enablePreview=true", "-Djavafx.suppressPreviewWarning=true"),
    Test / javaOptions += "-Djcommander.nativeImageLocales=" + nativeImageLocales.mkString(","),
    Test / javaOptions += "-Djcommander.linuxWindowClass=" + linuxWindowClass,
    libraryDependencies += "org.scalatest" %% "scalatest-funsuite" % scalaTestVersion % Test,
    libraryDependencies ++= Seq(
      "us.hebi.graalvm" % "jfx-static-feature" % "1.1.1"            % NativeImageSupport,
      "us.hebi.graalvm" % "jfx-static-libs"    % s"$openJfxVersion-1" % NativeImageSupport
    ),
    // §13 "Native Image": what every system delivers, built on that system with the native-image of the GraalVM that
    // runs sbt. target/native-image holds exactly what is shipped: the executable, the libraries native-image puts
    // beside it (AWT) and, on Windows x64, the native library. On Windows the executable is a GUI program (no console
    // window) and carries the application icon.
    nativeImageArguments := Def.uncached {
      val _            = cdiValidate.value
      val library      = windowsLibraryIfAny.value
      val converter    = fileConverter.value
      val runtimeFiles = (Runtime / fullClasspath).value.map(entry => converter.toPath(entry.data).toFile)
      val staticFx     = update.value.matching(configurationFilter(NativeImageSupport.name))
      val classpath    = (runtimeFiles ++ staticFx).distinct.map(_.getAbsolutePath.replace('\\', '/')).mkString(java.io.File.pathSeparator)
      val base         = (ThisBuild / baseDirectory).value
      val output       = base / "target" / "native-image"
      val work         = base / "target" / "native-image-build"
      IO.delete(output)
      IO.createDirectory(output)
      IO.createDirectory(work)
      library.foreach(file => IO.copyFile(file, output / WindowsNativeBuild.libraryName))
      val windows = Installers.Os.host == Installers.Os.Windows
      val windowsOptions =
        if (!windows) Nil
        else {
          val resources = WindowsResources.iconResource(Installers.icon(base, Installers.Os.Windows), work / "jcommander.res")
          Seq(
            // The native library is loaded in a shared arena and unloaded at exit; GraalVM 25.0 has this off by default.
            "-H:+SharedArenaSupport",
            "-H:NativeLinkerOption=/SUBSYSTEM:WINDOWS",
            "-H:NativeLinkerOption=/ENTRY:mainCRTStartup",
            "-H:NativeLinkerOption=" + resources.getAbsolutePath.replace('\\', '/')
          )
        }
      val arguments = work / "native-image.args"
      IO.writeLines(
        arguments,
        Seq(
          "-march=compatibility",
          "-H:+UnlockExperimentalVMOptions",
          "-H:IncludeLocales=" + nativeImageLocales.mkString(",")
        ) ++ windowsOptions ++ Seq(
          "-H:-UnlockExperimentalVMOptions",
          "-Djava.awt.headless=false",
          "--enable-native-access=ALL-UNNAMED",
          "--enable-http",
          "--enable-https",
          "-cp",
          "\"" + classpath + "\"",
          "-o",
          "\"" + (output / "JCommander").getAbsolutePath.replace('\\', '/') + "\"",
          (Compile / mainClass).value.get
        )
      )
      arguments
    },
    // A build machine short of memory runs nativeImageArguments and native-image itself, without sbt beside it, and then
    // sbt with -Djcommander.prebuiltNativeImage=true (the macOS job of GitHub Actions).
    if (sys.props.get("jcommander.prebuiltNativeImage").contains("true"))
      nativeImage := Def.uncached {
        val executable = nativeExecutable((ThisBuild / baseDirectory).value)
        if (!executable.isFile) sys.error(s"No native image at $executable")
        executable
      }
    else
      nativeImage := Def.uncached {
        val arguments = nativeImageArguments.value
        val base      = (ThisBuild / baseDirectory).value
        val launcher  = jdkTool(javaHome.value, "native-image")
        val exit = scala.sys.process.Process(Seq(launcher, "@" + arguments.getAbsolutePath), base, utf8Locale*).!
        if (exit != 0) sys.error(s"Native Image exited with code $exit")
        nativeExecutable(base)
      },
    // Resources the native image must carry: styles, default keymap, pictures and the reflection
    // metadata of the scala-ee family (§13). Class files stay out: only these extensions count.
    Compile / resourceGenerators += Def.task {
      val metadata = (Compile / resourceManaged).value / "META-INF" / "native-image" / "com.anjunar" /
        "jcommander-app" / "reachability-metadata.json"
      val globs = Seq(
        "com/anjunar/**/*.css",
        "ember/**/*.css",
        "com/anjunar/**/*.json",
        "com/anjunar/**/*.png",
        "com/anjunar/**/*.svg",
        "com/anjunar/**/*.ttf",
        "META-INF/com/anjunar/scalaee/**"
      )
      IO.write(metadata, globs.map(glob => s"""    {"glob": "$glob"}""").mkString("{\n  \"resources\": [\n", ",\n", "\n  ]\n}\n"))
      Seq(metadata)
    }.taskValue,
    // §14 "Native Image": start, listing and one copy through the native engine, without a window.
    nativeImageSmoke := Def.uncached {
      val executable = nativeImage.value
      val folder     = IO.createTemporaryDirectory
      try {
        val exit = scala.sys.process.Process(
          Seq(executable.getAbsolutePath, "--smoke-test", folder.getAbsolutePath),
          executable.getParentFile,
          utf8Locale*
        ).!
        if (exit != 0) sys.error(s"The smoke test of the native image failed with code $exit")
      } finally IO.delete(folder)
    },
    // §13 "Installer": the installer of the build system from the native image, after its smoke test passed: an MSI
    // with WiX 7 on Windows, a DMG on macOS, DEB and/or RPM on Linux (project/Installers.scala). In target/installer.
    installer := Def.uncached {
      val _          = nativeImageSmoke.value
      val executable = nativeImage.value
      Installers.build(
        (ThisBuild / baseDirectory).value,
        executable.getParentFile,
        version.value,
        linuxWindowClass,
        (ThisBuild / baseDirectory).value / "target" / "installer",
        streams.value.log
      )
    }
  )
  // The platform module of the build system joins the portable one (§3 "Plattformmodule wählt der Build").
  if (windowsX64) application.dependsOn(platformWindows)
  else if (openJfxPlatform.startsWith("linux")) application.dependsOn(platformLinux)
  else if (openJfxPlatform.startsWith("mac")) application.dependsOn(platformMacos)
  else application
}

lazy val root = {
  val aggregateRoot = Project("root", file("."))
  .aggregate(
    domain,
    rar,
    spi,
    spiTestkit,
    state,
    core,
    presentation,
    vfsLocal,
    vfsArchive,
    vfsSftp,
    vfsHttp,
    vfsSmb,
    platformPortable,
    platformLinux,
    platformMacos,
    ui,
    viewer,
    document,
    app
  )
  .settings(
    name           := "jcommander-root",
    publish / skip := true,
    Compile / run  := (app / Compile / run).evaluated,
    nativeImage    := (app / nativeImage).value,
    nativeImage / aggregate := false,
    nativeImageSmoke := (app / nativeImageSmoke).value,
    nativeImageSmoke / aggregate := false,
    installer      := (app / installer).value,
    installer / aggregate := false,
    buildWindowsNative / aggregate := false,
    buildWindowsNative := (platformWindows / buildWindowsNative).value
  )
  if (windowsX64) aggregateRoot.aggregate(platformWindows) else aggregateRoot
}
