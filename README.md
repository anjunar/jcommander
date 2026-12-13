# JCommander

Dateimanager mit zwei Panels in Scala 3 und JavaFX. Als Vorlage dient [RCommander](../rust-commander/README.md). Der [Stufenplan](ARCHITECTURE.md#16-stufenplan) beschreibt die weitere Entwicklung.

JCommander verwaltet lokale Dateien. Jedes Panel hat eigene Tabs, Pfade, Sortierungen, Cursor und Markierungen. Fenstergröße, Panel-Layout und Tabs werden in `config.json` gespeichert. Offene Ordner zeigen Änderungen am Dateisystem automatisch an.

Dateioperationen laufen nacheinander in einer Auftragswarteschlange. Im Hauptfenster lassen sich laufende Aufträge pausieren und abbrechen. Bei Konflikten können Ordner zusammengeführt und Entscheidungen für weitere gleichartige Einträge im selben Auftrag übernommen werden.

Dateien lassen sich zwischen Panels oder auf einen Ordner ziehen. Markierte Einträge werden gemeinsam gezogen, wenn der Zug auf einem markierten Eintrag beginnt. Das Ablegen ruft dieselben Kopier- und Verschiebeaufträge wie die Tastatur auf. Unter Windows erzwingt Strg eine Kopie und Umschalt das Verschieben zwischen JCommander-Panels oder Ordnern. Dateien aus externen Anwendungen werden beim Ablegen in JCommander kopiert.

Die Oberfläche verwendet `scala-jfx`. Scala EE CDI erstellt und verbindet die Dienste für Dateisystem und Einstellungen. Scala EE Reflection erzeugt beim Build deren Metadaten. Die UI gibt es in 16 Sprachen: Englisch, Deutsch, Spanisch, Französisch, Italienisch, Niederländisch, Polnisch, Portugiesisch (Brasilien), Schwedisch, Türkisch, Tschechisch, Russisch, Ukrainisch, Japanisch, Koreanisch und Chinesisch (vereinfacht). Voreingestellt ist **Systemstandard**: Die Oberfläche folgt der Anzeigesprache des Systems (sonst Englisch). In **F1 → Einstellungen** lässt sich eine feste Sprache wählen.

## Start

Voraussetzungen sind JDK 25, sbt 2 und ein Desktop mit Display. Sind die Bibliotheken bereits im lokalen Ivy-Repository vorhanden, genügt im Projektordner:

```powershell
sbt --server run
```

Optional lassen sich der portable Modus, eine eigene Konfigurationsdatei und beide Startpfade angeben.

```powershell
sbt --server 'run --portable --config C:/Temp/jcommander.json C:/Temp D:/Projekte'
```

### Native Windows-Backends

Unter Windows x64 nutzt JCommander im Automatikmodus die native DLL für Laufwerksinformationen, Verzeichnisüberwachung und lokale Dateiübertragungen, sobald die DLL verfügbar ist und ihre ABI zur Anwendung passt. Die Laufwerksauswahl zeigt den Laufwerkstyp und verfügbaren Speicherplatz, sofern das System sie meldet. Bei fehlender oder inkompatibler DLL wählt der Automatikmodus die portablen Backends.

Lokale Kopien regulärer Dateien verwenden `CopyFile2` und erhalten auf NTFS auch zusätzliche Datenströme. JCommander stellt die Kopie erst nach erfolgreicher Übertragung am Ziel bereit. Verschieben auf demselben Datenträger verwendet `MoveFileWithProgressW`. Beim Wechsel auf einen anderen Datenträger löscht JCommander die Quelle erst nach erfolgreichem Kopieren. `--portable` verwendet die portablen Backends. Mit `settings.platform.backends.fileOperations` auf `nio` lässt sich gezielt die portable Dateiübertragung auswählen.

Mit CMake und einem Windows-x64-C++-Toolchain lässt sich die DLL lokal bauen.

```powershell
sbt --server buildWindowsNative run
```

Der Build legt die DLL unter `target/native/windows-x64` ab. Beim Start über sbt wird sie dort gesucht. Eine gepackte Anwendung lädt `jcommander_native.dll` aus dem Verzeichnis der ausführbaren Datei. Eine explizite JDK-System-Property `jcommander.native.library` überschreibt den Pfad. Falls CMake außerhalb von `PATH` liegt, kann die Umgebungsvariable `CMAKE` den Pfad zur ausführbaren Datei angeben.

`sbt --server nativeImage` baut mit GraalVM 25 die Anwendung und legt die DLL neben `target/native/JCommander.exe` ab.

### Abhängigkeiten erstmals lokal bauen

1. In `scala-jfx` die JavaFX-Module veröffentlichen:

   ```powershell
   sbt --server 'scala-jfx-core/publishLocal' 'scala-jfx-controls/publishLocal'
   ```

2. Der aktuelle CDI-Snapshot erwartet Reflection `1.0.0-SNAPSHOT`. Dafür einen separaten Checkout des Reflection-Stands `67db965` erstellen. Der Checkout enthält die passende Snapshot-Version:

   ```powershell
   git clone ..\scala-ee-reflection ..\jcommander-reflection-snapshot
   Set-Location ..\jcommander-reflection-snapshot
   git checkout --detach 67db965
   sbt --server 'scalaEeReflectionApi/publishLocal' 'scalaEeReflectionRuntime/publishLocal' 'scalaEeReflectionCompiler/publishLocal' 'sbtScalaEeReflection/publishLocal'
   ```

3. In `scala-ee-cdi` die JVM-Artefakte und das sbt-Plugin veröffentlichen:

   ```powershell
   sbt --server 'annotation/publishLocal' 'api/publishLocal' 'runtime/publishLocal' 'validator/publishLocal' 'testkit/publishLocal' 'sbtScalaEeCdi/publishLocal'
   ```

4. In `scala-ee-property` den Kern und die JavaFX-Brücke veröffentlichen.

   ```powershell
   sbt --server 'scalaEeProperty/publishLocal' 'scalaEePropertyJavaFx/publishLocal'
   ```

## Bedienung

| Taste | Aktion |
| --- | --- |
| Tab, Eingabe, ← / → | Panel wechseln, öffnen, zum Elternordner / ins markierte Verzeichnis |
| Strg+T / Strg+W / Strg+Tab | Tab öffnen, schließen oder wechseln |
| Alt+F1 / Alt+F2 | Laufwerk oder Wurzel links / rechts wählen |
| Einfg / Leertaste / * / Strg+A | Eintrag markieren und weiterrücken, Eintrag markieren, Markierung umkehren, alle markieren |
| Strg+F3 bis Strg+F6 | Nach Name, Typ, Datum oder Größe sortieren |
| Strg+R / Strg+. / Strg+U | Aktualisieren, versteckte Dateien ein- oder ausblenden, Panels tauschen |
| F1 / Alt+Eingabe | Einstellungen oder Dateieigenschaften öffnen |
| F2, Eingabe, Escape | In der Namensspalte umbenennen, übernehmen, abbrechen |
| F5 / Umschalt+F5 / F6 | Kopieren, unter neuem Namen kopieren, verschieben |
| F7 / Umschalt+F4 | Ordner oder leere Datei erstellen |
| F8 / Umschalt+F8 | Papierkorb oder endgültig löschen |
| Strg+C / Strg+X / Strg+V | Kopieren, innerhalb von JCommander ausschneiden, einfügen |
| F9 / F10 | Externes Terminal im aktuellen Ordner öffnen, beenden |
| Strg+D | Favoriten öffnen |

## Lizenz

JCommander läuft 30 Tage als Testversion; der Fensterkopf zeigt die verbleibenden Tage. Danach fragt das Programm beim Start nach einem Lizenzschlüssel. **Datei → Lizenz** zeigt den Status, nimmt einen Schlüssel an und nennt Version und Build. Ein persönlicher Build trägt die Lizenz seines Käufers bereits in sich und startet lizenziert. Geprüft wird offline, ohne Verbindung zum Shop.

Schlüssel und persönliche Builds stellt der Verkäufer mit `licenseTool` aus; Format, Ablageorte und Befehle stehen in [ARCHITECTURE.md §18](ARCHITECTURE.md#18-lizenzierung).

```powershell
sbt --server "licenseTool/run issue --name \"Anna Muster\" --email anna@example.org"
```

```powershell
sbt --server nativeImage "licenseTool/run personalize --name \"Anna Muster\" --email anna@example.org"
```

```powershell
sbt --server "licenseTool/run inspect target/customers/<Lizenznummer>/image/JCommander.exe"
```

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
