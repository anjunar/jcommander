# JCommander

Dateimanager mit zwei Panels in Scala 3 und JavaFX für Windows, Linux und macOS. Als Vorlage dient RCommander. Aufbau und Entscheidungen stehen in [ARCHITECTURE.md](ARCHITECTURE.md), der Arbeitsstand in [HANDOVER.md](HANDOVER.md).

Entwickelt und geprüft wird bisher unter Windows x64. Die Backends für Linux und macOS sind gebaut, das Native Image und die Installer sind dort aber noch nicht erprobt.

## Funktionen

**Panels und Ansichten.** Jedes Panel hat eigene Tabs, Pfade, Sortierungen, Cursor und Markierungen. Neben der Tabelle gibt es Kurzansicht, Miniaturansicht, Verzeichnisbaum, Info und Schnellansicht. Fenstergröße, Panel-Layout und Tabs werden in `config.json` gespeichert. Offene Ordner zeigen Änderungen am Dateisystem automatisch an.

**Dateioperationen.** Sie laufen nacheinander in einer Auftragswarteschlange. Im Hauptfenster lassen sich laufende Aufträge pausieren und abbrechen. Bei Konflikten können Ordner zusammengeführt und Entscheidungen für weitere gleichartige Einträge im selben Auftrag übernommen werden. Umbenennen, Verschieben und Löschen in den Papierkorb lassen sich rückgängig machen, Letzteres nur, wenn der Papierkorb des Systems das Wiederherstellen erlaubt.

**Drag & Drop.** Dateien lassen sich zwischen Panels oder auf einen Ordner ziehen. Markierte Einträge werden gemeinsam gezogen, wenn der Zug auf einem markierten Eintrag beginnt. Das Ablegen ruft dieselben Kopier- und Verschiebeaufträge wie die Tastatur auf. Unter Windows erzwingt Strg eine Kopie und Umschalt das Verschieben zwischen JCommander-Panels oder Ordnern. Dateien aus externen Anwendungen werden beim Ablegen in JCommander kopiert.

**Betrachter (F3) und Schnellansicht (Strg+Q).** Sie zeigen Text und Hex auch bei sehr großen Dateien, außerdem Bilder, CSV/TSV als Tabelle, JSON, YAML, TOML und XML als Baum, Markdown und HTML als Vorschau, Code mit Syntaxhervorhebung und Word-Dokumente nur zum Lesen.

**Editor (F4).** Word-Dokumente (.docx, .dotx) und Markdown-Dateien öffnen sich in einem eigenen Editor, alle anderen Dateien im Texteditor. Kann ein Word-Dokument nicht vollständig erhalten werden, fragt JCommander vor dem Speichern. Den Namen für Kommentare und Änderungen legen die Einstellungen fest. Der Editor stammt aus dem Schwesterprojekt `scala-ee-ui-ember`.

**Archive.** Sie lassen sich wie Ordner betreten, auch verschachtelt. ZIP, 7z, TAR und TAR.GZ werden gelesen und geschrieben, verschlüsselte ZIP- und 7z-Archive nicht geändert. TAR.BZ2, TAR.XZ, ISO und RAR 4 werden nur gelesen. RAR 5 wird nicht unterstützt. Alt+F5 packt in ein neues Archiv, Alt+F9 entpackt.

**Server.** F11 verbindet mit SFTP, WebDAV, S3 und SMB. Verbindungen werden als Profile gespeichert. Passwörter stehen nicht in `config.json`, sondern im Geheimnisspeicher des Systems, sofern es einen gibt. Unbekannte Host-Keys und TLS-Zertifikate, denen das System nicht traut, müssen bestätigt werden.

**Dateisuche (Alt+F7).** Gesucht wird nach Name (Glob oder Regex), Inhalt, Größe und Datum, auch in Archiven und auf Servern. Treffer erscheinen laufend und lassen sich als Tab öffnen.

**Terminal (F9).** Ein eingebettetes Terminal öffnet sich im aktuellen Ordner. Das Terminal des Systems lässt sich über das Menü starten.

**Weitere Werkzeuge.** Verzeichnisse vergleichen und abgleichen, zwei Dateien vergleichen, mehrere Dateien umbenennen, Prüfsummen berechnen und prüfen, eigene Programme einbinden.

**Sprachen.** Die Oberfläche gibt es in 16 Sprachen: Englisch, Deutsch, Spanisch, Französisch, Italienisch, Niederländisch, Polnisch, Portugiesisch (Brasilien), Schwedisch, Türkisch, Tschechisch, Russisch, Ukrainisch, Japanisch, Koreanisch und Chinesisch (vereinfacht). Voreingestellt ist **Systemstandard**: Die Oberfläche folgt der Anzeigesprache des Systems (sonst Englisch). In **F1 → Einstellungen** lässt sich eine feste Sprache wählen.

