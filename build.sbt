scalaVersion := "3.9.0"
organization := "com.anjunar"
version      := "0.1.0-SNAPSHOT"

exportJars := false

lazy val openJfxVersion         = "26.0.2"
lazy val scalaEeCdiVersion      = "1.0.0-SNAPSHOT"
lazy val scalaEePropertyVersion = "0.1.0-SNAPSHOT"
lazy val scalaJfxVersion        = "0.1.0-SNAPSHOT"
lazy val scalaTestVersion       = "3.2.20"

lazy val NativeImageSupport = config("nativeImageSupport").hide
lazy val nativeImage        = taskKey[File]("Build the Windows x64 GraalVM native executable")
lazy val buildWindowsNative = taskKey[File]("Build the Windows x64 native library with CMake")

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
      "com.anjunar"   %% "scala-ee-property"  % scalaEePropertyVersion,
      "org.scalatest" %% "scalatest-funsuite" % scalaTestVersion % Test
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

lazy val platformPortable = project
  .in(file("modules/platform-portable"))
  .dependsOn(spi, spiTestkit % Test)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name := "jcommander-platform-portable",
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

// --- JavaFX world (scala-jfx + scala-ee-property-javafx bridge) ---

lazy val ui = project
  .in(file("modules/ui"))
  .dependsOn(presentation)
  .enablePlugins(ScalaEeCdiPlugin)
  .settings(cdiLibrarySettings)
  .settings(
    name                     := "jcommander-ui",
    Test / parallelExecution := false,
    libraryDependencies ++= Seq(
      "com.anjunar"   %% "scala-jfx-controls"       % scalaJfxVersion,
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
    libraryDependencies += "org.scalatest" %% "scalatest-funsuite" % scalaTestVersion % Test
  )

// --- Application assembly (cdiApplication := true) ---

lazy val app = {
  val application = Project("app", file("modules/app"))
  .configs(NativeImageSupport)
  .dependsOn(viewer, vfsLocal, platformPortable, spiTestkit % Test)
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
    libraryDependencies += "org.scalatest" %% "scalatest-funsuite" % scalaTestVersion % Test,
    libraryDependencies ++= Seq(
      "us.hebi.graalvm" % "jfx-static-feature" % "1.1.1"            % NativeImageSupport,
      "us.hebi.graalvm" % "jfx-static-libs"    % s"$openJfxVersion-1" % NativeImageSupport
    ),
    nativeImage := Def.uncached {
      if (openJfxPlatform != "win") sys.error("This native image target builds for Windows x64.")
      val _            = cdiValidate.value
      val library      = (platformWindows / buildWindowsNative).value
      val converter    = fileConverter.value
      val runtimeFiles = (Runtime / fullClasspath).value.map(entry => converter.toPath(entry.data).toFile)
      val staticFx     = update.value.matching(configurationFilter(NativeImageSupport.name))
      val classpath    = (runtimeFiles ++ staticFx).distinct.map(_.getAbsolutePath.replace('\\', '/')).mkString(java.io.File.pathSeparator)
      val output       = (ThisBuild / baseDirectory).value / "target" / "native"
      IO.createDirectory(output)
      IO.copyFile(library, output / WindowsNativeBuild.libraryName)
      val arguments = output / "native-image.args"
      IO.writeLines(
        arguments,
        Seq(
          "-march=compatibility",
          "-H:+UnlockExperimentalVMOptions",
          "-H:IncludeLocales=de,en",
          "-H:-UnlockExperimentalVMOptions",
          "-Djava.awt.headless=false",
          "--enable-native-access=ALL-UNNAMED",
          "-cp",
          "\"" + classpath + "\"",
          "-o",
          "\"" + (output / "JCommander").getAbsolutePath.replace('\\', '/') + "\"",
          (Compile / mainClass).value.get
        )
      )
      val launcher = javaHome.value
        .orElse(sys.env.get("JAVA_HOME").map(file))
        .map(_ / "bin" / "native-image.cmd")
        .filter(_.isFile)
        .map(_.getAbsolutePath)
        .getOrElse("native-image.cmd")
      val exit = scala.sys.process.Process(Seq(launcher, "@" + arguments.getAbsolutePath), (ThisBuild / baseDirectory).value).!
      if (exit != 0) sys.error(s"Native Image exited with code $exit")
      output / "JCommander.exe"
    }
  )
  if (windowsX64) application.dependsOn(platformWindows) else application
}

lazy val root = {
  val aggregateRoot = Project("root", file("."))
  .aggregate(
    domain,
    spi,
    spiTestkit,
    state,
    core,
    presentation,
    vfsLocal,
    platformPortable,
    ui,
    viewer,
    app
  )
  .settings(
    name           := "jcommander-root",
    publish / skip := true,
    Compile / run  := (app / Compile / run).evaluated,
    nativeImage    := (app / nativeImage).value,
    nativeImage / aggregate := false,
    buildWindowsNative / aggregate := false,
    buildWindowsNative := (platformWindows / buildWindowsNative).value
  )
  if (windowsX64) aggregateRoot.aggregate(platformWindows) else aggregateRoot
}
