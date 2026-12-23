# JCommander

A native, keyboard-driven two-panel file manager (orthodox / Commander style) for Windows, Linux and macOS, written in Scala 3 and JavaFX. It ships as a standalone GraalVM native executable — no Java runtime required — and is modelled on [RCommander](https://github.com/anjunar/rust-commander). The design and its decisions are described in [ARCHITECTURE.md](ARCHITECTURE.md), the state of the work in [HANDOVER.md](HANDOVER.md) (both in German).

**[Download latest release](https://github.com/anjunar/jcommander/releases/latest)** ·
**[Installation](#installation)** ·
**[Features](#features)** ·
**[Built with Scala EE](https://github.com/anjunar/scala-ee)**

![JCommander](jcommander.png)

JCommander is developed on Windows x64 and tested on Windows x64 and Linux. The Linux packages and the macOS installers (Apple Silicon and Intel) are built by GitHub Actions and pass the smoke test. On Linux, the native image has no AWT, so JCommander uses its own icons instead of the icons of the desktop theme. The user interface on macOS has had little testing by hand yet.

## Installation

Prebuilt native installers (no Java runtime required) are published on the [latest release](https://github.com/anjunar/jcommander/releases/latest) page.

| Platform | Package manager | Direct download |
| --- | --- | --- |
| **Windows (x64)** | [Scoop](https://scoop.sh) (see below) | [MSI installer](https://github.com/anjunar/jcommander/releases/latest) |
| **macOS (Apple Silicon & Intel)** | [Homebrew](https://brew.sh) (see below) | [DMG (arm64 / x64)](https://github.com/anjunar/jcommander/releases/latest) |
| **Linux (x64)** | — | [DEB / RPM / portable tar.gz](https://github.com/anjunar/jcommander/releases/latest) |

On Windows, [Scoop](https://scoop.sh) installs JCommander:

```powershell
scoop bucket add anjunar https://github.com/anjunar/scoop-bucket
scoop install anjunar/jcommander
```

On macOS, [Homebrew](https://brew.sh) does. The second command allows the first start, because the app is not notarized by Apple:

```sh
brew install --cask anjunar/tap/jcommander
xattr -dr com.apple.quarantine /Applications/JCommander.app
```

On Linux, unpack the `.tar.gz` anywhere and run `JCommander` (with optional `./install-desktop-entry.sh` for menu entry and icons), or install the `.deb` / `.rpm` package.

## Features

**Panels and views.** Each panel has its own tabs, paths, sort orders, cursor and marks. Besides the table there are a brief view, thumbnails, a folder tree, an info view and a quick view. Window size, panel layout and tabs are stored in `config.json`. Open folders show changes in the file system automatically.

**File operations.** They run one after another in a job queue. Running jobs can be paused and cancelled in the main window. On conflicts, folders can be merged, and a decision can be applied to further entries of the same kind in the same job. Renaming, moving and moving to the trash can be undone, the last of these only if the system's trash supports restoring.

**Drag and drop.** Files can be dragged between panels or onto a folder. Marked entries are dragged together if the drag starts on a marked entry. Dropping starts the same copy and move jobs as the keyboard. On Windows, Ctrl forces a copy and Shift forces a move between JCommander panels or folders. Files from other applications are copied when dropped into JCommander.

**Viewer (F3) and quick view (Ctrl+Q).** They show text and hex even for very large files, as well as images, CSV/TSV as a table, JSON, YAML, TOML and XML as a tree, Markdown and HTML as a preview, code with syntax highlighting, and Word documents read-only.

**Editor (F4).** Word documents (.docx, .dotx) and Markdown files open in an editor of their own, all other files in the text editor. If a Word document cannot be preserved completely, JCommander asks before saving. The name used for comments and changes is defined in the settings. The editor comes from the sister project [`scala-ee-ui-ember`](https://github.com/anjunar/scala-ee-ui-ember) ([live demo](https://anjunar.github.io/scala-ee-ui-ember/)).

**Archives.** They can be entered like folders, even when nested. ZIP, 7z, RAR 5, TAR and TAR.GZ can be read and written, but encrypted archives cannot be changed. RAR archives of all other versions from 1.3 to 7 can be read, including solid and multi-volume ones. They are read-only, as are RAR 5 archives that are locked, split into volumes, or have a recovery record or encrypted names. TAR.BZ2, TAR.XZ and ISO are read-only too. For encrypted RAR archives JCommander asks for the password and remembers it until it is closed. Encrypted entries in ZIP and 7z archives are listed but cannot be read yet. Alt+F5 packs into a new archive, Alt+F9 unpacks.

**Servers.** F11 connects to SFTP, WebDAV, S3 and SMB. Connections are saved as profiles. Passwords are not kept in `config.json` but in the system's secret store, if there is one. Unknown host keys, and TLS certificates the system does not trust, have to be confirmed.

**File search (Alt+F7).** It searches by name (glob or regex), content, size and date, including inside archives and on servers. Results appear as they are found and can be opened as a tab.

**Terminal (F9).** An embedded terminal opens in the current folder. The system's own terminal can be started from the menu.

**More tools.** Compare and synchronize folders, compare two files, rename multiple files, calculate and verify checksums, add your own programs.

**Languages.** The user interface is available in 16 languages: English, German, Spanish, French, Italian, Dutch, Polish, Portuguese (Brazil), Swedish, Turkish, Czech, Russian, Ukrainian, Japanese, Korean and Chinese (simplified). By default it follows the display language of the system, or English if that language is not available. A fixed language can be chosen in the settings (F1).

The user interface is built on the [Scala EE](https://github.com/anjunar/scala-ee) family ([documentation](https://docs.anjunar.com/en)): [`scala-ee-ui`](https://github.com/anjunar/scala-ee-ui) (`scala-ee-ui-javafx`), [Scala EE CDI](https://github.com/anjunar/scala-ee-cdi) to create and connect the services, and [Scala EE Reflection](https://github.com/anjunar/scala-ee-reflection) to generate their metadata at build time (zero `java.lang.reflect`, zero manual GraalVM reachability config).

## Building from source

You need JDK 25, sbt 2 and a desktop with a display. All libraries come from Maven Central, including `scala-ee-ui` 1.1.1 and Ember 3.5.0. The native image and the installers require GraalVM 25 as the JDK. Always call sbt with `--server`, not through `sbtn`.

```powershell
sbt --server run
```

Portable mode, a configuration file of your own and both start paths are optional.

```powershell
sbt --server 'run --portable --config C:/Temp/jcommander.json C:/Temp D:/Projects'
```

## Platform backends

In addition to the portable backends, the build includes those of the system it runs on. In automatic mode, JCommander picks the system's own backends and falls back to the portable ones where one is not available. `--portable` uses only the portable ones.

### Windows

On Windows x64, the library `jcommander_native.dll` handles drive information, folder watching, file transfers, the recycle bin, elevation, icons, the context menu, the clipboard, credentials and the embedded terminal, among other things. If the DLL is missing or its ABI does not match, automatic mode picks the portable backends.

Local copies of regular files use `CopyFile2`, which also keeps additional data streams on NTFS. JCommander puts the copy in place at the target only after the transfer has succeeded. When moving to another volume, JCommander deletes the source only after the copy has succeeded. Setting `settings.platform.backends.fileOperations` to `nio` selects the portable file transfer.

The DLL can be built locally with CMake and a C++ toolchain for Windows x64.

```powershell
sbt --server buildWindowsNative run
```

The build puts the DLL into `target/native/windows-x64`, which is where a start through sbt looks for it. A packaged application loads `jcommander_native.dll` from the folder of the executable. The JDK system property `jcommander.native.library` overrides the path. If CMake is not on the `PATH`, the environment variable `CMAKE` can hold the path to its executable.

### Linux and macOS

Neither needs a native library of its own. They call programs of the system, for example `gio`, `pkexec` and `secret-tool` on Linux or `osascript` and `security` on macOS, or stay within the JVM.

On Linux, JCommander keeps the window manager's title bar and frame, so shadows, the button order, shading and window rules of the desktop apply; its own header becomes a bar below it (`-Djavafx.enablePreview=true` brings back JavaFX's client-side frame). Dialog buttons follow KDE's order on Plasma and GNOME's order elsewhere. Progress on the task bar button (Unity LauncherEntry, as the Plasma task manager and Dash to Dock read it) and a desktop notification when a file operation ends in the background go over one connection to the D-Bus session bus. Linux has no system context menu for files that another program could open, so that entry is not offered there; Properties is JCommander's own dialog, with owner, group, times and editable permissions.

### Accessibility

JavaFX talks to screen readers on Windows (UI Automation, for example Narrator) and on macOS (VoiceOver). On Linux, JavaFX has no bridge to AT-SPI, so Orca cannot read JCommander's windows. This is a limit of the toolkit, not something the application can switch on.

## Installers

JCommander is shipped only as a native image, without a Java runtime. Native Image cannot compile for another system, so each installer is built on its own system.

| Command | Result |
| --- | --- |
| `sbt --server nativeImage` | Executable and libraries in `target/native-image` |
| `sbt --server nativeImageSmoke` | Builds the native image and runs the smoke test without a window |
| `sbt --server installer` | Native image, smoke test and installer in `target/installer` |

| System | Installer | Also required |
| --- | --- | --- |
| Windows x64 | MSI | Visual Studio with the C++ tools for x64, CMake, WiX Toolset 7 with the extension `WixToolset.UI.wixext` |
| macOS (Apple Silicon, Intel with GraalVM 25.0.1) | DMG | Xcode command line tools |
| Linux | DEB and/or RPM, and a tar.gz | C toolchain, development packages for GTK 3, X11 and OpenGL, `dpkg-deb` and/or `rpmbuild` |

The package version follows the version of the build; `-Djcommander.packageVersion=…` overrides it. The installers are not signed with a certificate, and the DMG is only signed ad hoc. macOS therefore blocks the first start of a downloaded copy. After moving JCommander to Applications, this command allows it:

```sh
xattr -dr com.apple.quarantine /Applications/JCommander.app
```

The tar.gz needs no installation: unpack it anywhere and start `JCommander` in its folder. `install-desktop-entry.sh` in the same folder adds the menu entry and the icons for the current user, and `--remove` takes them away again. The DEB and RPM install to `/opt/jcommander` with a menu entry; they depend on the GTK 3, OpenGL and X11 libraries that JavaFX links against.

The Linux build also runs in Docker. The image in [packaging/linux](packaging/linux/Dockerfile) contains GraalVM, sbt and all packages. Docker needs at least 12 GB of memory for it. The DEB, RPM and tar.gz end up in `target/linux/installer`.

```powershell
docker build -t jcommander-linux-build packaging/linux
```

```powershell
docker run --rm -v "${PWD}:/src:ro" -v jcommander-linux-cache:/root/.cache -v "${PWD}/target/linux:/out" jcommander-linux-build
```

### Releases

GitHub Actions builds all installers and [JReleaser](https://jreleaser.org) ([jreleaser.yml](jreleaser.yml)) turns them into a draft GitHub release with a changelog and `checksums_sha256.txt`. Start *Actions → Installers → Run workflow* with system `all` and **release** ticked: the version comes from `build.sbt`, and the workflow creates the tag `v<version>` on the commit that was built. Pushing a tag `v1.2.3` also works; then the version comes from the tag. If a DMG is missing because its build failed, *Re-run failed jobs* adds it to the draft. The draft is published by hand. The workflow *Packages* then tests the packages for Scoop, Homebrew and WinGet and publishes them.

## Keyboard

| Key | Action |
| --- | --- |
| Tab, Enter, ← / → | Switch panel, open, go to the parent folder / into the folder under the cursor |
| Alt+← / Alt+→ / Ctrl+\ | Back, forward, to the root |
| Ctrl+T / Ctrl+W / Ctrl+Tab | Open, close or switch tabs |
| Ctrl+N / Ctrl+Shift+N | New window, move the tab to a new window |
| Alt+F1 / Alt+F2 | Choose the drive or root on the left / right |
| Insert or Space / * / Ctrl+A | Mark the entry and move on, invert the marks, mark all |
| + / − (numeric keypad) | Mark by pattern, unmark by pattern |
| Ctrl+F3 to Ctrl+F6 | Sort by name, type, date or size |
| Ctrl+F1 / Ctrl+F2 / Ctrl+Shift+F1 | Brief view, table, thumbnails |
| Ctrl+F8 / Ctrl+L / Ctrl+Q | Folder tree, info, quick view |
| Ctrl+R / Ctrl+. / Ctrl+U | Refresh, show or hide hidden files, swap panels |
| F1 / Alt+Enter | Open the settings or the file properties |
| F2, Enter, Escape | Rename in the name column, apply, cancel |
| Ctrl+M | Rename multiple files |
| F3 / F4 | View, edit |
| F5 / Shift+F5 / F6 | Copy, copy under a new name, move |
| F7 / Shift+F4 | Create a folder or an empty file |
| F8 or Delete / Shift+F8 or Shift+Delete | Move to the trash or delete permanently |
| Ctrl+Z | Undo the last rename, move or move to the trash |
| Ctrl+C / Ctrl+X / Ctrl+V | Copy, cut, paste |
| Alt+F5 / Alt+F9 | Pack into an archive, unpack an archive |
| Alt+F7 or Ctrl+Shift+F | Search for files |
| Shift+F2 / Ctrl+Shift+F2 / Ctrl+Shift+D | Synchronize folders, mark differences, compare two files |
| F9 / Ctrl+` | Open the embedded terminal, focus the terminal |
| F11 | Connect to a server |
| Ctrl+J | Show the jobs |
| Ctrl+D | Open the favorites |
| Shift+F10 | Open the context menu |
| Ctrl+Shift+P | Open the command palette |
| F10 | Quit |

The defaults are in [keymap.default.json](modules/core/src/main/resources/com/anjunar/jcommander/core/keymap.default.json). Individual keys can be overridden in `config.json`.

## Testing

```powershell
sbt --server 'app/cdiValidate' 'Test/testOnly *'
```

The JavaFX test needs a display. The build validates the CDI deployment before it runs the tests.

`sbt --server buildWindowsNative 'platformWindows/Test/testOnly *'` uses the real DLL to test the ABI, drive information, watching Unicode paths, and copying, moving and cancelling.

To test F6 across volumes, `JCOMMANDER_VERIFY_CROSS_VOLUME_DIR` can be set to a writable folder on a different volume than the system's temp folder.

The native drag-and-drop test on Windows uses the mouse pointer and can be enabled separately.

```powershell
$env:JCOMMANDER_VERIFY_NATIVE_DRAG = '1'
sbt --server 'app/testOnly *CommanderStartupSpec'
Remove-Item Env:JCOMMANDER_VERIFY_NATIVE_DRAG
```

## License

JCommander is available under the [MIT License](LICENSE). Third-party libraries included in the native installers (such as OpenJDK, OpenJFX, Apache Commons Compress, JSch, XZ for Java, commonmark, jsoup and SnakeYAML Engine) carry their own licenses. The RAR support in `modules/rar` is a Scala port of [rars](https://github.com/bitplane/rars) and is available under the [Apache License 2.0](modules/rar/LICENSE); see its [NOTICE](modules/rar/NOTICE).