Die Oberfläche verwendet `scala-ee-ui-javafx`. Scala EE CDI erstellt und verbindet die Dienste, Scala EE Reflection erzeugt beim Build deren Metadaten.

## Start

Voraussetzungen sind JDK 25, sbt 2 und ein Desktop mit Display. Alle Bibliotheken kommen von Maven Central, darunter `scala-ee-ui` 1.1.1 und Ember 3.5.0. Für das Native Image und die Installer muss das JDK eine GraalVM 25 sein. sbt wird immer mit `--server` aufgerufen, nicht über `sbtn`.

```powershell
sbt --server run
```

Optional lassen sich der portable Modus, eine eigene Konfigurationsdatei und beide Startpfade angeben.

```powershell
sbt --server 'run --portable --config C:/Temp/jcommander.json C:/Temp D:/Projekte'
```

## Plattform-Backends

Der Build nimmt neben den portablen Backends die des Systems auf, auf dem er läuft. Im Automatikmodus wählt JCommander die systemeigenen Backends und fällt auf die portablen zurück, wenn eines nicht verfügbar ist. `--portable` verwendet nur die portablen.

### Windows

Unter Windows x64 übernimmt die DLL `jcommander_native.dll` unter anderem Laufwerksinformationen, Verzeichnisüberwachung, Dateiübertragungen, Papierkorb, Rechteerhöhung, Symbole, Kontextmenü, Zwischenablage, Anmeldeinformationen und das eingebettete Terminal. Bei fehlender DLL oder nicht passender ABI wählt der Automatikmodus die portablen Backends.

Lokale Kopien regulärer Dateien verwenden `CopyFile2` und erhalten auf NTFS auch zusätzliche Datenströme. JCommander stellt die Kopie erst nach erfolgreicher Übertragung am Ziel bereit. Beim Verschieben auf einen anderen Datenträger löscht JCommander die Quelle erst nach erfolgreichem Kopieren. Mit `settings.platform.backends.fileOperations` auf `nio` lässt sich gezielt die portable Dateiübertragung auswählen.

Mit CMake und einer C++-Toolchain für Windows x64 lässt sich die DLL lokal bauen.

```powershell
sbt --server buildWindowsNative run
```

Der Build legt die DLL unter `target/native/windows-x64` ab. Beim Start über sbt wird sie dort gesucht. Eine gepackte Anwendung lädt `jcommander_native.dll` aus dem Verzeichnis der ausführbaren Datei. Eine explizite JDK-System-Property `jcommander.native.library` überschreibt den Pfad. Falls CMake außerhalb von `PATH` liegt, kann die Umgebungsvariable `CMAKE` den Pfad zur ausführbaren Datei angeben.

### Linux und macOS

Beide kommen ohne eigene native Bibliothek aus. Sie steuern Programme des Systems an, zum Beispiel `gio`, `pkexec` und `secret-tool` unter Linux oder `osascript` und `security` unter macOS, oder bleiben im reinen JVM.

## Installer

Ausgeliefert wird nur ein Native Image ohne Java-Laufzeit. Native Image kann nicht für ein fremdes System übersetzen, deshalb entsteht jeder Installer auf seinem System.

| Aufruf | Ergebnis |
| --- | --- |
| `sbt --server nativeImage` | Programmdatei und Bibliotheken in `target/native-image` |
| `sbt --server nativeImageSmoke` | Native Image bauen und den Rauchtest ohne Fenster ausführen |
| `sbt --server installer` | Native Image, Rauchtest und Installer in `target/installer` |

| System | Installer | Zusätzlich nötig |
| --- | --- | --- |
| Windows x64 | MSI | Visual Studio mit C++-Tools für x64, CMake, WiX Toolset 7 mit der Erweiterung `WixToolset.UI.wixext` |
| macOS | DMG | Xcode-Befehlszeilenwerkzeuge |
| Linux | DEB und/oder RPM | C-Toolchain, Entwicklungspakete für GTK 3, X11 und OpenGL, `dpkg-deb` und/oder `rpmbuild` |

Die Paketversion folgt der Version im Build, `-Djcommander.packageVersion=…` überschreibt sie. Die Installer sind nicht mit einem Zertifikat signiert, das DMG nur ad hoc.

Der Linux-Build läuft auch in Docker. Das Image unter [packaging/linux](packaging/linux/Dockerfile) bringt GraalVM, sbt und alle Pakete mit. Docker braucht dafür mindestens 12 GB Arbeitsspeicher. DEB und RPM liegen danach in `target/linux/installer`.

