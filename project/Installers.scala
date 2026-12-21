import sbt.*
import java.nio.file.{Files, Paths}
import scala.sys.process.Process

/** Installers of the native image that `nativeImage` builds (§13). There is no Java runtime in any of them: each
  * system ships its own native executable, built and packaged on that system.
  *   - Windows: an MSI with WiX Toolset 7 (`wix build`) from `packaging/windows/JCommander.wxs`, with the Visual C++
  *     runtime the executable needs beside it.
  *   - macOS: `JCommander.app` in a DMG (`hdiutil`), signed ad hoc where `codesign` exists.
  *   - Linux: a DEB (`dpkg-deb`) and/or an RPM (`rpmbuild`), as the system's tools allow, into `/opt/jcommander` with a
  *     menu entry and the icon in the hicolor theme; and always a tar.gz to unpack anywhere, with a script that adds
  *     the menu entry for the current user.
  * The icon is `packaging/icons` in each system's format.
  */
object Installers {
  sealed trait Os
  object Os {
    case object Windows extends Os
    case object MacOs   extends Os
    case object Linux   extends Os
    def host: Os = {
      val name = sys.props("os.name").toLowerCase(java.util.Locale.ROOT)
      if (name.startsWith("windows")) Windows else if (name.startsWith("mac")) MacOs else Linux
    }
  }

  private val Description = "Two-panel file manager"

  /** The application icon in the format of `os`. */
  def icon(base: File, os: Os): File = os match {
    case Os.Windows => base / "packaging" / "icons" / "jcommander.ico"
    case Os.MacOs   => base / "packaging" / "icons" / "jcommander.icns"
    case Os.Linux   => base / "packaging" / "icons" / "png" / "jcommander-256.png"
  }

  /** The version installers carry: digits and dots of the build's version ("0.1.0-SNAPSHOT" → "0.1.0");
    * `-Djcommander.packageVersion=…` overrides it.
    */
  def packageVersion(version: String): String =
    sys.props.getOrElse("jcommander.packageVersion", version.takeWhile(c => c.isDigit || c == '.').stripSuffix("."))

  /** Builds the installer of the host system from `image`, the folder of the native image, into `dest`.
    * `linuxWindowClass` is the WM_CLASS of the windows on Linux.
    */
  def build(base: File, image: File, version: String, linuxWindowClass: String, dest: File, log: Logger): Seq[File] = {
    val os    = Os.host
    val stage = base / "target" / "installer-stage"
    IO.delete(Seq(dest, stage))
    IO.createDirectory(dest)
    val v = packageVersion(version)
    os match {
      case Os.Windows => Seq(windowsMsi(base, image, v, stage, dest, log))
      case Os.MacOs   => Seq(macDmg(base, image, v, stage, dest, log))
      case Os.Linux =>
        val built = Seq(
          Option.when(onPath("dpkg-deb"))(linuxDeb(linuxTree(base, image, linuxWindowClass, stage / "deb"), v, stage, dest, log)),
          Option.when(onPath("rpmbuild"))(linuxRpm(linuxTree(base, image, linuxWindowClass, stage / "rpm-root"), v, stage, dest, log))
        ).flatten
        if (built.isEmpty) sys.error("Neither dpkg-deb nor rpmbuild is installed: no Linux package can be built.")
        built :+ linuxTarball(base, image, v, linuxWindowClass, stage, dest, log)
    }
  }

  private def onPath(tool: String): Boolean =
    sys.env.getOrElse("PATH", "").split(java.io.File.pathSeparator).exists(dir => new File(dir, tool).canExecute)

  private def run(command: Seq[String], dir: File, log: Logger): Unit = {
    log.info(command.mkString(" "))
    val exit = Process(command, dir).!
    if (exit != 0) sys.error(s"${command.head} exited with code $exit")
  }

  /** The files of the native image that are shipped: the executable and the libraries beside it. */
  private def shipped(image: File, os: Os): Seq[File] = {
    val files = Option(image.listFiles()).toSeq.flatten.filter(_.isFile)
    files.filter { file =>
      val name = file.getName
      os match {
        case Os.Windows => name.endsWith(".exe") || name.endsWith(".dll")
        case Os.MacOs   => name == "JCommander" || name.endsWith(".dylib")
        case Os.Linux   => name == "JCommander" || name.endsWith(".so") || name.contains(".so.")
      }
    }
  }

  private def copyInto(files: Seq[File], dir: File): Unit = {
    IO.createDirectory(dir)
    files.foreach { file =>
      val target = dir / file.getName
      IO.copyFile(file, target)
      if (file.canExecute) target.setExecutable(true, false)
    }
  }

