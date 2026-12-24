# Handover: `JCommander`

## Laufende Arbeit: Zählen und Fortschritt der Aufträge · Stand 2026-12-23

- **Anzeige:** `OperationEvent.Scanning(OperationCount)` meldet während des Zählens Dateien, Ordner und Bytes, `OperationJob.counted` hält sie. Danach zeigt `JobPanel.metricsText` Prozent, Einträge und Bytes. Löschen misst nach Einträgen statt nach Bytes.
- **Abbrechen:** Ein beim Zählen abgebrochener Auftrag hat keine Gesamtzahl, deshalb lief sein Balken endlos weiter. `JobPanel.meterValue` hält ihn an. Gelöscht wird nach dem Abbrechen nichts mehr (Test in `FileOperationsSpec`).
- **Tempo:** Das Zählen fragte jeden Eintrag einzeln ab (`operationEntry`, unter Windows mehrere Dateizugriffe je Datei). `VfsSession.operationEntries` liest den Ordner einmal; lokal kommen die Attribute unter Windows aus dem Verzeichnis selbst (`Files.walkFileTree`). Nur Ordner werden weiter einzeln auf Junctions geprüft.
- **Papierkorb unter Windows** (gemessen in GitHub Actions, 40.000 Dateien): `IFileOperation` sieht sich zuerst jeden Eintrag an (4 s, ein `UpdateProgress` je Eintrag, abbrechbar) und verschiebt den Ordner dann in einem Schritt (8 s, ohne jede Meldung, nicht abbrechbar). `jcn_shell_op_progress` (ABI 4) und `TrashProgress` geben beides weiter; `JobPanel` zeigt erst Prozent der geprüften Einträge, dann „Wird in den Papierkorb verschoben …“ mit laufendem Balken. Kommt das Abbrechen zu spät, liegt der Ordner im Papierkorb und „Rückgängig“ holt ihn zurück.
- Patrick hat das schnellere Zählen unter Windows bestätigt (2026-12-23). Die Tests zu Dateioperationen (mit Junction), Papierkorb und lokalen Dateien laufen unter Windows (GitHub Actions) durch.
- Patrick hat die Anzeige beim Papierkorb unter Windows abgenommen (2026-12-24).

## Laufende Arbeit: RAR lesen und schreiben (Port von rars) · Stand 2026-12-23