```powershell
docker build -t jcommander-linux-build packaging/linux
```

```powershell
docker run --rm -v "${PWD}:/src:ro" -v jcommander-linux-cache:/root/.cache -v "${PWD}/target/linux:/out" jcommander-linux-build
```

## Bedienung

| Taste | Aktion |
| --- | --- |
| Tab, Eingabe, ← / → | Panel wechseln, öffnen, zum Elternordner / ins Verzeichnis unter dem Cursor |
| Alt+← / Alt+→ / Strg+\ | Zurück, vorwärts, zur Wurzel |
| Strg+T / Strg+W / Strg+Tab | Tab öffnen, schließen oder wechseln |
| Strg+N / Strg+Umschalt+N | Neues Fenster, Tab in ein neues Fenster verschieben |
| Alt+F1 / Alt+F2 | Laufwerk oder Wurzel links / rechts wählen |
| Einfg oder Leertaste / * / Strg+A | Eintrag markieren und weiterrücken, Markierung umkehren, alle markieren |
| + / − (Ziffernblock) | Nach Muster markieren, Markierung nach Muster aufheben |
| Strg+F3 bis Strg+F6 | Nach Name, Typ, Datum oder Größe sortieren |
| Strg+F1 / Strg+F2 / Strg+Umschalt+F1 | Kurzansicht, Tabelle, Miniaturansicht |
| Strg+F8 / Strg+L / Strg+Q | Verzeichnisbaum, Info, Schnellansicht |
| Strg+R / Strg+. / Strg+U | Aktualisieren, versteckte Dateien ein- oder ausblenden, Panels tauschen |
| F1 / Alt+Eingabe | Einstellungen oder Dateieigenschaften öffnen |
| F2, Eingabe, Escape | In der Namensspalte umbenennen, übernehmen, abbrechen |
| Strg+M | Mehrere Dateien umbenennen |
| F3 / F4 | Ansehen, bearbeiten |
| F5 / Umschalt+F5 / F6 | Kopieren, unter neuem Namen kopieren, verschieben |
| F7 / Umschalt+F4 | Ordner oder leere Datei erstellen |
| F8 oder Entf / Umschalt+F8 oder Umschalt+Entf | Papierkorb oder endgültig löschen |
| Strg+Z | Letztes Umbenennen, Verschieben oder Löschen in den Papierkorb rückgängig machen |
| Strg+C / Strg+X / Strg+V | Kopieren, ausschneiden, einfügen |
| Alt+F5 / Alt+F9 | In ein Archiv packen, Archiv entpacken |
| Alt+F7 oder Strg+Umschalt+F | Dateien suchen |
| Umschalt+F2 / Strg+Umschalt+F2 / Strg+Umschalt+D | Verzeichnisse abgleichen, Unterschiede markieren, zwei Dateien vergleichen |
| F9 / Strg+` | Eingebettetes Terminal öffnen, Terminal fokussieren |
| F11 | Mit einem Server verbinden |
| Strg+J | Aufträge anzeigen |
| Strg+D | Favoriten öffnen |
| Umschalt+F10 | Kontextmenü öffnen |
| Strg+Umschalt+P | Befehlspalette öffnen |
| F10 | Beenden |

Die Vorgaben stehen in [keymap.default.json](modules/core/src/main/resources/com/anjunar/jcommander/core/keymap.default.json). Einzelne Tasten lassen sich in `config.json` überschreiben.

## Prüfung

```powershell
sbt --server 'app/cdiValidate' 'Test/testOnly *'
```

Der JavaFX-Test benötigt ein Display. Der Build validiert vor der Testausführung das CDI-Deployment.

Der Aufruf `sbt --server buildWindowsNative 'platformWindows/Test/testOnly *'` prüft mit der echten DLL die ABI, Laufwerksinformationen, die Überwachung von Unicode-Pfaden sowie Kopieren, Verschieben und Abbrechen.

Für einen F6-Test über Datenträgergrenzen hinweg kann `JCOMMANDER_VERIFY_CROSS_VOLUME_DIR` auf ein beschreibbares Verzeichnis auf einem anderen Datenträger als dem System-Temp-Verzeichnis gesetzt werden.

Der native Drag-&-Drop-Test unter Windows verwendet den Mauszeiger und kann separat aktiviert werden.

```powershell
$env:JCOMMANDER_VERIFY_NATIVE_DRAG = '1'
sbt --server 'app/testOnly *CommanderStartupSpec'
Remove-Item Env:JCOMMANDER_VERIFY_NATIVE_DRAG
```