  // --- Windows ---

  /** WiX Toolset 7: `wix build` with the UI extension; the staged folder is harvested by the source's `Files`. */
  private def windowsMsi(base: File, image: File, version: String, stage: File, dest: File, log: Logger): File = {
    val app = stage / "JCommander"
    copyInto(shipped(image, Os.Windows), app)
    copyInto(visualCppRuntime(log), app)
    val wix    = sys.env.get("WIX").map(dir => new File(dir, "bin/wix.exe")).filter(_.isFile).map(_.getAbsolutePath).getOrElse("wix")
    val source = base / "packaging" / "windows" / "JCommander.wxs"
    val msi    = dest / s"JCommander-$version-x64.msi"
    run(
      Seq(
        wix, "build", source.getAbsolutePath,
        "-arch", "x64",
        "-ext", "WixToolset.UI.wixext",
        "-d", s"Version=$version",
        "-d", s"AppDir=${app.getAbsolutePath}",
        "-d", s"PackagingDir=${(base / "packaging").getAbsolutePath}",
        "-o", msi.getAbsolutePath
      ),
      base,
      log
    )
    // WiX writes the symbols next to the package; the installer is the MSI alone.
    IO.delete((dest * "*.wixpdb").get())
    msi
  }

  /** The Visual C++ runtime the native image links against (`vcruntime140`, `msvcp140`), installed beside the program,
    * as Microsoft allows for these redistributable files, so that a Windows without the Visual C++ Redistributable runs
    * it. Taken from the newest Visual Studio's `VC\Redist\MSVC\…\x64\Microsoft.VC14*.CRT`.
    */
  private def visualCppRuntime(log: Logger): Seq[File] = {
    val names = Seq("vcruntime140.dll", "vcruntime140_1.dll", "msvcp140.dll")
    // System.getenv: Windows names environment variables without regard to case, `sys.env` does not.
    val roots = Seq("ProgramFiles", "ProgramFiles(x86)").flatMap(name => Option(System.getenv(name))).distinct.map(dir => file(dir) / "Microsoft Visual Studio")
    val folders = for {
      root    <- roots if root.isDirectory
      release <- Option(root.listFiles()).toSeq.flatten
      edition <- Option(release.listFiles()).toSeq.flatten
      msvc     = edition / "VC" / "Redist" / "MSVC"
      version <- Option(msvc.listFiles()).toSeq.flatten
      crt     <- Option((version / "x64").listFiles()).toSeq.flatten if crt.getName.matches("Microsoft\\.VC14\\d\\.CRT")
    } yield crt
    val newest = folders.filter(dir => names.forall(name => (dir / name).isFile)).sortBy(_.getParentFile.getParentFile.getName).lastOption
    newest match {
      case Some(dir) =>
        log.info(s"Visual C++ runtime from $dir")
        names.map(dir / _)
      case None =>
        log.warn("No Visual C++ runtime found in a Visual Studio installation: the MSI needs the Visual C++ Redistributable on the target system.")
        Nil
    }
  }

  // --- macOS ---

  private def macDmg(base: File, image: File, version: String, stage: File, dest: File, log: Logger): File = {
    val volume   = stage / "dmg"
    val bundle   = volume / "JCommander.app"
    val contents = bundle / "Contents"
    copyInto(shipped(image, Os.MacOs), contents / "MacOS")
    IO.copyFile(icon(base, Os.MacOs), contents / "Resources" / "jcommander.icns")
    IO.write(contents / "Info.plist", infoPlist(version))
    IO.write(contents / "PkgInfo", "APPL????")
    if (onPath("codesign")) run(Seq("codesign", "--force", "--deep", "--sign", "-", bundle.getAbsolutePath), stage, log)
    Files.createSymbolicLink((volume / "Applications").toPath, Paths.get("/Applications"))
    // Apple Silicon and Intel are built separately and lie side by side in a release.
    val arch = if (machine == "aarch64") "arm64" else "x64"
    val dmg  = dest / s"JCommander-$version-$arch.dmg"
    run(
      Seq("hdiutil", "create", "-volname", "JCommander", "-srcfolder", volume.getAbsolutePath, "-ov", "-format", "UDZO", dmg.getAbsolutePath),
      stage,
      log
    )
    dmg
  }