- Neues Modul `modules/rar` (`jcommander-rar`): ein Port von [rars](https://github.com/bitplane/rars) (Rust, Stand `d80044b`) nach Scala, nur Stdlib. Liest RAR 1.3 bis 7: gepackt, solide, mehrteilig, verschlüsselt, selbstentpackend. `junrar` ist entfernt.
- **Schreiben (nur RAR 5):** `RarWriter` mit `Pack50` (LZ77 mit Hash-Ketten und günstigster Zerlegung, Filter für x86-Code und Differenzen automatisch, Wörterbuch bis 8 MB, bei soliden Archiven bis 32 MB). Alt+F5 legt mit dem Namen `*.rar` ein neues Archiv an; `RarArchiveBackend.rewrite` ändert vorhandene. Dabei bleiben die gepackten Daten unveränderter Einträge, wie sie sind (samt Rechten und Streams), nur solide Archive werden neu gepackt.
- **Schreibgeschützt bleiben** Archive, die sonst etwas verlören (`RarArchive.canRewrite`): RAR 1.3 bis 4, mehrteilige, gesperrte, selbstentpackende und beschädigte Archive, solche mit Wiederherstellungsdaten, verschlüsselten Namen oder unbekannten Blöcken. Archive mit verschlüsselten Einträgen sperrt `RarArchiveBackend`, weil neue Einträge unverschlüsselt daneben lägen.
- **Passwortabfrage:** `PromptedPasswords` fragt über `Interaction.askSecret` (`SecretKind.Archive`), beim Öffnen nur, wenn die Namen verschlüsselt sind, sonst beim ersten Lesen eines Eintrags. Richtige Passwörter bleiben bis zum Programmende im Speicher, nie im Kennworttresor. Schnellansicht und Inhaltssuche laufen mit `Cancel.unattended` und fragen nicht. RAR 1.3 bis 4 speichert keinen Prüfwert, deshalb wird dort zur Probe der kleinste verschlüsselte Eintrag ausgepackt. `DefaultMountManager` öffnet Sitzungen jetzt außerhalb seiner Sperre, damit ein offener Dialog keine anderen Ordner blockiert.
- **Lizenz:** Das Modul bleibt unter Apache 2.0 (`modules/rar/LICENSE`, `NOTICE`), der Rest von JCommander unter MIT. Neue Dateien dort nur aus rars oder selbst ableiten, nie aus UnRAR, 7-Zip oder junrar.
- **Bewusst weggelassen:** Schreiben von Passwörtern, Volumes und Wiederherstellungsdaten, Reparieren, Lesen über Schäden hinweg, fremde RAR-3-Filterprogramme (nur die sechs von RAR selbst; andere melden `Unsupported`).
- **Geprüft:** Testarchive von rars (Prüfsummen), 16 mit rars erzeugte Archive aller Formate (rund 23 MB Inhalt, bytegenau verglichen), rund 44.000 zufällig beschädigte Archive ohne Absturz.
- **ZIP und 7z mit Passwort:** Commons Compress entschlüsselt kein ZIP, deshalb macht das `ZipDecryption` selbst: ZipCrypto und AES nach WinZip (AE-1, AE-2), gepackt als Stored, Deflate, Deflate64 oder BZip2. PKWAREs starke Verschlüsselung geht nicht. ZIP legt die Kodierung des Passworts nicht fest, probiert werden UTF-8, windows-1252, IBM850 und IBM437. `SevenZipLayout` liest den 7z-Kopf, weil Commons Compress erst nach dem Lesen sagt, ob ein Eintrag verschlüsselt ist (vorher galten solche Archive fälschlich als beschreibbar). 7z hat keinen Prüfwert, zur Probe wird der Anfang des Blocks ausgepackt. Bei nicht soliden Archiven leitet Commons Compress den Schlüssel je Block neu ab: 300 kleine Dateien brauchen etwa 11 s.
- **Offen:** Native Image und Installer mit dem neuen Modul bauen.

## Laufende Arbeit: Releases mit JReleaser · Stand 2026-12-21

- `jreleaser.yml` (JReleaser 1.27.0) und Job „GitHub release (JReleaser)“ in `installers.yml` ersetzen `gh release create`. Entwurf mit Installern, `checksums_sha256.txt` und Changelog (Commits seit dem vorigen Tag, ohne Merge-Commits).
- *Actions → Installers → Run workflow* mit Haken **release** baut alles und legt Tag `v<version aus build.sbt>` plus Entwurf an, ohne Tag-Push von Hand. Ein gepushtes Tag `v*` funktioniert weiter.
- **1.0.2** ist so am 2026-12-21 erschienen. Dabei gefunden: JReleaser pusht für einen Entwurf kein Tag (es entstand erst beim Veröffentlichen) und findet bestehende Entwürfe nicht. Jetzt setzt der Workflow das Tag, und ein erneuter Lauf ergänzt den Entwurf per `gh release upload`. Das Apple-Silicon-Image blieb im ersten Lauf in der Analyse hängen, der zweite war grün.
- **Offen:** Tag und Ergänzen eines Entwurfs beim nächsten Release in Actions prüfen.

## Laufende Arbeit: WinGet, Scoop, Homebrew · Stand 2026-12-21

- `packages.yml` erzeugt mit JReleaser die Manifeste, testet sie auf Windows und macOS und veröffentlicht sie nach jedem veröffentlichten Release (ARCHITECTURE §13). Für ein vorhandenes Release: *Actions → Packages → Run workflow* mit Tag und Haken **publish**.
- **1.0.2** ist seit 2026-12-21 in Scoop (`anjunar/scoop-bucket`) und Homebrew (`anjunar/homebrew-tap`). WinGet: [microsoft/winget-pkgs#513666](https://github.com/microsoft/winget-pkgs/pull/513666) wartet auf Microsoft.
- **Offen:** den Pull Request bei Microsoft begleiten (CLA, Prüfung), danach `winget install Anjunar.JCommander` ins README.

## Laufende Arbeit: Linux-Desktop-Integration für 1.0.1 · Stand 2026-12-21

**Auftrag (2026-12-21):** die berechtigten Punkte einer Kritik zur Linux-Version beheben, Ziel 1.0.1. Zweig `claude/linux-desktop-fixes`, Release 1.0.0 unverändert.

- **Fensterrahmen:** `Main.enableWindowHeader` schaltet das HeaderBar-Preview nur noch unter Windows und macOS ein (`Main.ownWindowFrame`). Unter Linux bleibt die Dekoration des Fenstermanagers (Schatten, Knopfreihenfolge, Shade, Fensterregeln); der eigene Kopf ist eine Leiste darunter. Dialoge lassen dann ihren Kopf weg (`DialogChrome`, Stilklasse `native-title`), der Titel steht im nativen Rahmen. `-Djavafx.enablePreview=true` holt den eigenen Rahmen zurück.
- **Knopfreihenfolge:** `DesktopConventions` setzt unter Plasma (`XDG_CURRENT_DESKTOP` enthält KDE oder `KDE_FULL_SESSION`) die KDE-Reihenfolge, sonst bleibt die von JavaFX. Such- und Vergleichsdialog erzwingen kein `BUTTON_ORDER_NONE` mehr; „Als Tab öffnen“ und „Synchronisieren“ sind `OK_DONE`, aber nicht Enter-Knopf. Host-Key-Dialog: bei geändertem Schlüssel ist Abbrechen der Enter-Knopf und hat den Fokus.
- **Kontextmenü des Systems:** `ShellService.hasContextMenu` (nur Windows), `CommandSet.offered`/`CommandRegistry.offered`; Menüs und Palette lassen nicht angebotene Befehle weg (`CommanderServices.offeredItems`).
- **Eigenschaften:** `EntryPropertiesReader` + `Interaction.showProperties`: Name, Ort, Typ, Inhaltstyp, Größe, Inhalt, Zeiten, Besitzer, Gruppe, Rechte; Rechte lokal per Kästchen änderbar. Neue Texte in allen 16 Sprachen.
- **D-Bus:** `SessionBus` spricht das Protokoll selbst über den Unix-Socket (kein `gdbus` mehr), eine Verbindung für die Programmdauer. `LauncherEntryIntegration` sendet darüber den Fortschritt und `showNotification` (org.freedesktop.Notifications). `PlatformIntegration` meldet Ende/Fehler einer Dateioperation, wenn kein JCommander-Fenster den Fokus hat (`DesktopPresence`, in der UI `FxDesktopPresence`).
- **Pakete:** zusätzlich `jcommander-<version>-linux-<arch>.tar.gz` mit `install-desktop-entry.sh`; Workflow lädt es hoch und hängt es an den Release-Entwurf. README: Linux-Verhalten und Barrierefreiheit (Orca erreicht JavaFX unter Linux nicht).
- **Geprüft** in einem Linux-Container mit Xvfb: `app/cdiValidate`, alle Tests; der D-Bus-Test läuft gegen einen echten `dbus-daemon`. **Offen:** von Hand auf Plasma prüfen (Rahmen, Knopfreihenfolge, Taskleistenbalken, Benachrichtigung), Native Image und tar.gz in GitHub Actions bauen.

## Laufende Arbeit: Ember 3 (Word- und Markdown-Editor) · Stand 2026-12-18, 11:25

> Dieser Abschnitt wird während der Arbeit fortgeschrieben. Alles darunter beschreibt den Stand **vor** der Integration.

**Auftrag (2026-12-18):** „So Ember ist fertig, bitte in den JCommander integrieren“. Umfang und Aufbau stehen in [ARCHITECTURE.md](ARCHITECTURE.md) §10.1. Committet im Zweig `claude/project-thread-6tvkni`, getrennt vom Ausbau der Lizenzierung und vom Linux-Build.

### Stand: eingebaut, Abnahme von Hand offen

- **F4** öffnet .docx/.dotx im Word-Fenster und .md/.markdown im Markdown-Editor, sonst den Texteditor. **F3 und Schnellansicht** zeigen Word-Dokumente nur zum Lesen. Code: `modules/document` (`DocumentWindow`, `MarkdownWindow`, `WordMode`, `WordDocuments`, `DocumentPictures`), Editor-Wahl in `viewer/ContentEditors.scala` und `FxViewerLauncher.edit`.
- **Embers Texte in allen 16 Sprachen** (Auftrag des Eigentümers vom 2026-12-18): Menüband, Dialoge und Statusleiste des Word-Fensters und das Markdown-Feld. Code: `document/EmberLanguages.scala`, `Languages.catalogWith`, in Ember `ember-languages`; dort auch Monatsnamen, Datumsformate und Abschnittsnamen in den Modulen `field`, `page-actions` und `section`.
- **Einstellung „Autor in Dokumenten“** (`viewer.author`), alle neuen Texte in 16 Sprachen.
- **Versionen:** alles von Maven Central: scala-ee-Familie `1.1.0`, scala-ee-ui `1.1.1` (bringt `FxRuntime.applicationIcons` und `launch(icons = …)`, die `Main` braucht) und Ember `3.5.0` (Stand `ce819f3`), beide am 2026-12-18 veröffentlicht. JCommander braucht keine lokalen Snapshots in `~/.ivy2/local` mehr.

### Geprüft (2026-12-18)

| Prüfung | Ergebnis |
| --- | --- |
| `sbt --server "app/cdiValidate" "Test/testOnly *"` | 133 Beans, 0 Fehler, 0 Warnungen; 295 Tests bestanden, 0 fehlgeschlagen, 3 übersprungen wie zuvor |
| davon `document/Test` | 20 Tests, die meisten in echten Fenstern: Laden mit Tabelle und Bild, Tippen, Speichern, Verlustabfrage mit allen drei Antworten, Autor, leere und kaputte Datei, Nur-Lesen-Ansicht, Farben nach Thema, Markdown mit Front Matter, rohem HTML und Bildern, Embers Texte in allen Sprachen |
| `sbt --server nativeImageSmoke` | Native Image mit dem Endstand gebaut, Rauchtest mit DOCX-Durchlauf bestanden; `target/native-image/JCommander.exe` hat jetzt 168 MB (vor Ember rund 92 MB) |
| Aussehen | Bilder beider Fenster und der Ansicht angesehen, Word und Markdown hell und dunkel in Ordnung; das Word-Fenster auch auf Französisch, Japanisch und Russisch |
| Ember, Zweig `fx-theme-colors` | `testJVM`: 2.841 Tests bestanden, 0 fehlgeschlagen, 1 übersprungen; dazu die Scala.js-Tests der geänderten Module |

### Nächste Schritte

1. **Erledigt (2026-12-18): Ember 3.5.0 und scala-ee-ui 1.1.1 sind auf Maven Central**, `build.sbt` nennt die fertigen Versionen. Geprüft mit leerer Ivy-Ablage und leerem Download-Cache: JCommander baut und testet nur mit dem, was im Netz liegt. Das Native Image ist mit den fertigen Versionen noch nicht neu gebaut.
2. **In der EXE von Hand prüfen:** Tippen mit Akzent- und Tottasten, Eingabemethoden, Zwischenablage, Drucken, Schriften, F4 und F3 aus dem Hauptfenster.
3. **Dateien aus Microsoft Word** öffnen, ändern, speichern und in Word wieder öffnen. Auf diesem Rechner gibt es kein Word; geprüft sind nur selbst gebaute DOCX.
4. **Übersetzungen von Muttersprachlern lesen lassen.** Embers Texte in 14 Sprachen (alle außer Deutsch und Englisch) hat noch niemand gegengelesen. Sie liegen in Ember unter `ember-languages`, je Sprache eine Datei. Embers vier Dokumentvorlagen gibt es nur auf Deutsch und Englisch.

### Worauf zu achten ist

- Kein `Path.of(URI)`: Es zieht über `FileSystemProvider.installedProviders` den Anbieter von smbj in das Native Image und bricht den Build ab. `DocumentPictures` nimmt `new File(uri).toPath`.
- Das Profil zum Einlesen muss das **mit Seiten** sein: `options.pages.get.profile(options.profile)`.
- Ein anderes Dokument heißt ein anderer `FxDocumentEditor`; der Editor wird nicht neu befüllt. Ohne gesetzten Cursor ist das Menüband grau, deshalb setzt `DocumentWindow` ihn beim Öffnen an den Anfang.
- `viewer` hat schon einen `DocumentMode` (Markdown- und HTML-Vorschau); der für Word heißt `WordMode`.
- Ein ins Dokument eingefügtes Bild von außerhalb des Dokumentordners lässt den Export vermutlich mit einer Fehlermeldung scheitern (im Code gesehen, nicht getestet).
- Ember ist gegen OpenJFX 25.0.5.1 gebaut, JCommander nutzt 26.0.2. Tests und Rauchtest zeigen keine Unverträglichkeit.

---

## Aktueller Stand · 2026-12-06

Der Stufenplan aus [ARCHITECTURE.md](ARCHITECTURE.md) (§16, Phasen 1 bis einschließlich 8) ist im Multi-Modul-Build vollständig umgesetzt und kompiliert sowie testet grün.

- **Schichten & Skelett (Phase 1):** Strikte Classpath-Trennung ohne JavaFX in `domain`, `spi`, `state`, `core` und `presentation`; JavaFX liegt ausschließlich in `ui`, `viewer` und `app`. Zwei-Panel-Layout mit Tabs, aktiver/Ziel-Rolle, lokaler VFS-Navigation, natürlicher Sortierung, Markierungen, Schnellsuche, persistenter Sitzung (`config.json` inkl. `.bak`, `.corrupt`-Quarantäne und `config.json.lock` für Zweitinstanzen) sowie eigenem Fensterkopf (`WindowHeaderBar` auf `StageStyle.EXTENDED`).
- **Dateioperationen & Jobs (Phase 2):** `JobManager` mit Hintergrund-Ausführung, Pause/Fortsetzen/Abbruch, Staging-Dateien (`.jcommander-part-*`), Konfliktdialogen (Überschreiben, Überspringen, Umbenennen, Zusammenführen inkl. Job-Scope), F2-Inline-Umbenennen, F5/F6/F7/F8/Entf, internem und OS-Datei-Clipboard sowie Drag & Drop.
- **Windows nativ via FFM (Phase 3):** Versionierte C++20-DLL `jcommander_native.dll` (`native/`, ABI 3, 34 Exporte) mit aus einer Quelle generierten `MethodHandle`-Bindings (`WindowsFunction.scala`) und GraalVM-Reachability-Metadaten (`reachability-metadata.json` über [project/WindowsNativeBuild.scala](project/WindowsNativeBuild.scala)). Enthält `CopyFile2`/atomares `SetFileInformationByHandle`, `ReadDirectoryChangesW`, `IFileOperation` (Papierkorb & UAC-Elevation), Shell-Icons, Eigenschaften/Kontextmenü/`.lnk`-Auflösung, `CF_HDROP`-Clipboard mit Cut-Flag, Windows Credential Manager (`SecretStore`), ConPTY (`PtyService`) und Taskleisten-Fortschritt (`ITaskbarList3` auf eigenem STA-Thread).
- **Viewer (F3), QuickView (`Ctrl+Q`) & Editor (F4) (Phase 4):** Modul `viewer` mit 7 priorisierten `ViewerMode`-Beans (Streaming-Text, Streaming-Hex, Bild inkl. Blättern durch Geschwisterbilder, CSV/TSV-Tabelle, JSON/YAML/TOML/XML-Baum, Markdown/HTML-Vorschau, Code mit Syntax-Highlighting), eingebettetem `QuickView`-Panel sowie nicht-modalem `EditorWindow` auf `scala-ee-ui-javafx-richtext` (`CodeEditor` / `jfx.incubator.richtext` `CodeArea`) mit Erhalt von Encoding und Zeilenenden, Suchen/Ersetzen und Gehe-zu-Zeile.
- **Archive als VFS (Phase 5):** Rein JVM-basierter `ArchiveVfsProvider` über `ContainerAccess` (transparent auch für verschachtelte Archive und Archive auf SFTP), zentralem Zip-Slip-Schutz und impliziten Verzeichnissen. Lesen & Schreiben (`archive.pack` / Session-Sync) für ZIP, 7z, RAR 5, TAR und TAR.GZ; Lesen für TBZ2, TXZ, ISO 9660 (inkl. Joliet) und RAR 1.3 bis 7 (Modul `rar`).
- **Weitere Views, Dateisuche & Terminal (Phase 6):** Verzeichnisbaum (`FolderTreeModel` auf `lazyTreeView` mit `drives`-Kopplung), Kurz- und Miniaturansicht (`Brief`, `Thumbnails`), Laufwerks-/Verzeichnis-Info (`Info`), asynchrone Dateisuche (`Alt+F7` mit Glob/Regex, Größe/Datum, Streaming-Inhaltssuche und Live-Trefferliste in `search:<id>`-Tabs) sowie eingebettetes Terminal (`TerminalView` aus `scala-ee-ui-javafx-terminal` + plattformspezifisches `PtyService`).
- **SFTP (Phase 7):** `SftpVfsProvider` (`com.github.mwiede:jsch`) mit Session-Sharing über den `MountManager`, `known_hosts`-Prüfung (App-Konfigurationsverzeichnis + `~/.ssh/known_hosts` read-only) über `Interaction.trustHostKey`, Passwort- und Public-Key-Authentifizierung (inkl. Passphrase und `SecretStore`-Integration unter `sftp:<id>`) sowie transparentem Reconnect.
- **WebDAV, S3 & SMB (2026-12-08):** Modul `vfs-http` (`webdav`, `s3`) nur mit dem HTTP-Client und StAX des JDK: PROPFIND im Strom, Basic/Digest (RFC 7616), Bereichsanfragen, Signatur V4 ohne SDK mit Region je Bucket, Multipart-Upload und Kopieren auf dem Server; ein TLS-Zertifikat, dem das System nicht traut, wird wie ein Host-Key bestätigt (`known_certificates`). Modul `vfs-smb` über `com.hierynomus:smbj 0.15.0` (+ `slf4j-nop`), erstes Segment ist die Freigabe, NTLM oder Gast, einmaliger Neuaufbau einer abgerissenen Verbindung. `RemoteProfile` hat `protocol`, `tls`, `region` (Migration `RemoteProtocolsAdded`, config-Version 4); der Verbinden-Dialog wählt das Protokoll. `--smoke-test` prüft WebDAV und S3 gegen einen Loopback-Server und smbj bis zur abgewiesenen Verbindung. Optionaler Live-Test: `JCOMMANDER_SMB_TEST=user:passwort@host/freigabe`.
- **Linux, macOS & Packaging (Phase 8):** Reine JVM/CLI-Backends ohne nativen C-Code in `platform-linux` (Mount-Tabelle, Freedesktop-Trash, GNOME-Clipboard, `gio`, `pkexec`, `secret-tool`, `script`-PTY, Icon-Themes, Unity `LauncherEntry`) und `platform-macos` (`/Volumes`, Finder/Trash/Elevation via `osascript`, `security`-Keychain, BSD-`script`-PTY, Dock-Fortschritt). Auslieferung nur als Native Image (seit 2026-12-08, kein jpackage mehr): `nativeImage` (mit `us.hebi.graalvm:jfx-static-*`), `nativeImageSmoke` (`--smoke-test`) und `installer` (MSI mit WiX 7, DMG, DEB/RPM).
- **Sprachen (2026-12-08):** 16 Sprachen der Oberfläche (en, de, es, fr, it, nl, pl, pt-BR, sv, tr, cs, ru, uk, ja, ko, zh-CN) als `Translation`-Objekte in `ui/i18n`, je 587 Texte; Einstellung `general.locale` = `system` folgt der Anzeigesprache des Systems. Pluralregeln für ru/uk/pl/cs (drei Formen) und ja/ko/zh (eine Form) in `Languages.pluralRule`. Zuvor hartkodierte Texte (Typspalte, Dauer im Auftragsfenster, Tastennamen in Tooltips, Tab als CSV-Trenner, Gründe von „nicht unterstützt“, Fehler des Betrachters) laufen jetzt über den Katalog. Eine neue Sprache: Objekt nach dem Muster von `German`, Eintrag in `Languages.all` und in `nativeImageLocales` (build.sbt). Arabisch/Hebräisch (RTL) sind zurückgestellt, siehe ARCHITECTURE §12.5.

### Geprüft (Stand 2026-12-06)

| Prüfung | Ergebnis |
| --- | --- |
| `sbt --server "app/cdiValidate"` | **Bestanden:** `level=application`, `beans=103`, `errors=0`, `warnings=0` (`bootstrap-ms=655`) |
| `sbt --server "Test/testOnly *"` | **26 Suiten bestanden**, **127 Tests grün**, **0 fehlgeschlagen**, **1 gecancelt** (`SftpOperationsSpec`: Symlink-Anlage unter Windows ohne Symlink-Privileg via `assume` übersprungen) |
| End-to-End-Start & UI (`CommanderStartupSpec`) | **Bestanden:** Produktions-Einstieg `Main.main` öffnet JavaFX-Fenster, prüft Markieren, Tab-Anlage, F5-Kopieren & F6-Verschieben inkl. Erhalt von NTFS Alternate Data Streams über die native Windows-Engine, Datei-Watcher, F2-Umbenennen und Speichern der `config.json` |
| Übersetzungs-Vollständigkeit (`UiTextsSpec`) | **Bestanden (2026-12-08):** Alle registrierten `@Command`-IDs, Enums und `VfsError`-Meldungen besitzen Titel und Übersetzungen; jede der 15 Übersetzungen deckt dieselben 587 Nachrichten ab wie Deutsch, mit den Platzhaltern der englischen Quelle und der richtigen Zahl an Wortformen; Pluralformen für ru/pl/cs, Systemsprache und `nativeImageLocales` geprüft |
| Native Artefakte unter `target/` | `target/native/windows-x64/jcommander_native.dll` (ABI 3, im Test-Gate aktiv geladen), `target/native-image/JCommander.exe` (Native Image, rund 92 MB, GUI-Programm mit Symbol, gebaut 2026-12-08) und `target/installer/JCommander-0.1.0-x64.msi` (rund 30 MB, ohne Java-Laufzeit) |

---

## 1. Festgelegte Entscheidungen & Abhängigkeiten

| Thema | Entscheidung / Stand |
| --- | --- |
| Packages | `com.anjunar.jcommander.{domain, spi, state, core, presentation, vfs.*, platform.*, ui, viewer, app}` |
| Toolchain | Scala `3.9.0`, sbt `2.1.2`, OpenJFX `26.0.2`, GraalVM / JDK `25.0.4.1` |
| Lokale Ivy-Artefakte (`~/.ivy2/local`) | `scala-ee-cdi` (`1.0.0-SNAPSHOT`), `scala-ee-reflection` (`1.0.1-SNAPSHOT`, Plugin `1.0.0`), `scala-ee-property` & `scala-ee-property-javafx` (`1.0.0-SNAPSHOT`), `scala-ee-ui-javafx` / `-controls` / `-richtext` / `-terminal` (`1.0.0-SNAPSHOT`, Nachfolger von scala-jfx) |
| Externe Bibliotheken | `commons-compress 1.28.0`, `org.tukaani:xz 1.10` (`vfs-archive`); `com.github.mwiede:jsch 2.28.9` + `apache.sshd 2.20.1 % Test` (`vfs-sftp`); `commonmark 0.24.0`, `jsoup 1.18.3`, `snakeyaml-engine 2.9`, `openjfx:jfx-incubator-input` & `jfx-incubator-richtext` (`viewer`); `us.hebi.graalvm:jfx-static-* 25.0.2` (`app` Native Image Windows) |
| Reaktives Modell | `scala-ee-property` (`Property`, `ListProperty`, `computed`) in `state`, `core`, `presentation`; Adaption auf JavaFX ausschließlich in `ui` und `viewer` über `scala-ee-property-javafx` + `FxScope` (`ComponentBridge.scala`) |
| CDI & Proxy-Regeln (`R131`) | Compile-Zeit-Synthese (`cdiApplication := true` nur in `app`). `@ApplicationScoped`-Service-Traits erben **nicht** von `java.lang.AutoCloseable` (deklarieren `def close(): Unit` direkt) und nutzen `Cancel => A` statt `Cancel ?=> A`, damit Scala-EE-Proxies ohne `final`-Konflikt generiert werden |
| Backend-Auswahl | `@Candidate` + `@Backend(id, os, priority, native)`; `BackendSelector` filtert per Metadaten vor der Instanziierung und fällt bei `probe()`-Fehlern oder `--portable` sauber auf `platform-portable` zurück |
| Windows-Native-Brücke | C-ABI (`jcn_*`, ABI-Version 3) über Java 25 FFM (`Linker.nativeLinker()`); Exporttabelle in [project/WindowsNativeBuild.scala](project/WindowsNativeBuild.scala) generiert sowohl `WindowsFunction.scala` als auch `reachability-metadata.json` |
| Fensterkopf | Eigene Titelleiste über `scala-ee-ui-javafx` `WindowHeaderBar` (`StageStyle.EXTENDED`); `Main` setzt `-Djavafx.enablePreview=true` automatisch, sofern nicht explizit `-Djavafx.enablePreview=false` übergeben wurde |

---

## 2. Build-, Start- & Prüf-Befehle

> **Wichtig:** Immer `sbt --server ...` verwenden, **niemals** `sbtn`. In sbt 2 ist `test` mit `testQuick` verknüpft; für das vollständige Abnahme-Gate immer `"Test/testOnly *"` ausführen.

```powershell
# Vollständiges Abnahme-Gate (CDI-Validierung + alle 26 Testsuiten)
sbt --server "app/cdiValidate" "Test/testOnly *"

# Anwendung im Entwicklungsmodus starten (baut unter Windows vorab jcommander_native.dll)
sbt --server run
sbt --server "run --portable"
sbt --server "run --config C:\Temp\jc-config.json C:\ C:\Users"

# Einzelne Module gezielt testen
sbt --server "presentation/Test/testOnly *"
sbt --server "vfsArchive/Test/testOnly *"
sbt --server "vfsSftp/Test/testOnly *"
sbt --server "platformWindows/Test/testOnly *"

# Windows-DLL separat per CMake bauen -> target/native/windows-x64/jcommander_native.dll
sbt --server buildWindowsNative

# Auslieferungs-Artefakte bauen und prüfen
sbt --server installer          # Rauchtest, dann MSI/DMG/DEB/RPM des Systems -> target/installer
sbt --server nativeImage        # -> target/native-image/JCommander(.exe) (benötigt GraalVM, unter Windows VS x64 Tools)
sbt --server nativeImageSmoke   # führt JCommander.exe --smoke-test <tempDir> aus
```

### Optionale Umgebungsvariablen für erweiterte Tests

- `CMAKE`: Pfad zu `cmake.exe`, falls weder im `PATH` noch unter `target/native-tools/cmake-*/bin` vorhanden.
- `JCOMMANDER_VERIFY_CROSS_VOLUME_DIR`: Pfad auf einem zweiten Laufwerk für `CommanderStartupSpec`, um echte Cross-Volume-Moves unter Windows zu verifizieren.
- `JCOMMANDER_VERIFY_NATIVE_DRAG=1`: Aktiviert den physischen AWT/FX-Robot-Drag-&-Drop-Test in `CommanderStartupSpec` (bewegt den echten Mauszeiger; Fenster darf währenddessen nicht verdeckt sein).

### Erwartete Konsolenmeldungen (keine Fehler)

- `WARNUNG: Unsupported JavaFX configuration: classes were loaded from 'unnamed module'` — erwartete JavaFX-Meldung im Classpath-Betrieb ([ARCHITECTURE.md](ARCHITECTURE.md) §14).
- `WARNING: sun.misc.Unsafe::objectFieldOffset has been called by scala.runtime.LazyVals$` — bekannte Scala-3.9-Stdlib-Warnung unter JDK 25.
- `SLF4J: Failed to load class "org.slf4j.impl.StaticLoggerBinder"` — erwarteter Rückfall auf den NOP-Logger durch `apache.sshd` in Tests.
- `[reflection] info R122 ... classes are outside the selection and not described` — normale Info-Ausgabe von `scala-ee-reflection` für nicht-annotierte Test- und Hilfsklassen (`reflectionScope := Annotated`).
- Gelegentliche `java.util.ConcurrentModificationException` in `sbt.internal.WorkerProxy` (`WorkerExchange.scala:297`) — bekannter harmloser Race im internen Worker-Output-Proxy von sbt `2.1.2` bei parallelen geforkten Test-JVMs; hat keinen Einfluss auf Testlauf oder Exit-Code.

---

## 3. Modul- und Datei-Inventar

### sbt-Teilprojekte ([build.sbt](build.sbt))

| Modul (`modules/*`) | Wichtigste Dateien / Klassen | Inhalt & Verantwortung | Tests (bestanden) |
| --- | --- | --- | --- |
| `domain` (`domain`) | `Location`, `EntryAndSort`, `FileOperations`, `MessagesErrorsAndPlatform`, `Search` | Reine Werttypen (nur Scala-Stdlib): `Location`/`RootRef`-URI-Modell, natürliche Sortierung, `Cancel`/`CancelToken`, `VfsError`, `Message`, Glob-/Regex- und Streaming-Inhaltsfilter | `DomainSpec`, `SearchMatcherSpec` (**14**) |
| `spi` (`spi`) | `BackendAnnotations`, `VfsSpi`, `OperationEngine`, `LocalFileTransfer`, `PlatformAndInteractionPorts`, `ExtendedPorts` | Ports & Qualifizierer (`@Candidate`, `@Backend`), `VfsProvider`/`VfsSession`, `VolumeService`, `DirectoryWatcher`, `TrashService`, `ElevationService`, `ShellService`, `IconService`, `FileClipboard`, `SecretStore`, `TerminalService`, `PtyService`, `DesktopIntegration`, `Interaction` | *(über Testkit & Provider geprüft)* |
| `spiTestkit` (`spi-testkit`) | `TestDoubles`, `VfsProviderContractSuite` | Wiederverwendbare Vertrags-Testsuite für alle `VfsProvider` sowie In-Memory-Doubles (`MemoryVfsProvider`, synchroner `TestAppThread`, deterministischer `Tasks`-Ersatz) | `MemoryVfsContractSpec` (**2**) |
| `state` (`state`) | `StateModel`, `StateCodec` (`JsonStateCodec`), `StateMigrations`, `StateStore` | Reaktiver `AppState` auf `@reflect`-Klassen, `config.json` über `scala-ee-json-mapper` mit In-Place-Merge und Migrationen, atomares Speichern mit `.bak`, Quarantäne defekter Konfigurationen und Dateisperre `config.json.lock` | `StateCodecAndStoreSpec` (**6**) |
| `core` (`core`) | `BackendSelection`, `VfsAndTasks`, `ViewsAndWorkspace`, `CommandsAndKeymap`, `Phase1Commands`, `Jobs`, `LocalOperationEngine`, `StreamOperationEngine`, `OperationCommands`, `ClipboardCommands`, `Content`, `ResourcesAndAccess`, `PlatformIntegration`, `Search`, `ViewCommands`, `keymap.default.json` | `BackendSelector`, `MountManager`, `Workspace`/`PanelHandle`, `@Command`-Registry & `Keymap`, `JobManager`, lokaler & Streaming-Transfer (inkl. Archive/SFTP), `ContainerAccess`, `RemoteProfiles`, Dateisuche (`SearchService`) | `CoreSpec`, `SearchSpec`, `RemoteProfilesSpec` (**5**) |
| `presentation` (`presentation`) | `FileListModel`, `MoreViews`, `SearchModel` | JavaFX-freie ViewModels: `FileListModel` (Async-Load, Off-Thread-Sortierung, Filter, QuickSearch, Inline-Rename, DisplayModes), `FolderTreeModel`, `QuickViewModel`, `InfoModel`, `TerminalModel`, `SearchModel` | `FileListModelSpec`, `FolderTreeModelSpec`, `SearchModelSpec` (**5**) |
| `vfsLocal` (`vfs-local`) | `LocalVfsProvider` | `java.nio.file`-basierter Provider für `RootRef.Local`, inkl. DOS-/POSIX-Attributen, Symlink-Erkennung und Staging-Schreibmodus | `LocalVfsContractSpec` (**2**) |
| `rar` (`rar`) | `RarArchive`, `RarWriter`, `Headers*`, `Unpack15`/`20`/`29`/`50`, `Pack50`, `Ppmd7`, `*Cipher`, `VolumeNames` | RAR lesen (1.3 bis 7) und schreiben (RAR 5), Scala-Port von rars unter Apache 2.0, nur Scala-Stdlib | `RarArchiveSpec`, `RarWriterSpec` (**95**) |
| `vfsArchive` (`vfs-archive`) | `ArchiveVfsProvider`, `ArchiveBackend`, `ArchiveIndex`, `ArchiveIo`, `ZipArchiveBackend`, `ZipDecryption`, `TarArchiveBackend`, `SevenZipArchiveBackend`, `SevenZipLayout`, `IsoArchiveBackend`, `RarArchiveBackend` | Archiv-VFS über `ContainerAccess`, Zip-Slip-Schutz, Generationen-Referenzzählung für offene Reader, Lesen/Schreiben für ZIP/7z/RAR 5/TAR/TAR.GZ, Lesen für TBZ2/TXZ/ISO/RAR 1.3 bis 7 | `ArchiveDetectionSpec`, `ArchiveReadSpec`, `ArchiveWriteSpec`, `ArchiveZipContractSpec`, `ArchivePasswordSpec` (**47**) |
| `vfsSftp` (`vfs-sftp`) | `SftpVfsProvider`, `SftpVfsSession`, `SftpConnection`, `SftpHostKeys`, `SftpSupport` | SFTP über `mwiede/jsch` mit Kanal-Pool, Reconnect, `known_hosts`-Verwaltung, Passwort-/Public-Key-Auth und `SecretStore` | `SftpAuthSpec`, `SftpOperationsSpec`, `SftpVfsContractSpec` (**25** + 1 Symlink-Skip) |
| `platformPortable` (`platform-portable`) | `PortableBackends`, `PortableExtras`, `NioDirectoryWatcher` | Reine JVM-Fallbacks (`priority = 0`) für alle Plattform-Ports (`java.awt.Desktop`, `WatchService`, `FileStore`, No-Op-Fallbacks für Elevation/SecretStore/PTY) | *(über Core- & App-Specs geprüft)* |
| `platformWindows` (`platform-windows`) | `WindowsLibrary`, `WindowsBackends`, `WindowsShellBackends`, `WindowsPty`, generiertes `WindowsFunction` | FFM-Anbindung an `jcommander_native.dll` für Volumes, Watcher, `CopyFile2`-Engine, `IFileOperation` (Trash/UAC), Shell-Icons/Menüs/Links, Clipboard, Credential Manager, ConPTY und Taskbar | `WindowsBackendsSpec`, `WindowsShellBackendsSpec` (**15**) |
| `platformLinux` (`platform-linux`) | `LinuxVolumes`, `FreedesktopTrash`, `LinuxDesktop`, `LinuxSession`, `IconThemes`, `SystemTools` | `/proc/self/mountinfo`, XDG-Trash, GNOME-Clipboard, `gio`, `pkexec`, `secret-tool`, `script`-PTY, Freedesktop-Icon-Themes, D-Bus `LauncherEntry` | `LinuxBackendsSpec` (**8**) |
| `platformMacos` (`platform-macos`) | `MacBackends`, `SystemTools` | `/Volumes` + `df`, Finder/Trash/Admin-Prompt via `osascript`, `security`-Keychain (Hex), BSD-`script`-PTY, Dock-Progress | `MacBackendsSpec` (**6**) |
| `ui` (`ui`) | `CommanderWindow`, `CommanderWindows`, `FileListRenderer`, `MoreRenderers`, `FileListDragAndDrop`, `FxFileClipboard`, `FxInteraction`, `JobPanel`, `SearchDialog`, `SystemIcons`, `CommanderIcons`, `PanelAnchors`, `i18n/{Texts,Languages,Translation,RuntimeTexts}` + eine Datei je Sprache (`German`, `French`, … `ChineseSimplified`), `commander.css`, `commander-light.css` | Komplette `scala-ee-ui-javafx`-Oberfläche: Hauptfenster mit Menü-/Toolbar/Funktionsleiste, `SplitPane`-Baum, `TabPane`, Tabellen-/Kurz-/Miniatur-/Baum-/Info-/Terminal-Renderer, Job-Popover, Suchdialog, Verbindungs-/Passwort-/Konfliktdialoge, Dark-/Light-Theme, Übersetzungen in 16 Sprachen | *(über `CommanderStartupSpec` & `UiTextsSpec` geprüft)* |
| `viewer` (`viewer`) | `ContentModel`, `ViewerModes`, `ViewerPane`, `QuickView`, `ViewerWindows` | Inhalts-Erkennung (`ContentProbe`), 7 `ViewerMode`-Implementierungen, eingebetteter `QuickViewRenderer` (`Ctrl+Q`), eigenständige F3-Viewer- und F4-Editor-Fenster (`FxViewerLauncher`) | *(über CDI-Validierung integriert)* |
| `app` (`app`) | `Main`, `SmokeTest` | Produktions-Einstiegspunkt (`cdiApplication := true`), CLI-Parsing (`--portable`, `--config`, `--smoke-test`), Container-Lebenszyklus und geordnetes Herunterfahren | `CommanderStartupSpec`, `FileOperationsSpec`, `SmokeTestSpec`, `UiTextsSpec` (**12**) |

### Native Windows-Bibliothek (`native/` & `project/`)

- [native/CMakeLists.txt](native/CMakeLists.txt) & [native/include/jcommander_native.h](native/include/jcommander_native.h): C-Header mit strikt flachen Signaturen (`int`, `void*`) und ABI-Version `3`.
- `native/src/windows/*.cpp`: `volumes.cpp`, `watch.cpp`, `fileops.cpp`, `shell.cpp`, `icons.cpp`, `clipboard.cpp`, `credentials.cpp`, `pty.cpp`, `sta.cpp` (dedizierter STA-Thread für `ITaskbarList3` & `FindWindowExW` ohne globales `HWND`-Caching), `common.hpp`.
- [project/WindowsNativeBuild.scala](project/WindowsNativeBuild.scala): Zentrale Definition aller 34 Exporte; erzeugt beim Kompilieren von `platform-windows` automatisch `WindowsFunction.scala` und `reachability-metadata.json` und kapselt den CMake-Release-Build.

---

## 4. Bekannte Lücken, Abweichungen & Offene Punkte

1. **Erledigt (2026-12-18):** [README.md](README.md) beschreibt den aktuellen Stand.
2. **Git-Arbeitsbaum uncommittet:**
   Auf dem Initial-Commit `e9c8bdb` liegen sämtliche Änderungen und neuen Module (`modules/*`, `native/*`, `project/WindowsNativeBuild.scala`, aktualisierte [ARCHITECTURE.md](ARCHITECTURE.md) und [build.sbt](build.sbt)) uncommittet im Working Tree. Zudem müssen die lokalen Snapshots in `~/.ivy2/local` (insbesondere `scala-ee-ui-javafx*` inkl. `scala-ee-ui-javafx-richtext` und `scala-ee-ui-javafx-terminal`) präsent bleiben.
3. **Oberfläche auf macOS kaum geprüft:**
   GitHub Actions baut DMG, DEB und RPM, und der Rauchtest des Native Image besteht dort (2026-12-18). Unter Linux hat Patrick JCommander getestet (2026-12-20); das Linux-Native-Image hat kein AWT und zeigt daher eigene Symbole statt der Theme-Symbole. Die Oberfläche unter macOS ist noch nicht systematisch von Hand geprüft. Unter macOS treten die AWT-Backends im Native Image zurück (Finder-Symbole, Dock-Fortschritt), bis Native Image AWT dort unterstützt.
4. **Keine isolierten Unit-Specs im Modul `viewer`:**
   `viewer` ist über `app/cdiValidate` verdrahtet, besitzt aber noch kein eigenes `src/test/scala`-Verzeichnis für gezielte Modultests der einzelnen `ViewerMode`-Parser (CSV/TSV, JSON/YAML/TOML/XML, Hex-Fensterung, Encoding-/Zeilenumbruch-Roundtrip in `EditorText`).
5. **Architektonisch bewusst zurückgestellte Punkte ([ARCHITECTURE.md](ARCHITECTURE.md) §17 „Offen“):**
   - **JSON-Mapper:** erledigt (2026-12-08): `JsonStateCodec` auf `scala-ee-json-mapper` hat `ReflectiveStateCodec` und `JsonAst` hinter dem `StateCodec`-Trait abgelöst; `StateModel` und `StateStore` blieben unverändert.
   - **Native-Image-Tiefe:** `SmokeTest` (`--smoke-test`) verifiziert im AOT-Binary aktuell CDI-Start, lokales VFS-Listing und die native Kopier-Engine ohne Fenster. Eine gezielte Native-Image-Prüfung für JSch-SFTP (JCA/Kryptografie-Reflexion) und die JavaFX-Incubator-`CodeArea` (`jfx.incubator.richtext`) unter SubstratVM steht noch aus.
   - **Optionale Erweiterungen bei Bedarf:** Out-of-Process-Helper für instabile Drittanbieter-Shell-Extensions im Windows-Kontextmenü (§12.7).

---

## 5. Empfohlene nächste Schritte

1. **Erledigt (2026-12-18):** [README.md](README.md) aktualisiert.
2. **Gezielte Tests für `viewer` ergänzen:** Kompakte Headless-Tests für `ContentProbe`, `EditorText` (BOM/UTF-8/CRLF-Erhalt) und die strukturierten Daten-Modi (`TableMode`, `TreeDataMode`, `HexMode`) anlegen.
3. **Installer auf macOS prüfen:** (Linux erledigt, 2026-12-20) DMG aus GitHub Actions installieren und das Programm gegen F3/F4 (`CodeArea`), Systemsymbole und eine SFTP-Verbindung prüfen.
4. **Git-Stand sichern:** Nach Sichtung in saubere Commits überführen (in `scala-ee-ui` ebenso wie in `jcommander`).