  private def infoPlist(version: String): String =
    s"""<?xml version="1.0" encoding="UTF-8"?>
       |<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
       |<plist version="1.0">
       |<dict>
       |  <key>CFBundleDevelopmentRegion</key><string>en</string>
       |  <key>CFBundleExecutable</key><string>JCommander</string>
       |  <key>CFBundleIconFile</key><string>jcommander.icns</string>
       |  <key>CFBundleIdentifier</key><string>com.anjunar.jcommander</string>
       |  <key>CFBundleInfoDictionaryVersion</key><string>6.0</string>
       |  <key>CFBundleName</key><string>JCommander</string>
       |  <key>CFBundleDisplayName</key><string>JCommander</string>
       |  <key>CFBundlePackageType</key><string>APPL</string>
       |  <key>CFBundleShortVersionString</key><string>$version</string>
       |  <key>CFBundleVersion</key><string>$version</string>
       |  <key>LSApplicationCategoryType</key><string>public.app-category.utilities</string>
       |  <key>LSMinimumSystemVersion</key><string>11.0</string>
       |  <key>NSHighResolutionCapable</key><true/>
       |</dict>
       |</plist>
       |""".stripMargin

  // --- Linux ---

  /** The installed tree: the program in /opt/jcommander, `jcommander` on the PATH, a menu entry and the icons. */
  private def linuxTree(base: File, image: File, windowClass: String, root: File): File = {
    copyInto(shipped(image, Os.Linux), root / "opt" / "jcommander")
    IO.createDirectory(root / "usr" / "bin")
    Files.createSymbolicLink((root / "usr" / "bin" / "jcommander").toPath, Paths.get("/opt/jcommander/JCommander"))
    IO.write(
      root / "usr" / "share" / "applications" / "jcommander.desktop",
      s"""[Desktop Entry]
         |Type=Application
         |Name=JCommander
         |Comment=$Description
         |Exec=/opt/jcommander/JCommander
         |Icon=jcommander
         |StartupWMClass=$windowClass
         |Terminal=false
         |Categories=System;FileTools;FileManager;Utility;
         |""".stripMargin
    )
    Seq(16, 24, 32, 48, 64, 128, 256, 512).foreach { size =>
      IO.copyFile(
        base / "packaging" / "icons" / "png" / s"jcommander-$size.png",
        root / "usr" / "share" / "icons" / "hicolor" / s"${size}x$size" / "apps" / "jcommander.png"
      )
    }
    IO.copyFile(
      base / "packaging" / "icons" / "jcommander.svg",
      root / "usr" / "share" / "icons" / "hicolor" / "scalable" / "apps" / "jcommander.svg"
    )
    root
  }

  /** `jcommander-<version>-linux-<machine>.tar.gz`: the program in one folder that runs where it is unpacked, the
    * icons, and `install-desktop-entry.sh`, which adds the menu entry and the icons to the current user's
    * `~/.local/share` (`--remove` takes them away again).
    */
  private def linuxTarball(base: File, image: File, version: String, windowClass: String, stage: File, dest: File, log: Logger): File = {
    val name = s"jcommander-$version-linux-$machine"
    val dir  = stage / "tar" / name
    copyInto(shipped(image, Os.Linux), dir)
    Seq(16, 24, 32, 48, 64, 128, 256, 512).foreach { size =>
      IO.copyFile(base / "packaging" / "icons" / "png" / s"jcommander-$size.png", dir / "icons" / s"jcommander-$size.png")
    }
    IO.copyFile(base / "packaging" / "icons" / "jcommander.svg", dir / "icons" / "jcommander.svg")
    val script = dir / "install-desktop-entry.sh"
    IO.write(script, linuxDesktopEntryScript(windowClass))
    script.setExecutable(true, false)
    IO.write(
      dir / "README.txt",
      s"""JCommander $version for Linux ($machine)
         |
         |Run ./JCommander from this folder; it needs no installation and no Java.
         |./install-desktop-entry.sh adds it to your application menu; ./install-desktop-entry.sh --remove undoes that.
         |
         |Needed from the system: GTK 3, OpenGL (libGL), libXtst, libXxf86vm, FreeType and Fontconfig, which JavaFX uses.
         |""".stripMargin
    )
    val tarball = dest / s"$name.tar.gz"
    run(Seq("tar", "--owner=0", "--group=0", "-czf", tarball.getAbsolutePath, "-C", (stage / "tar").getAbsolutePath, name), stage, log)
    tarball
  }

  /** The script of the tar.gz that writes the menu entry for the folder it stands in. */
  private def linuxDesktopEntryScript(windowClass: String): String = {
    val sizes = "16 24 32 48 64 128 256 512"
    Seq(
      "#!/bin/sh",
      "# Adds JCommander to the application menu of the current user, for the program in this folder.",
      "# Run it again after moving the folder; --remove takes the entry and the icons away.",
      "set -eu",
      "here=$(cd \"$(dirname \"$0\")\" && pwd)",
      "data=${XDG_DATA_HOME:-$HOME/.local/share}",
      "entry=\"$data/applications/jcommander.desktop\"",
      "if [ \"${1:-}\" = \"--remove\" ]; then",
      "  rm -f \"$entry\" \"$data/icons/hicolor/scalable/apps/jcommander.svg\"",
      s"  for size in $sizes; do rm -f " + "\"$data/icons/hicolor/${size}x${size}/apps/jcommander.png\"; done",
      "else",
      s"  for size in $sizes; do",
      "    mkdir -p \"$data/icons/hicolor/${size}x${size}/apps\"",
      "    cp \"$here/icons/jcommander-$size.png\" \"$data/icons/hicolor/${size}x${size}/apps/jcommander.png\"",
      "  done",
      "  mkdir -p \"$data/icons/hicolor/scalable/apps\" \"$data/applications\"",
      "  cp \"$here/icons/jcommander.svg\" \"$data/icons/hicolor/scalable/apps/jcommander.svg\"",
      "  cat > \"$entry\" <<EOF",
      "[Desktop Entry]",
      "Type=Application",
      "Name=JCommander",
      s"Comment=$Description",
      "Exec=\"$here/JCommander\"",
      "Icon=jcommander",
      s"StartupWMClass=$windowClass",
      "Terminal=false",
      "Categories=System;FileTools;FileManager;Utility;",
      "EOF",
      "fi",
      "if command -v update-desktop-database >/dev/null 2>&1; then update-desktop-database \"$data/applications\" || true; fi",
      ""
    ).mkString("\n")
  }

  private def machine: String = sys.props("os.arch") match {
    case "amd64" | "x86_64"  => "x86_64"
    case "aarch64" | "arm64" => "aarch64"
    case other               => other
  }

  private def linuxDeb(tree: File, version: String, stage: File, dest: File, log: Logger): File = {
    val arch = machine match {
      case "x86_64"  => "amd64"
      case "aarch64" => "arm64"
      case other     => other
    }
    val sizeKb = (Path.allSubpaths(tree).map(_._1).filter(_.isFile).map(_.length).sum + 1023) / 1024
    IO.write(
      tree / "DEBIAN" / "control",
      s"""Package: jcommander
         |Version: $version
         |Section: utils
         |Priority: optional
         |Architecture: $arch
         |Maintainer: Anjunar
         |Installed-Size: $sizeKb
         |Depends: libgtk-3-0t64 | libgtk-3-0, libgl1, libxtst6, libxxf86vm1, libfreetype6, libfontconfig1
         |Description: $Description
         | JCommander is a two-panel file manager, delivered as a native executable.
         |""".stripMargin
    )
    val deb = dest / s"jcommander_${version}_$arch.deb"
    run(Seq("dpkg-deb", "--build", "--root-owner-group", tree.getAbsolutePath, deb.getAbsolutePath), stage, log)
    deb
  }

  private def linuxRpm(root: File, version: String, stage: File, dest: File, log: Logger): File = {
    val top  = stage / "rpm"
    val spec = top / "SPECS" / "jcommander.spec"
    IO.write(
      spec,
      s"""Name: jcommander
         |Version: $version
         |Release: 1
         |Summary: $Description
         |License: Proprietary
         |BuildArch: $machine
         |AutoReqProv: no
         |Requires: gtk3, mesa-libGL, libXtst, libXxf86vm, freetype, fontconfig
         |%global debug_package %{nil}
         |%global __os_install_post %{nil}
         |
         |%description
         |JCommander is a two-panel file manager, delivered as a native executable.
         |
         |%install
         |cp -a ${root.getAbsolutePath}/. %{buildroot}/
         |
         |%files
         |/opt/jcommander
         |/usr/bin/jcommander
         |/usr/share/applications/jcommander.desktop
         |/usr/share/icons/hicolor/*/apps/jcommander.png
         |/usr/share/icons/hicolor/scalable/apps/jcommander.svg
         |""".stripMargin
    )
    run(
      Seq("rpmbuild", "-bb", "--define", s"_topdir ${top.getAbsolutePath}", "--define", s"_rpmdir ${dest.getAbsolutePath}", spec.getAbsolutePath),
      stage,
      log
    )
    val rpms = (dest ** "*.rpm").get()
    rpms.headOption.getOrElse(sys.error("rpmbuild wrote no .rpm"))
  }
}
