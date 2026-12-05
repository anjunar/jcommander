# Architektur: `JCommander`

Orthodoxer Dateimanager in der Tradition des Norton Commander, geschrieben in **Scala 3** auf **JavaFX**. Der Funktionsumfang folgt [RCommander](../rust-commander/README.md) (Rust + GTK4). Diese Architektur ist ein **Neuentwurf**: Sie beschreibt den Zielzustand und nimmt keine Rücksicht auf den vorhandenen Einzelmodul-Code.

Verdrahtet wird mit **scala-ee-cdi**, Metadaten liefert **scala-ee-reflection**. Zustand und View-Models stehen auf **scala-ee-property**. Die Oberfläche baut auf **scala-jfx**, das dafür gezielt erweitert wird. An die Properties dockt sie über ein neues Brückenmodul an, das in **scala-ee-property** entsteht (§15). Der Zustand liegt in einer `config.json`, die später **scala-ee-json-mapper** liest und schreibt (§9).

> **Lesehinweis.** Code-Blöcke sind Skizzen: Sie zeigen Zuschnitt und Verantwortung, keine endgültigen Signaturen. Annahmen und offene Entscheidungen stehen gesammelt in §17.

---

## 1. Eckdaten & Leitprinzipien

| Eigenschaft | Festlegung |
| --- | --- |
| **Root-Package** | `com.anjunar.jcommander` |
| **Build** | sbt `2.1.2`, Scala `3.9.0`, JDK 25; Multi-Projekt-Build, dessen Modulgrenzen die Schichten erzwingen (§3) |
| **Oberfläche** | OpenJFX 26 über `scala-jfx`; fehlende Bausteine entstehen in `scala-jfx`, die Anbindung an die Properties in `scala-ee-property` – nicht als Sonderlösung in JCommander (§15) |
| **Komposition** | `scala-ee-cdi` als einziger Verdrahtungsmechanismus, zur Build-Zeit geprüft (`cdiValidate`) |
| **Metadaten** | `scala-ee-reflection` (`reflectionScope := ReflectionScope.Annotated`); keine Laufzeit-Reflection, keine zur Laufzeit geladenen Plug-ins |
| **Reaktives Modell** | `scala-ee-property` für alles Beobachtbare unterhalb der Oberfläche: Zustandsbaum, View-Models, Dienste. JavaFX-Properties gibt es nur an den Controls; angebunden werden sie ausschließlich über das Brückenmodul `scala-ee-property-javafx` (§3.1, §15.1) |
| **Zustand** | Ein Zustandsbaum, gespeichert als `config.json`; der Codec sitzt hinter einem Port, Ziel ist `scala-ee-json-mapper` (§9) |
| **Nativer Code** | Eine C++20-Bibliothek `jcommander_native` mit reiner C-ABI, angebunden über die Java-FFM-API, kein JNI (§5.4) |
| **Auslieferung** | JVM-Paket (jpackage) und GraalVM-25-Native-Image aus demselben Build (§13) |
| **Plattformen** | Windows x64 zuerst, mit nativem Modus; Linux und macOS laufen im portablen Modus und erhalten später eigene native Backends |
| **Sprachen** | Deutsch, Englisch |

### Leitprinzipien

1. **Kern ohne Technik.** Domäne, Anwendungskern und View-Models kennen weder JavaFX noch ein Betriebssystem noch Fremdbibliotheken. Die Grenze ist eine sbt-Modulgrenze: Was nicht auf dem Classpath liegt, lässt sich nicht importieren und muss nicht per Review oder Grep-Test bewacht werden.
2. **Ports und Adapter.** Alles, was die Anwendung von außen braucht (Dateisysteme, Betriebssystemdienste, Dialoge, Speicherung), ist ein Trait in `jcommander-spi`. Implementierungen sind austauschbare CDI-Beans in eigenen Modulen.
3. **Ein Kompositionsmechanismus.** Verdrahtet wird ausschließlich über CDI. Erweiterungspunkte sind `Instance[T]`-Injektionen: Wer eine Ansicht, einen Provider, ein Backend oder einen Befehlssatz hinzufügt, schreibt eine Bean und ändert keine bestehende Klasse.
4. **Alles Langlaufende ist abbrechbar.** Der UI-Thread blockiert nie. Jede Hintergrundarbeit trägt ein Abbruch-Token; ein Verzeichniswechsel bricht die laufende Ladung ab, statt ihr Ergebnis zu verwerfen.
5. **Ein Befehlsmodell.** Tastatur, Menü, Befehlsleiste, Kontextmenü und Drag & Drop lösen dieselben Befehle aus. Die Tastenbelegung ist Daten, kein Code.
6. **Ansichten sind austauschbar.** Befehle arbeiten gegen Fähigkeiten („hat eine Auswahl", „ist navigierbar"), nie gegen eine Tabelle. Dadurch funktionieren F5, F8 oder Strg+R in der Baumansicht genauso wie in der Liste.
7. **Modi statt Weichen.** Im Kern steht kein `if (isWindows)`. Pro Betriebssystemfähigkeit konkurrieren Backends; welches gewinnt, entscheidet der Modus (§5).
8. **Ein reaktives Modell, ein Zustandsbaum.** Alles Beobachtbare unterhalb der Oberfläche ist `scala-ee-property`. Einstellungen und Sitzung leben in genau einem Objektbaum daraus, der als `config.json` gespeichert wird. JavaFX-Properties hängen nur über die Brücke daran.
9. **Native Mittel statt Nachbauten.** Papierkorb, Rechteerhöhung, Kontextmenü, Eigenschaften und Icons kommen vom Betriebssystem, Controls von JavaFX.
10. **Build-Zeit vor Laufzeit.** CDI-Auflösung und Reflection-Metadaten entstehen beim Build. Fehler in der Verdrahtung brechen den Build, und das Native Image braucht für den Container keine Reflection-Konfiguration.

### Begriffe

| Begriff | Bedeutung |
| --- | --- |
| **Fenster** | Betriebssystem-Fenster (`Stage`): Hauptfenster, weitere Commander-Fenster, Betrachter, Editor |
| **Panel** | Bereich im Layout mit eigener Tab-Leiste – das „linke/rechte Fenster" im Norton-Sinn |
| **Tab** | Reiter eines Panels; hält genau eine Ansicht |
| **Ansicht** (View) | Inhalt eines Tabs: Liste, Baum, Schnellansicht … (§7.2) |
| **Location** | Adresse eines Objekts im virtuellen Dateisystem (§4.1) |
| **Port / Backend / Modus** | Trait für eine OS-Fähigkeit / eine Implementierung davon / die Regel, welches Backend gewählt wird (§5) |
| **Task / Job** | Kurze Hintergrundarbeit einer Ansicht / sichtbarer, eigenständiger Auftrag (§6.1) |
| **Befehl** (Command) | Benannte Aktion mit ID, ausgelöst über Keymap, Menü oder Befehlsleiste (§8) |
| **Brücke** | Das Modul `scala-ee-property-javafx` im Repository von scala-ee-property: die einzige Verbindung zwischen `scala-ee-property` und JavaFX (§15.1) |

---

## 2. Funktionsumfang

Vorlage ist RCommander. §2.1 nennt den übernommenen Umfang, §2.2 die Stellen, an denen JCommander es bewusst anders macht – sie sind die eigentlichen Treiber der Architektur.

### 2.1 Übernommen aus RCommander

| Bereich | Umfang |
| --- | --- |
| **Panels & Tabs** | Zwei Panels, je Panel Tabs (Strg+T / Strg+W / Strg+Tab); pro Tab Pfad, Sortierung, Cursor und Markierungen; Panels tauschen (Strg+U) |
| **Navigation** | Eingabe/Doppelklick, Elternordner, Wurzel (Strg+\\), Laufwerks- und Wurzelliste (Alt+F1 / Alt+F2), Pfadzeile, Favoriten (Strg+D), Aktualisieren (Strg+R), versteckte Dateien (Strg+.) |
| **Cursor & Markierung** | Cursor getrennt von der Markierung; Einfg, Leertaste (markiert und berechnet die Ordnergröße), `*` kehrt um, Strg+A; Schnellsuche durch Tippen |
| **Sortierung** | Name, Erweiterung, Datum, Größe (Strg+F3 … F6), Ordner zuerst, gemerkte Sortierung je Ordner |
| **Dateioperationen** | Kopieren (F5), unter neuem Namen kopieren (Umschalt+F5), Verschieben (F6), Umbenennen (F2, in der Zeile), Ordner anlegen (F7), neue Datei (Umschalt+F4), Papierkorb (F8), endgültig löschen (Umschalt+F8); Vorab-Scan, Fortschritt mit Restzeit, Abbruch, Konfliktdialog, Rechteerhöhung bei verweigertem Zugriff |
| **Zwischenablage** | Strg+C / Strg+X / Strg+V mit der System-Zwischenablage (Dateilisten, auch Ausschneiden) |
| **Betrachter (F3)** | Bild (mit Blättern), Archivinhalt, Markdown, HTML, CSV/TSV als Tabelle, strukturierte Daten (JSON/YAML/TOML/XML), Code mit Hervorhebung, Text und Hex im Streaming für große Dateien |
| **Editor (F4)** | UTF-8, Größenlimit, Suchen/Ersetzen, Gehe zu Zeile, Zeile duplizieren |
| **Suche (Alt+F7)** | Name als Glob oder Regex, Ausschlussliste, Unterordner, Groß-/Kleinschreibung; Ergebnisse erscheinen im Strom |
| **Archive** | Als Ordner betreten: ZIP, 7z, TAR-Familie, ISO, RAR; Erkennung über Endung, dann Magic Bytes; Schutz vor Zip-Slip |
| **SFTP (F11)** | Profile, Anmeldung mit Passwort, Schlüssel oder Agent, Vertrauensdialog für `known_hosts`, rekursiver Up- und Download |
| **Terminal (F9)** | Terminal im aktuellen Ordner; eingebettet, wo die Plattform es hergibt |
| **Systemintegration** | Öffnen mit dem Standardprogramm, Eigenschaften (Alt+Eingabe), natives Kontextmenü, Datei-Icons, Auflösen von `.lnk`, Verzeichnisüberwachung |
| **Einstellungen & Sitzung** | Sprache, Theme (System/Hell/Dunkel), Icon-Stil, Bestätigungen, Papierkorb, Grenzen für Betrachter und Editor; Fenstergeometrie, Tabs und Cursor werden wiederhergestellt |

Die vollständige Standard-Tastenbelegung mit Befehls-IDs steht in Anhang A.

### 2.2 Bewusst anders als die Vorlage

| Vorlage | JCommander | Abschnitt |
| --- | --- | --- |
| Nur Tabellen-Panels in festem Zwei-Panel-Layout | Ansichtsarten (Liste, Baum, Schnellansicht, Info, Suchergebnis, Terminal …) in einem frei teilbaren Layoutbaum | §7 |
| Eine Operation zur Zeit | Auftragsverwaltung mit Hintergrund-Aufträgen und Warteschlange | §6.1 |
| Verschieben ist immer Kopieren + Löschen | Umbenennen als Schnellweg innerhalb derselben Wurzel, erst sonst Kopieren + Löschen | §6.3 |
| Kein „für alle anwenden"; Überschreiben ersetzt ganze Ordner | Gemerkte Entscheidungen je Auftrag; Ordner werden zusammengeführt | §6.4 |
| Verzeichnisladungen während einer laufenden Ladung gehen verloren | Echte Abbruch-Token; die neueste Navigation gewinnt | §7.5 |
| Betrachter und Editor öffnen keine Dateien in Archiven, der Betrachter keine entfernten | Einheitlicher Inhaltszugriff über das virtuelle Dateisystem | §4.5 |
| SFTP öffnet je Aktion eine Verbindung; kein Umbenennen, Löschen, Verschieben auf dem Server | Gehaltene Verbindungen; SFTP ist ein vollwertiger Provider | §4.3 |
| Archive nur lesbar, nicht verschachtelt, Entpacken ohne Fortschritt | Archive sind Provider: Entpacken und Packen sind gewöhnliche Aufträge, Container dürfen selbst in einem Provider liegen | §4.4 |
| Eingebettetes Terminal nur unter Linux, manche Archivformate unter Windows nicht verfügbar | Fähigkeits-Ports mit Backends je Betriebssystem; fehlt ein natives Backend, greift das portable | §5 |
| Tastenbelegung im Code | Keymap als Daten, überschreibbar in `config.json` | §8.2 |
| Schichtenregel nur als Grep-Test | Modulgrenzen im Build | §3 |
| Kein Drag & Drop | Drag & Drop ist ein weiterer Auslöser derselben Befehle | §8.3 |
| Teilerpositionen werden nicht gespeichert | Der Layoutbaum ist Teil des Zustands | §9.1 |

---

## 3. Bausteine & Modulgrenzen

```mermaid
flowchart TD
    app["jcommander-app<br/>Main · Paketierung"]

    subgraph fx["JavaFX-Welt: scala-jfx, angebunden über die Brücke scala-ee-property-javafx"]
        viewer["jcommander-viewer"]
        ui["jcommander-ui"]
    end

    subgraph model["Property-Welt: scala-ee-property, kein JavaFX"]
        pres["jcommander-presentation"]
        core["jcommander-core"]
        state["jcommander-state"]
    end

    spi["jcommander-spi"]
    domain["jcommander-domain"]
    vfs["vfs-local · vfs-archive · vfs-sftp"]
    plat["platform-portable · platform-windows · …"]
    native[["native/ (C++)"]]

    app --> viewer
    app --> vfs
    app --> plat
    viewer --> ui
    ui --> pres
    pres --> core
    core --> state
    core --> spi
    state --> spi
    spi --> domain
    vfs --> spi
    plat --> spi
    plat -. FFM .-> native
```

| Modul | Inhalt | Darf abhängen von |
| --- | --- | --- |
| `jcommander-domain` | Reine Werte und Regeln: `Location`, `VfsPath`, `Entry`, `SortSpec`, `OperationRequest`, Konfliktregeln, Fehler-ADT, `Message` | Scala-Stdlib |
| `jcommander-spi` | Ports nach außen: `VfsProvider`, Plattform-Ports, `OperationEngine`, `Interaction`, `AppThread`; Annotationen `@Backend`, `@Candidate`. Blockierend und ohne Properties | `domain`, `scala-ee-cdi-api`, `scala-ee-reflection-api` |
| `jcommander-spi-testkit` | Vertrags-Suites je Port, `MemoryVfs`, deterministischer `AppThread`, geskriptete `Interaction` | `spi`, ScalaTest |
| `jcommander-state` | Zustandsmodell (`AppState` …, Marker `ViewState`), `StateStore`, `StateCodec`-Port mit Übergangs-Codec, Migrationen | `spi`, `scala-ee-property`, später `scala-ee-json-mapper` |
| `jcommander-core` | Anwendungsdienste: `Vfs`, `MountManager`, `Workspace`, `CommandRegistry`, `Keymap`, `JobManager`, `OperationService`, `SearchService`, `BackendSelector`, generische Stream-Engine; Verträge der Ansichten (`View`, `ViewKind`, Fähigkeiten); `@Command` und Befehlssätze | `spi`, `state` |
| `jcommander-presentation` | View-Models der Ansichten und Dialoge auf `scala-ee-property`, `ViewKind`-Fabriken | `core` – **kein JavaFX** |
| `jcommander-ui` | Shell-Fenster, Panel-Rahmen, Renderer der Ansichten, Dialoge, Befehlsleiste, Einstellungen, Themes | `presentation`, `scala-jfx-controls`, `scala-ee-property-javafx` |
| `jcommander-viewer` | Betrachter- und Editor-Fenster mit ihren Modi, Schnellansicht | `ui`, Rich-Text-Modul |
| `jcommander-vfs-local` / `-vfs-archive` / `-vfs-sftp` | Provider des virtuellen Dateisystems | `spi`, je eine Fremdbibliothek |
| `jcommander-platform-portable` | JVM-Backends aller Plattform-Ports, NIO-Engine | `spi` |
| `jcommander-platform-windows` | FFM-Bindings und Windows-Backends | `spi` |
| `jcommander-platform-linux` / `-macos` | Spätere native Backends | `spi` |
| `native/` | C++-Quellen der nativen Bibliothek (CMake) | – |
| `jcommander-app` | `Main`, `cdiApplication := true`, Ressourcen, Paketierung, Native Image | alles |

### Regeln

- **Abhängigkeiten zeigen nach innen.** Adapter kennen nur `spi` und `domain` und einander nicht.
- **Bis einschließlich `jcommander-presentation` gibt es kein JavaFX.** Auf dem Classpath dieser Module liegt kein einziges JavaFX-Artefakt, auch nicht `javafx-base`. Threadwechsel gehen damit zwangsläufig über den `AppThread`-Port und sind im Test deterministisch.
- **Ports sind frei von Properties.** `jcommander-spi` beschreibt blockierende Aufrufe und Rückruf-Listener. Adapter laufen auf Hintergrund-Threads und dürfen den Property-Graphen nicht berühren; erst der Kern hebt ihre Ergebnisse auf dem App-Thread in Properties.
- **Fremdbibliotheken bleiben am Rand.** SSH, Archivformate, Markdown-Parser tauchen nur in Adapter- und Viewer-Modulen auf.
- **CDI je Modul.** Jedes Modul mit Beans aktiviert `ScalaEeCdiPlugin`; nur `jcommander-app` setzt `cdiApplication := true` und validiert das Gesamt-Deployment.
- **Plattformmodule wählt der Build.** `platform-portable` ist immer dabei; das native Modul des Build-Betriebssystems kommt hinzu – derselbe Mechanismus wie beim JavaFX-Classifier heute.

### 3.1 Zwei Welten, eine Brücke

Unterhalb der Oberfläche ist alles Beobachtbare `scala-ee-property`: der Zustandsbaum, die View-Models und der beobachtbare Zustand der Dienste (aktives Panel, Auftragsliste, Fortschritt, ob ein Befehl ausführbar ist). Diese Welt kennt JavaFX nicht.

| | Property-Welt | JavaFX-Welt |
| --- | --- | --- |
| **Module** | `state`, `core`, `presentation` | `ui`, `viewer` |
| **Beobachtbares** | `Property`, `ReadOnlyProperty`, `computed`, `ListProperty` … | Properties der Controls |
| **Lebenszyklus** | `Subscription`, `Subscriptions` | Komponentenbaum von scala-jfx |
| **Test** | Ohne Toolkit, ohne Display | FX-Tests |

Drei Regeln verbinden beide:

1. **Kein eigener Zustand in JavaFX-Properties.** In `jcommander-ui` und `jcommander-viewer` gibt es JavaFX-Properties nur an Controls. Was die Anwendung wissen muss, steht im Property-Graphen.
2. **Angebunden wird ausschließlich über das Brückenmodul `scala-ee-property-javafx`** (§15.1). Handgeschriebene Listener zwischen beiden Welten gibt es nicht. Die Klebeschicht in `jcommander-ui` reicht der Brücke nur Besitzer, Thread-Prüfung und Fehlerweg der Komponente durch.
3. **Die Oberfläche schreibt nur, was ausdrücklich beschreibbar ist.** Ein View-Model gibt `ReadOnlyProperty` heraus und nimmt Absichten als Methoden entgegen (`navigate`, `toggleMark`). Eine beschreibbare `Property` gibt es nur dort, wo das Control selbst Werte erzeugt: Eingabefeld, Cursorposition, Teilerposition.

Dass unterhalb der Oberfläche kein JavaFX vorkommt, erzwingt der Classpath. Die drei Regeln innerhalb der UI-Module sind Konvention – eine, die das Typsystem nahelegt: Ein View-Model bietet nichts an, was sich ohne Brücke an ein Control binden ließe.

---

## 4. Domäne & virtuelles Dateisystem

### 4.1 Location und Entry

Eine `Location` adressiert jedes Objekt in jedem Dateisystem. Sie besteht aus einer Wurzel und einem Pfad darin. Weil die Wurzel eines Archivs selbst eine `Location` ist, sind verschachtelte Container (Archiv im Archiv, Archiv auf einem SFTP-Server) kein Sonderfall.

```scala
// jcommander-domain
final case class Location(root: RootRef, path: VfsPath):
  def /(name: String): Location = copy(path = path / name)
  def parent: Option[Location] = ???          // verlässt am Wurzelpfad den Container

enum RootRef:
  case Local                                   // file:///C:/Projekte
  case Remote(scheme: String, profile: String) // sftp://nas/srv/daten
  case Archive(container: Location)            // archive:file:///C:/a.zip!/docs
  case Virtual(kind: String, id: String)       // search:42

final case class Entry(
  name: String, kind: EntryKind, size: Option[Long], modified: Option[Instant],
  attributes: EntryAttributes, linkTarget: Option[String])
```

Jede Location hat eine URI-Form für Anzeige, Pfadzeile und `config.json`.

### 4.2 Provider-SPI

```scala
// jcommander-spi – blockierend, UI-frei, abbrechbar
trait VfsProvider:
  def scheme: String
  def open(root: RootRef)(using Cancel): VfsSession        // Verbindung, Archiv-Handle …

trait VfsSession extends AutoCloseable:
  def capabilities: Set[VfsCapability]                     // Write, Rename, RandomAccess, Watch, LocalPath …
  def list(dir: VfsPath)(using Cancel): Iterator[Seq[Entry]]   // in Schüben: große Ordner erscheinen sofort
  def stat(path: VfsPath)(using Cancel): Entry
  def read(path: VfsPath)(using Cancel): ReadChannel
  def write(path: VfsPath, mode: WriteMode)(using Cancel): WriteChannel
  def createDirectory(path: VfsPath)(using Cancel): Unit
  def rename(from: VfsPath, to: VfsPath)(using Cancel): Unit   // nur innerhalb der Wurzel
  def delete(path: VfsPath)(using Cancel): Unit
  def localPath(path: VfsPath): Option[java.nio.file.Path]     // Schnellweg für native Engines
```

Provider blockieren und kennen weder Threads noch UI. Nebenläufigkeit, Abbruch und der Wechsel auf den App-Thread gehören dem Kern (`Vfs`-Fassade und `Tasks`). Fehler übersetzt der Adapter in die Fehler-ADT der Domäne (§12.4).

### 4.3 Mounts

Der `MountManager` im Kern öffnet Sitzungen bei Bedarf, teilt sie zwischen Tabs, Aufträgen und Betrachtern (Referenzzählung) und schließt sie nach einer Leerlaufzeit. Eine SFTP-Verbindung bleibt damit so lange bestehen, wie etwas sie benutzt; ein Archiv wird einmal indiziert, nicht bei jedem Verzeichniswechsel.

### 4.4 Provider

| Schema | Modul | Besonderheiten |
| --- | --- | --- |
| `file` | `vfs-local` | NIO; `localPath` liefert den echten Pfad, damit native Engines und Shell-Dienste direkt zugreifen; Überwachung über den `DirectoryWatcher`-Port |
| `archive` | `vfs-archive` | Formate hinter einer `ArchiveBackend`-SPI mit Priorität; Erkennung über Endung, dann Magic Bytes; Lesen zuerst, Schreiben je Backend; die Zip-Slip-Prüfung sitzt einmal im Provider |
| `sftp` | `vfs-sftp` | Profile aus dem Zustand, Geheimnisse nie in `config.json`; Host-Key-Vertrauen und Anmeldedaten über den `Interaction`-Port |
| `search` | `core` | Virtuelle Ergebnisliste, deren Einträge auf echte Locations zeigen – dadurch wirken alle Befehle auch auf Suchergebnisse |

### 4.5 Inhalte lesen

Betrachter, Editor und Schnellansicht fragen nie nach Dateien, sondern nach einer `ContentSource` (Name, Größe, positionierte Lesezugriffe). Bietet der Provider wahlfreien Zugriff, liest sie direkt. Andernfalls legt ein abbrechbarer Task mit Fortschritt eine temporäre Kopie an. Der Editor speichert über `Vfs.write` zurück; „herunterladen, bearbeiten, hochladen" ist damit keine SFTP-Sonderlogik mehr.

---

## 5. Plattform-Modi

### 5.1 Ports, Backends, Modi

- Ein **Port** ist ein Trait in `jcommander-spi` für genau eine Betriebssystemfähigkeit.
- Ein **Backend** ist eine CDI-Bean, die einen Port implementiert und per Annotation sagt, für welches Betriebssystem, mit welcher Priorität und ob sie nativen Code braucht.
- Der **Modus** legt fest, welche Backends in Frage kommen.

| Modus | Verhalten |
| --- | --- |
| `auto` (Standard) | Je Port gewinnt das Backend mit der höchsten Priorität, das zum Betriebssystem passt und dessen Selbsttest gelingt – nativ vor portabel |
| `portable` | Nur JVM-Backends; die native Bibliothek wird gar nicht geladen (Diagnose, unbekannte Systeme; auch als Startparameter `--portable`) |
| `strict` | Wie `auto`, aber ein fehlendes natives Backend ist ein Startfehler (CI, Abnahme) |

Zusätzlich lässt sich je Port ein Backend erzwingen, etwa `"fileOperations": "shell"`. Der Modus wird beim Start gelesen; ein Wechsel wirkt nach dem Neustart.

### 5.2 Ports und ihre Backends

| Port | Aufgabe | Portabel (JVM) | Windows nativ | Linux / macOS (später) |
| --- | --- | --- | --- | --- |
| `OperationEngine` | Kopieren, Verschieben, Löschen lokal | `nio` | `win32` und `shell` (§5.4) | `copy_file_range` / `clonefile` |
| `TrashService` | Papierkorb | `Desktop.moveToTrash`, sonst „nicht unterstützt" | `IFileOperation` mit Rückgängig-Eintrag | Freedesktop-Trash / `NSFileManager` |
| `ElevationService` | Vorgang mit erhöhten Rechten wiederholen | – | `IFileOperation` mit UAC-Abfrage | `pkexec` / Authorization Services |
| `VolumeService` | Wurzeln, Laufwerke, freier Platz | `FileStore`, `File.listRoots` | Laufwerkstyp, Bezeichnung, Netzlaufwerke, Geräteereignisse | Mount-Tabelle, UDisks / DiskArbitration |
| `ShellService` | Öffnen, „Öffnen mit", Eigenschaften, natives Kontextmenü, Verknüpfungen | Prozessstart (`cmd /c start`, `xdg-open`, `open`) | `ShellExecuteEx`, `SHObjectProperties`, `IContextMenu`, `.lnk` | `gio` / Launch Services |
| `IconService` | Datei-Icons | Eingebaute Typ-Icons | Shell-Icons je Endung, zwischengespeichert | Icon-Themes / `NSWorkspace` |
| `ClipboardService` | Dateien kopieren, ausschneiden, einfügen | JavaFX-`Clipboard` (`DataFormat.FILES`); Ausschneiden nur app-intern | `CF_HDROP` + „Preferred DropEffect" | `x-special/gnome-copied-files` / Pasteboard |
| `DirectoryWatcher` | Änderungen im angezeigten Ordner | NIO-`WatchService` | `ReadDirectoryChangesW` | inotify / FSEvents |
| `AttributeService` | Attribute, Rechte, Besitzer | NIO-Attribut-Views | ACL, Besitzer, alternative Datenströme | `chmod` / `chown` |
| `TerminalService` | Terminal starten; PTY für das eingebettete Terminal | Externes Terminal starten | ConPTY | `forkpty` |
| `WindowIntegration` | Fortschritt in der Taskleiste, Fensterplatzierung (die Titelleiste ersetzt der eigene Fensterkopf, §15.2 Nr. 14) | – | `ITaskbarList3`, DWM | Dock |
| `SecretStore` | Passwörter für Remote-Profile | – (jedes Mal fragen) | Anmeldeinformationsverwaltung | libsecret / Schlüsselbund |

Jeder Port hat mindestens das portable Backend. Kann es eine Fähigkeit nicht leisten, meldet es `supported = false`; die Oberfläche blendet die Funktion dann aus oder bietet die Alternative an (F8 fragt ohne Papierkorb nach endgültigem Löschen).

### 5.3 Auswahl über CDI und Reflection

Mehrere Beans desselben Port-Typs wären an einem unqualifizierten Injektionspunkt mehrdeutig, und `cdiValidate` würde den Build abbrechen. Backends tragen deshalb einen Qualifier und sind damit keine `@Default`-Beans. Ein Produzent liefert die eine `@Default`-Bean, die alle anderen injizieren.

```scala
// jcommander-spi
@Qualifier @reflect final class Candidate extends StaticAnnotation
@reflect final class Backend(val id: String, val os: Os, val priority: Int, val native: Boolean = false)
  extends StaticAnnotation

trait PlatformBackend:
  def probe(): Availability                    // z. B. native Bibliothek geladen, ABI-Version passend?

// jcommander-platform-windows
@Candidate @Backend(id = "win32", os = Os.Windows, priority = 200, native = true)
@ApplicationScoped
class Win32VolumeService(native: NativeLibrary) extends VolumeService

// jcommander-core
@ApplicationScoped
class PlatformProducers(selector: BackendSelector):
  @Produces @ApplicationScoped
  def volumes(@Candidate candidates: Instance[VolumeService]): VolumeService =
    selector.choose(candidates)

// BackendSelector
def choose[P <: PlatformBackend](candidates: Instance[P]): P =
  val ranked = candidates.handles.toSeq
    .map(handle => handle -> backendOf(handle.bean.beanClass))   // @Backend lesen – die Bean entsteht dabei nicht
    .filter((_, meta) => meta.os == os && mode.allows(meta))
    .sortBy((_, meta) => -rank(meta))                            // Vorgabe aus config.json, dann Priorität
  firstAvailable(ranked)                                         // Instanz holen, probe(); sonst destroy() und weiter
```

```mermaid
flowchart LR
    A["Kandidaten des Ports<br/>(@Candidate)"] --> B["Metadaten lesen<br/>(@Backend über Reflection,<br/>ohne Instanz)"]
    B --> C{"OS passt?<br/>Modus erlaubt?"}
    C -- nein --> X["verwerfen"]
    C -- ja --> D["ordnen: Vorgabe aus<br/>config.json, dann Priorität"]
    D --> E["Instanz erzeugen,<br/>probe()"]
    E -- verfügbar --> F["als @Default-Bean<br/>produzieren"]
    E -- nicht verfügbar --> G["destroy(),<br/>nächster Kandidat"]
    G --> E
```

Die Metadaten-Annotation ist bewusst vom Qualifier getrennt: Ein Qualifier mit Werten würde beim Auflösen mitverglichen, die Auswahl nach `@Candidate` fände dann nichts.

`OperationEngine` ist die Ausnahme: Dort wird nicht einmal pro Anwendung gewählt, sondern pro Auftrag (§6.3).

**Verworfen:** Backends als `@Alternative @Priority` je Betriebssystem-Modul. Das wäre einfacher, kennt aber keinen Rückfall zur Laufzeit (native Bibliothek lädt nicht), keinen vom Nutzer wählbaren Modus und keine Vorgabe je Port. Alternativen bleiben den Tests vorbehalten.

### 5.4 Native Bibliothek (C++ über FFM)

```
native/
├─ CMakeLists.txt
├─ include/jcommander_native.h     # die einzige Schnittstelle: C-ABI
├─ src/common/                     # Handles, Ereigniswarteschlange, Fehlercodes
├─ src/windows/                    # fileops_win32, fileops_shell, shell, icons, clipboard, volumes, watch, pty
└─ tests/
```

1. **C-ABI, versioniert.** `extern "C"`, Präfix `jcn_`, nur einfache Strukturen fester Größe, keine Exception über die Grenze, jeder Aufruf liefert einen Statuscode. `jcn_abi_version()` wird beim Laden geprüft; passt die Version nicht, gilt die Bibliothek als nicht verfügbar.
2. **Handles statt Objekte.** Die Scala-Seite hält undurchsichtige Zeiger und gibt sie mit `jcn_*_close` frei.
3. **Abfragen statt Rückrufe.** Lange Vorgänge laufen auf Threads der Bibliothek. Scala holt Ereignisse mit `jcn_op_poll` ab und antwortet mit `jcn_op_answer`. Ohne Upcalls betritt kein fremder Thread die JVM, das Native Image braucht nur Downcall-Registrierungen, und dasselbe Protokoll ließe sich unverändert über eine Pipe in einen Hilfsprozess verlagern (§17, Nr. 5).
4. **Threads gehören der Bibliothek.** Shell- und COM-Aufrufe (`IFileOperation`, `IContextMenu`, Eigenschaften) laufen auf einem eigenen STA-Thread mit Nachrichtenschleife und verstecktem Besitzerfenster, nie auf dem FX-Thread.
5. **Die Bibliothek entscheidet nichts.** Konflikte und Fehler werden als Fragen gemeldet; die Regeln liegen im Kern (§6.4).
6. **Zeichenketten verlustfrei.** Unter Windows UTF-16, intern mit `\\?\`-Präfix für lange Pfade.

```c
/* jcommander_native.h – Skizze */
JCN_API uint32_t jcn_abi_version(void);

typedef struct jcn_op jcn_op;
JCN_API int32_t jcn_op_create(uint32_t kind, uint32_t flags, jcn_op** out);
JCN_API int32_t jcn_op_add_item(jcn_op* op, const wchar_t* source, const wchar_t* target);
JCN_API int32_t jcn_op_start(jcn_op* op);
JCN_API int32_t jcn_op_poll(jcn_op* op, jcn_event* out, uint32_t timeout_ms);    /* Fortschritt, Frage, Ende */
JCN_API int32_t jcn_op_answer(jcn_op* op, uint64_t question_id, uint32_t decision);
JCN_API int32_t jcn_op_cancel(jcn_op* op);
JCN_API void    jcn_op_close(jcn_op* op);
```

Unter Windows gibt es zwei native Engines, weil sie Unterschiedliches gut können:

| Engine | API | Stärke | Grenze |
| --- | --- | --- | --- |
| `win32` | `CopyFile2`, `MoveFileWithProgressW` | Volle Kontrolle: Fortschritt je Datei, eigene Konfliktdialoge, Pause, lange Pfade; Attribute, Zeitstempel und alternative Datenströme bleiben erhalten | Kein Papierkorb, keine Rechteerhöhung |
| `shell` | `IFileOperation` mit `IFileOperationProgressSink` | Papierkorb mit Rückgängig im Explorer, UAC-Abfrage, auf Wunsch die Dialoge des Explorers | Gröberes Fortschritts- und Konfliktmodell |
| `nio` (portabel) | `java.nio.file` | Überall verfügbar | Keine Extras des Betriebssystems |

Standard im nativen Modus: `win32` für Kopieren und Verschieben, `shell` für den Papierkorb und für die Wiederholung nach „Zugriff verweigert".

### 5.5 FFM und Native Image

- Die FFM-API ist im Native Image seit GraalVM 25 standardmäßig aktiv. Downcalls und Upcalls sind für Windows x64, Linux x64/AArch64 und macOS AArch64 dokumentiert; **Windows AArch64 und macOS x64 stehen nicht in der Liste** – dort gilt der portable Modus oder die JVM-Auslieferung.
- Jede Downcall-Signatur muss registriert sein (`reachability-metadata.json`, Abschnitt `foreign.downcalls`). Die Signaturen stehen deshalb an genau einer Stelle im Code; ein sbt-Task erzeugt daraus die Metadaten, ein Test vergleicht beides.
- Downcall-Handles entstehen zur Laufzeit, nicht in Initialisierern, die schon beim Image-Build laufen.
- `--enable-native-access` bleibt nötig (im heutigen Build bereits gesetzt).
- Blockierende Downcalls laufen auf Plattform-Threads: Ein Downcall pinnt den Träger eines virtuellen Threads.

---

## 6. Operationen & Aufträge

### 6.1 Tasks und Jobs

| | Task | Job |
| --- | --- | --- |
| **Zweck** | Kurze Hintergrundarbeit einer Ansicht: Verzeichnis laden, Ordnergröße, Icons, Inhalt bereitstellen | Sichtbarer Auftrag: Kopieren, Verschieben, Löschen, Packen, Entpacken, Übertragen, Suchen |
| **Lebensdauer** | An die Ansicht gebunden; Navigation oder Schließen bricht ab | Unabhängig von Ansichten |
| **Sichtbarkeit** | Ladeanzeige in der Ansicht | Fortschrittsdialog, „in den Hintergrund", Auftragsliste, Fortschritt in der Taskleiste |
| **Thread** | Virtueller Thread | Virtueller Thread; Plattform-Thread, wenn eine native Engine abgefragt wird |

Der `JobManager` führt Aufträge durch die Zustände *wartend → Scan → läuft ⇄ pausiert / wartet auf Antwort → fertig, fehlgeschlagen oder abgebrochen*. Mehrere Aufträge laufen nebeneinander; ein neuer Auftrag kann stattdessen eingereiht werden.

Auftragsliste, Zustand und Fortschritt jedes Auftrags sind Properties. Der Job-Thread schreibt sie nicht selbst: Er übergibt den Fortschritt gedrosselt über den `AppThread`-Port.

### 6.2 Engine-Protokoll

Alle Engines – NIO, Stream, Win32, Shell – sprechen dasselbe Protokoll. Das native `jcn_op_poll` ist dessen Abbild in C.

```scala
// jcommander-spi
trait OperationEngine:
  def supports(request: OperationRequest): Option[Int]     // Priorität für diese Anfrage, sonst None
  def run(request: OperationRequest, events: OperationEvent => Unit, control: OperationControl): Unit

enum OperationEvent:
  case Scanned(items: Long, bytes: Long)
  case Progress(itemsDone: Long, bytesDone: Long, current: Location, currentDone: Long, currentTotal: Long)
  case Changed(location: Location, change: Change)         // speist den Änderungsbus (§6.5)
  case Question(id: Long, question: OperationQuestion)     // Konflikt oder Fehler; die Engine wartet
  case Finished(summary: OperationSummary)

trait OperationControl:
  def cancelled: Boolean
  def paused: Boolean
  def awaitAnswer(id: Long): Decision                      // beantwortet der Kern: Gedächtnis oder Dialog
```

### 6.3 Routing

Für jede Anfrage fragt der `OperationService` alle Engines nach `supports` und nimmt die beste. Die generische Stream-Engine kann alles; native Engines sind Spezialisierungen für lokal ↔ lokal.

| Anfrage | Engine |
| --- | --- |
| Lokal → lokal, Windows im nativen Modus | `win32` |
| Papierkorb, Rechteerhöhung, „Verhalten wie im Explorer" | `shell` |
| Lokal → lokal, portabler Modus oder anderes Betriebssystem | `nio` |
| Alles Übrige: SFTP ↔ lokal, Archiv → lokal, SFTP → SFTP … | `stream` (liest und schreibt über `VfsSession`) |

Schnellwege: Verschieben innerhalb derselben Wurzel ist ein `rename`. Das Entpacken ganzer Archive nutzt die Massen-Extraktion des Backends statt wahlfreier Einzelzugriffe.

### 6.4 Konflikte, Fehler, Rückfragen

- **Konflikt:** Überschreiben, Überschreiben wenn neuer, Überspringen, Umbenennen, Zusammenführen (Ordner auf Ordner, Standard), Abbrechen – jeweils für diesen Eintrag, für alle gleichartigen oder für alle.
- **Fehler:** Wiederholen, Überspringen, alle überspringen, mit erhöhten Rechten wiederholen (nur wenn ein `ElevationService` verfügbar ist), Abbrechen.

Die Entscheidungslogik liegt einmal im Kern (`DecisionMemory` je Auftrag) und nicht in jeder Engine. Eine Engine stellt nur Fragen. Hat das Gedächtnis keine Antwort, geht die Frage über den `Interaction`-Port an die Oberfläche. Derselbe Port trägt Bestätigungen, Eingaben, Anmeldedaten und das Host-Key-Vertrauen; im Test beantwortet ihn ein Skript.

```mermaid
sequenceDiagram
    participant K as Tastatur (App-Thread)
    participant C as CommandDispatcher
    participant I as Interaction (Dialog)
    participant O as OperationService
    participant J as JobManager
    participant E as Engine (win32 / nio / stream)

    K->>C: F5 → "file.copy"
    C->>C: Parameter aus Fähigkeiten auflösen
    C->>I: Kopieren bestätigen (Ziel editierbar)
    I-->>C: OperationRequest
    C->>O: submit(request)
    O->>J: Engine wählen, Job anlegen
    J->>E: run (Job-Thread)
    E-->>J: Scanned, Progress
    E-->>J: Question (Konflikt)
    J->>I: fragen, falls nichts gemerkt ist
    I-->>J: Entscheidung (+ „für alle")
    J->>E: Antwort
    E-->>J: Changed, Finished
    J-->>O: VfsChanged → Ansichten aktualisieren
```

### 6.5 Änderungsbus

Aufträge und Verzeichniswächter melden `VfsChanged(location, change)`. Ansichten, die diese Location zeigen, aktualisieren sich gezielt – auch dort, wo es keinen Wächter gibt (SFTP, Archive). Ein Befehl kann eine Cursor-Absicht hinterlegen: Nach F7 steht der Cursor auf dem neuen Ordner, nach dem Löschen auf dem Nachfolger.

---

## 7. Arbeitsbereich: Fenster, Panels, Ansichten

### 7.1 Layoutbaum

Ein Fenster zeigt einen Baum aus zwei Knotenarten: `split` teilt die Fläche, `panel` ist ein Blatt mit Tabs. Das klassische Layout ist `split(panel, panel)`; „Baum links, zwei Listen, Schnellansicht unten rechts" ist nur ein anderer Baum.

```mermaid
flowchart TD
    W["Fenster"] --> S1["split horizontal 0.22"]
    S1 --> P0["Panel A<br/>Tab: Baum"]
    S1 --> S2["split horizontal 0.5"]
    S2 --> P1["Panel B<br/>Tabs: Liste · Liste"]
    S2 --> S3["split vertikal 0.6"]
    S3 --> P2["Panel C<br/>Tabs: Liste · Suchergebnis"]
    S3 --> P3["Panel D<br/>Tab: Schnellansicht"]
```

Der Baum ist Teil des Zustands (§9) und wird mit nativen Mitteln gerendert: `split` als `SplitPane` mit gebundener Teilerposition, `panel` als Panel-Rahmen mit `TabPane`. Layout-Befehle (`layout.splitHorizontal`, `panel.close`, `panel.swap` …) ändern nur den Baum; die Oberfläche folgt über die Bindung.

Jedes Panel hat denselben Rahmen: Wurzelknopf, Pfadzeile, Tab-Leiste, Fußzeile. Die Teile binden an Fähigkeiten der aktiven Ansicht – die Pfadzeile erscheint, wenn die Ansicht `HasLocation` anbietet.

**Weitere Fenster:** `window.new` öffnet ein zweites Commander-Fenster mit eigenem Baum; ein Tab lässt sich in ein eigenes Fenster lösen. Betrachter und Editor sind eigenständige, nicht modale Fenster.

### 7.2 Ansichtsarten

| Art (`kind`) | Darstellung | Fähigkeiten | Hinweise |
| --- | --- | --- | --- |
| `list` | `TableView` | alle | Standardansicht; auch für Archive, SFTP und Suchergebnisse |
| `tree` | `TreeView`, Kinder werden beim Aufklappen geladen | `HasLocation`, `HasSelection`, `Navigable`, `TransferTarget`, `Refreshable` | Auswahl ist der Ordner unter dem Cursor, ohne Markierungen (§7.6). Treibt wahlweise ein gekoppeltes Panel (§7.4) |
| `quickview` | Eingebetteter Betrachter | – | Folgt dem Cursor des aktiven Panels |
| `info` | Formular | – | Eigenschaften, Größen und Belegung zum Cursor-Eintrag |
| `brief`, `thumbnails` | Mehrspaltige Kurzliste, Kacheln | wie `list` | Teilen sich das View-Model der Liste; nur der Renderer unterscheidet sich |
| `terminal` | Terminal-Control | `HasLocation` | Arbeitsverzeichnis folgt wahlweise dem aktiven Panel (§11) |
| `jobs` | Auftragsliste | – | Laufende und abgeschlossene Aufträge |

Eine Ansichtsart besteht aus zwei Beans: der Fabrik für das View-Model (`ViewKind`, ohne JavaFX) und dem Renderer (`ViewRenderer`, scala-jfx). Der Kern kennt nur die erste Hälfte.

```scala
// jcommander-core – Verträge der Ansichten, ohne JavaFX
trait ViewKind:
  def id: ViewKindId
  def newState(start: Option[Location]): ViewState
  def open(state: ViewState, panel: PanelContext): View

trait View:
  def kind: ViewKindId
  def capability[C](using ClassTag[C]): Option[C]
  def close(): Unit

// jcommander-ui
trait ViewRenderer:
  def kind: ViewKindId
  def render(view: View)(using AbstractComponent): Unit
```

### 7.3 Fähigkeiten

```scala
// jcommander-core – gegen diese Traits arbeiten Befehle und Panel-Rahmen
trait HasLocation:     def location: ReadOnlyProperty[Location]
trait Navigable:       def navigate(to: Location, focus: Option[String] = None): Unit
trait Markable:        def toggleMark(): Unit; def invertMarks(): Unit; def markAll(): Unit
trait Sortable:        def sort: ReadOnlyProperty[SortSpec]; def sortBy(spec: SortSpec): Unit
trait QuickSearchable: def quickSearch(text: String): Unit
trait Refreshable:     def refresh(): Unit
trait TransferTarget:  def targetLocation: Location

trait HasSelection:
  def cursor: ReadOnlyProperty[Option[Item]]
  def marked: ReadOnlyListProperty[Item]
  def effective: Seq[Item]                     // die Markierten, sonst der Cursor-Eintrag
```

Der `Workspace` kennt zwei Rollen:

- **aktiv** – das fokussierte Panel.
- **Ziel** – das zuletzt aktive *andere* Panel, dessen Ansicht `TransferTarget` anbietet. Bei zwei Listen ist das exakt das „andere Panel" des Norton Commander; mit Baum und Liste ist der im Baum gewählte Ordner das Ziel.

Beide Rollen sind Properties: `active` wird gesetzt, `target` ist ein `computed` daraus. Der Panel-Rahmen bindet an die beobachtbaren Teile der Fähigkeiten – die Pfadzeile an `location`, die Fußzeile an `marked`.

### 7.4 Kopplung

Eine Ansicht kann an ein anderes Panel gekoppelt sein. Das deckt Baum, Schnellansicht und Info mit einem Mechanismus ab.

| Kopplung | Verhalten | Beispiel |
| --- | --- | --- |
| unabhängig | Eigener Ort, eigene Navigation | Liste |
| folgt | Zeigt, was zum Cursor des aktiven Panels gehört | Schnellansicht, Info |
| treibt | Cursorbewegung navigiert ein anderes Panel | Baum neben einer Liste |

### 7.5 Die Listenansicht

1. **Laden.** `navigate` bricht die laufende Ladung ab und startet einen Task. Der Provider liefert Schübe; der erste erscheint sofort.
2. **Zeilen.** Aus Einträgen werden einmalig fertige Zeilen (Anzeigename, Erweiterung, Größen- und Datumstext, Icon-Schlüssel). Zellen formatieren nichts.
3. **Sortieren und Filtern** rechnet das Modell außerhalb des App-Thread und setzt das fertige Ergebnis auf dem App-Thread in seine `ListProperty` (`setAll`). Die Tabelle sortiert nie selbst: `..` bleibt oben, Ordner zuerst, natürliche Reihenfolge und gemerkte Sortierung je Ordner sind Regeln der Domäne.
4. **Cursor und Markierungen gehören dem View-Model**, nicht dem Auswahlmodell der Tabelle. Sie überleben Aktualisierungen über den Namen. Markierte, ausgeschnittene und versteckte Zeilen sind Pseudo-Klassen der Zeile.
5. **Überwachung.** Ereignisse des `DirectoryWatcher` werden gebündelt und als einzelne Zeilenänderungen eingespielt.
6. **Nachladen.** Icons und Ordnergrößen kommen asynchron und ersetzen Platzhalter.
7. **Anbindung.** Die Tabelle sieht die Zeilen über die Brücke als `ObservableList`; jede Listenänderung des Modells kommt dort als genau eine JavaFX-Änderung an. Ein Verzeichniswechsel schreibt Ort, Zeilen und Cursor in einem `Property.batch` und erreicht die Tabelle als eine zusammenhängende Aktualisierung. Die Zeilenliste vergleicht per Identität (`Equality.reference`), damit `setAll` bei sehr großen Ordnern nicht jede Zeile strukturell vergleicht.

### 7.6 Die Baumansicht

Der Baum zeigt Ordner (wahlweise auch Archive als Knoten). Kinder werden beim Aufklappen als Task geladen; überwacht werden nur aufgeklappte Knoten. Als treibende Ansicht navigiert er das gekoppelte Panel mit kurzer Verzögerung nach der Cursorbewegung.

Seine Auswahl (`HasSelection`) ist der Ordner unter dem Cursor; Markierungen kennt er nicht, `marked` bleibt leer. Damit wirken F5, F6 und F8 auf diesen Ordner, F7 legt über `HasLocation` darin einen Ordner an, und als `TransferTarget` nimmt er auf, was ein anderes Panel kopiert oder verschiebt – alles ohne Sonderfall. Was `Markable` oder `Sortable` verlangt, ist im Baum deaktiviert (§8.1).

### 7.7 View-Model und Renderer

Ein View-Model ist eine gewöhnliche Klasse auf `scala-ee-property`. Es kennt Dienste des Kerns, aber kein Control.

```scala
// jcommander-presentation – kein JavaFX
final class FileListModel(state: FileListState, vfs: Vfs, tasks: Tasks)
    extends View, HasLocation, HasSelection, Navigable, Markable, Sortable, Refreshable, TransferTarget:

  private val rowsOf = ListProperty.from[Row](Nil, Equality.reference)
  private val busy   = Property(false)

  val location: ReadOnlyProperty[Location] = state.location      // Teil des gespeicherten Zustands
  val rows: ReadOnlyListProperty[Row]      = rowsOf
  val loading: ReadOnlyProperty[Boolean]   = busy
  val summary: ReadOnlyProperty[Message]   = computed { summarize(rowsOf()) }
  val cursorIndex                          = Property(0)         // beschreibbar: ein Mausklick setzt den Cursor
  val filter                               = Property("")        // beschreibbar: ein echtes Eingabefeld

  def navigate(to: Location, focus: Option[String]): Unit = ???  // Task starten, Ergebnis in einem batch veröffentlichen
```

Der Renderer ist die einzige Stelle, an der beide Welten zusammenkommen:

```scala
// jcommander-ui
import com.anjunar.scalaee.property.javafx.*                     // die Brücke
import com.anjunar.jcommander.ui.bridge.given                    // FxScope aus der Komponente (§15.1)

def render(view: View)(using AbstractComponent): Unit =
  val model = view.asInstanceOf[FileListModel]
  when(model.loading.asObservable) { label(i18n"Lade …") }       // scala-jfx nimmt ObservableValue[Boolean] schon an
  tableView(model.rows.asObservableList) { /* Spalten */ }       // Listenschritte werden JavaFX-Listenänderungen
  textField { bindText(model.filter.asFxProperty) }              // zwei Wege, ohne Echo
```

Ein View-Model lässt sich damit ohne JavaFX testen: Der Test ruft `navigate` auf, lässt den deterministischen `AppThread` laufen und prüft `rows` und `location`.

---

## 8. Befehle, Tastatur, Menüs

### 8.1 Befehle als annotierte Methoden

Ein Befehl ist eine Methode einer Bean. Seine **Parameter sind seine Voraussetzungen**: Der Dispatcher löst jeden Parameter aus den Fähigkeiten des aktiven Panels auf, mit `@target` aus denen des Zielpanels. Lässt sich ein Parameter nicht auflösen, ist der Befehl deaktiviert – in Menü, Befehlsleiste und Kontextmenü gleichermaßen.

```scala
// jcommander-core – Annotationen und Marker
@reflect final class Command(val id: String) extends StaticAnnotation
@reflect final class target extends StaticAnnotation
trait CommandSet                                        // Marker für Beans mit Befehlen

// jcommander-core
@Singleton                                              // kein Client-Proxy: aufgerufen wird das echte Objekt
class TransferCommands(operations: OperationService, interaction: Interaction) extends CommandSet:

  @Command("file.copy")
  def copy(source: HasSelection, @target destination: TransferTarget): Unit =
    val request = OperationRequest.copy(source.effective.map(_.location), destination.targetLocation)
    interaction.ask(Confirm.transfer(request)).foreach(operations.submit)

// Registrierung – nur Build-Zeit-Metadaten, keine Laufzeit-Reflection
@ApplicationScoped
class ReflectiveCommandRegistry(sets: Instance[CommandSet]) extends CommandRegistry:
  private val commands =
    for
      handle <- sets.handles.toSeq
      method <- handle.bean.beanClass.methods if method.isAnnotated[Command]
    yield bind(handle.get, method)     // Parametertypen → Fähigkeiten; Aufruf über method.invoke(bean, args*)
```

Ob ein Befehl ausführbar ist, ist selbst eine Property. Menüeinträge und Befehlsleiste binden über die Brücke daran:

```scala
def enabled(id: CommandId): ReadOnlyProperty[Boolean] =
  computed { parametersOf(id).forall(resolvable(_, workspace.active(), workspace.target())) }
```

Titel und Beschreibung eines Befehls kommen aus dem Nachrichtenkatalog (`command.file.copy`).

### 8.2 Keymap

Die Tastenbelegung ist eine Liste aus Taste, Befehl und Kontext:

```json
{ "key": "F5", "command": "file.copy", "when": "panel" }
```

- **Standard** liegt als Ressource bei (`keymap.default.json`, Anhang A), **Abweichungen** stehen in `config.json`.
- **Kontexte:** `global`, `panel`, `view:<kind>`, `viewer`, `editor`, `terminal`, `textInput`. Aufgelöst wird von innen nach außen entlang des Fokus. In einem Textfeld gewinnen Tippzeichen, im Terminal fast alles.
- **Ablauf:** Tastenfilter auf Scene-Ebene → `KeyChord` → Keymap → Befehl → Ereignis verbraucht.
- **Schnellsuche:** Zeichen ohne Belegung gehen an `QuickSearchable` der aktiven Ansicht.

### 8.3 Menüs, Befehlsleiste, Kontextmenü, Drag & Drop

- **Menüs** sind eine Liste von Befehls-IDs. Jeder Eintrag bindet an eine `Action` (Text, Tastenkürzel, aktiv/inaktiv), die scala-jfx bereitstellt (§15.2).
- **Befehlsleiste** ist die Projektion der Keymap auf F1 bis F10 für die gerade gehaltenen Modifikatortasten. Sie zeigt mit Umschalt, Alt oder Strg sofort die jeweilige Ebene.
- **Kontextmenü** besteht aus eigenen Befehlen; wo der `ShellService` es kann, hängt das native Menü des Betriebssystems daran.
- **Drag & Drop** löst `file.copy` oder `file.move` aus, mit den gezogenen Einträgen als Quelle und dem Ablageort als Ziel. Nach außen (Explorer) geht es über das `Dragboard`.

---

## 9. Zustand & `config.json`

### 9.1 Zustandsbaum

```
AppState
├─ version
├─ settings      Allgemein · Panels · Operationen · Betrachter · Editor · Plattform (Modus, Backends) · Keymap-Abweichungen
├─ session
│   ├─ windows[] Geometrie · layout: split(orientation, ratio, first, second) oder panel(id, tabs[], active)
│   │            tabs[]: ViewState je Ansichtsart (list: Ort, Sortierung, Cursor · tree: Wurzel, aufgeklappt, Kopplung · …)
│   └─ activePanel
├─ favorites[]
├─ remotes[]     ohne Geheimnisse
├─ folderSorts{} gemerkte Sortierung je Ordner
└─ history       Verzeichnisse, Suchmuster
```

```scala
// jcommander-state – Property-Halter; gespeichert werden genau die Property-Mitglieder
final class AppState:
  val version     = Property(1)
  val settings    = Property(Settings())
  val session     = Property(Session())
  val favorites   = ListProperty[Favorite]()
  val remotes     = ListProperty[RemoteProfile]()
  val folderSorts = MapProperty[String, SortState]()

sealed trait LayoutNode                       // "kind": split | panel

// Marker; offen, damit jede Ansichtsart ihre Zustandsklasse mitbringt
trait ViewState

// jcommander-presentation – bei der Ansichtsart, zu der sie gehört
@stateKind("list")
final class FileListState extends ViewState:
  val location = Property(Location.home)
  val sort     = Property(SortState())
  val cursor   = Property(Option.empty[String])
```

Regeln:

- **Ein Baum, ein Besitzer.** Der Baum gehört dem App-Thread (ein Thread je Property-Graph). View-Models hängen direkt an seinen Properties; die Oberfläche erreicht ihn nur über die Brücke (§15.1).
- **Flüchtiges gehört nicht hinein:** Verzeichnisinhalte, Markierungen, laufende Aufträge, Caches, Geheimnisse.
- **Polymorphie über `kind`.** Die Zuordnung von Diskriminator und Klasse kommt aus Reflection (`subtypesOf[ViewState]` plus Annotation). Eine neue Ansichtsart erweitert das Format, ohne dass der Codec sie kennt.

### 9.2 Speichern und Laden

| Betriebssystem | Datei |
| --- | --- |
| Windows | `%APPDATA%\JCommander\config.json` |
| Linux | `$XDG_CONFIG_HOME/jcommander/config.json`, sonst `~/.config/jcommander/config.json` |
| macOS | `~/Library/Application Support/JCommander/config.json` |

- **Laden heißt Mischen.** Die Datei wird in den bestehenden Baum gemischt: Fehlende Felder behalten ihre Vorgabe, Bindungen bleiben bestehen.
- **Schreiben ist atomar:** temporäre Datei, dann Verschieben; die vorige Fassung bleibt als `.bak`.
- **Versionen:** Feld `version`; Migrationen arbeiten auf dem JSON-Baum, bevor gemischt wird.
- **Defekte Datei:** beiseitelegen, mit Vorgaben starten, Hinweis anzeigen.
- **Zeitpunkt:** entprellt nach Änderungen und beim Beenden. Serialisiert wird auf dem App-Thread (der Baum ist klein), geschrieben auf einem IO-Thread.
- `--config <Datei>` überschreibt den Ort.

### 9.3 Codec-Port und `scala-ee-json-mapper`

```scala
// jcommander-state – Port und Adapter liegen im selben Modul, weil der Port den Zustandsbaum kennt
trait StateCodec:
  def write(state: AppState): String
  def merge(json: String, into: AppState): Unit
```

Bis `scala-ee-json-mapper` existiert, implementiert `jcommander-state` den Port mit einem kleinen, reflection-getriebenen Codec nach dem Muster des JSON-Piloten in `scala-ee-property`. Er hält dieselben Regeln ein, damit sich **das Dateiformat beim Umstieg nicht ändert**; Golden-Files sichern das ab (§14). Der Umstieg ist dann der Austausch einer Bean.

Was JCommander vom Mapper braucht:

1. Abbildung von Klassen mit `Property`-, `ListProperty`-, `SetProperty`- und `MapProperty`-Mitgliedern.
2. **Mischen in bestehende Objekte** statt Neuaufbau.
3. Polymorphie über einen Diskriminator, aufgelöst über Reflection.
4. Toleranz gegenüber unbekannten Feldern und unbekannten `kind`-Werten (Datei einer neueren Version).
5. Enums als Namen, `Option`, verschachtelte Objekte, stabile Feldreihenfolge, lesbare Einrückung.
6. Registrierbare Konverter für Wertklassen (`Location` ⇄ URI, `KeyChord` ⇄ `"Ctrl+Shift+F"`).

### 9.4 Beispiel

```json
{
  "version": 1,
  "settings": {
    "general":    { "locale": "de", "theme": "system", "restoreSession": true },
    "panels":     { "showHidden": false, "foldersFirst": true },
    "operations": { "useTrash": true, "confirmDelete": true, "confirmOverwrite": true },
    "platform":   { "mode": "auto", "backends": { "fileOperations": "win32" } },
    "keymap":     [ { "key": "Ctrl+Shift+C", "command": "path.copy", "when": "panel" } ]
  },
  "session": {
    "windows": [ {
      "bounds": { "x": 120, "y": 80, "width": 1320, "height": 780, "maximized": false },
      "layout": {
        "kind": "split", "orientation": "horizontal", "ratio": 0.5,
        "first":  { "kind": "panel", "id": "left", "active": 0, "tabs": [
          { "kind": "list", "location": "file:///C:/Projekte", "sort": { "key": "name", "descending": false }, "cursor": "build.sbt" } ] },
        "second": { "kind": "panel", "id": "right", "active": 0, "tabs": [
          { "kind": "tree", "location": "file:///C:/", "coupling": "drives", "panel": "left" } ] }
      }
    } ],
    "activePanel": "left"
  },
  "favorites": [ { "name": "Projekte", "location": "file:///C:/Projekte" } ],
  "remotes":   [ { "id": "nas", "host": "nas.local", "port": 22, "user": "admin", "auth": "key" } ]
}
```

---

## 10. Betrachter & Editor

Ein Betrachter-Modus ist eine Bean, die sagt, ob sie einen Inhalt darstellen kann. Das Fenster wählt den besten Modus und erlaubt den Wechsel zwischen allen passenden.

```scala
// jcommander-viewer
trait ViewerMode:
  def id: String
  def accepts(probe: ContentProbe): Option[Int]        // Name, Größe, Magic Bytes → Priorität
  def render(content: ContentSource)(using AbstractComponent): Unit
```

| Modus | Darstellung |
| --- | --- |
| Bild | `ImageView`; Blättern durch die Bilder des Ursprungspanels |
| Tabelle (CSV/TSV) | `TableView` |
| Struktur (JSON/YAML/TOML/XML) | `TreeView` |
| Markdown, HTML | `TextFlow` aus einem Markdown-Baum; HTML wird vorher reduziert, kein `javafx-web` |
| Code | Code-Control mit Hervorhebung |
| Text und Hex | Virtualisierte Zeilenansicht über Zeilenindex und positionierte Lesezugriffe – auch für sehr große Dateien |

Der Modus „Archivinhalt" der Vorlage ist hier keine eigene Darstellung: Er zeigt die gewöhnliche Listenansicht auf der `archive:`-Location.

Der **Editor** nutzt `CodeArea`/`RichTextArea` aus `jfx.incubator.richtext`, gekapselt in einem scala-jfx-Modul (§15.2), damit Änderungen der Incubator-API an einer Stelle aufgefangen werden. Speichern läuft über die `ContentSource` zurück ins virtuelle Dateisystem. Fällt das Incubator-Modul aus (§17, Nr. 4), bleibt `TextArea` als Rückfall.

---

## 11. Suche & Terminal

**Suche.** Eine Suche ist ein Job über das virtuelle Dateisystem und läuft damit auch in Archiven und auf SFTP. Die Anfrage enthält Namensmuster (Glob oder Regex), Ausschlüsse, Tiefe, Groß-/Kleinschreibung und hat Platz für Inhalts-, Größen- und Datumsfilter. Ergebnisse strömen in die virtuelle Location `search:<id>` und werden von einer gewöhnlichen Listenansicht gezeigt – im Suchdialog oder als Tab.

**Terminal.** Stufe 1 startet ein externes Terminal im aktuellen Ordner (`TerminalService`). Stufe 2 ist die Ansichtsart `terminal`: Ein PTY aus der nativen Bibliothek (ConPTY, `forkpty`) speist ein Terminal-Control, das als eigenes scala-jfx-Modul entsteht. Das ist der größte Einzelbaustein und steht deshalb am Ende (§16).

---

## 12. Querschnitt

### 12.1 Regeln für CDI

- **Dienste sind Traits.** Normal-gescopte Klassen werden nur dann als Klasse proxied, wenn ihre Konstruktion nachweislich seiteneffektfrei ist. Injiziert wird deshalb immer über den Trait; die Implementierung ist `@ApplicationScoped`.
- **Der Primärkonstruktor ist der Injektionspunkt.** Kein Feld-Inject, kein Service-Locator.
- **Mehrere Implementierungen** kommen über `Instance[T]`: `VfsProvider`, `ArchiveBackend`, `OperationEngine`, `ViewKind`, `ViewRenderer`, `ViewerMode`, `CommandSet`.
- **Auswahl je Betriebssystem** läuft über `@Candidate` und Produzenten (§5.3), nicht über `@Alternative`.
- **Vielfach vorkommende, zustandsbehaftete Objekte sind keine Beans.** View-Models, Jobs und VFS-Sitzungen entstehen über Fabrik-Beans.
- **CDI endet an der Fensterwurzel.** scala-jfx-Komponenten sind keine Beans. `Main` holt die Dienste aus dem Container und stellt sie an der Wurzelkomponente über `Context[A]` bereit; darunter gilt die Komponenten-DI von scala-jfx.
- **Events sind grob und laufen auf dem App-Thread.** Aus Hintergrund-Threads wird mit `fireAsync` und dem `ExecutionContext` des App-Thread gefeuert. Hochfrequenter Fortschritt geht nicht über Events, sondern gedrosselt direkt ins View-Model.
- **Tests** ersetzen Beans über `@Alternative @Priority` und das `CdiTestKit`.

### 12.2 Regeln für Reflection

| Verwendung | Mittel |
| --- | --- |
| Befehle finden, Parameter auf Fähigkeiten abbilden, aufrufen | `beanClass.methods`, `isAnnotated[Command]`, `parameters`, `invoke` |
| Backend-Metadaten lesen, ohne die Bean zu erzeugen | `handle.bean.beanClass` und `@Backend` |
| Zustandsmodell abbilden, `kind`-Diskriminatoren auflösen | `properties`, `subtypesOf[ViewState]` |
| Konsistenztests: IDs eindeutig, jede Keymap-Zeile zeigt auf einen Befehl, jeder Befehl hat Titel in allen Katalogen | `Reflection.registry.memberAnnotatedWith[Command]` |
| Später: Einstellungsseiten aus dem `Settings`-Modell erzeugen | `properties` und eigene Annotationen |

Eigene Annotationen sind Scala-`StaticAnnotation`s mit `@reflect` und öffentlichen `val`-Parametern. Unter `ReflectionScope.Annotated` muss alles markiert sein, was beschrieben werden soll – auch die Zustandsklassen. Die Grenze: Es gibt nur Klassen, die der Build gesehen hat. Erweiterbarkeit heißt ein weiteres sbt-Modul, das `jcommander-app` einbindet, kein Plug-in-Verzeichnis.

### 12.3 Threading

| Thread | Aufgabe | Regel |
| --- | --- | --- |
| **App-Thread** (FX Application Thread) | Oberfläche und der gesamte Property-Graph (Zustandsbaum, View-Models, Zustand der Dienste), Befehle, CDI-Events | Blockiert nie. `scala-ee-property` kennt keine Sperren: Hintergrund-Threads schreiben nie in eine Property, sie übergeben ihr Ergebnis über den `AppThread`-Port |
| **Virtuelle Threads** | VFS-Aufrufe, Tasks, Jobs der Stream- und NIO-Engine | Blockierende SPI, Abbruch über `Cancel` |
| **Plattform-Threads** | Blockierende FFM-Downcalls (`jcn_op_poll`) | Eigene Threads, weil ein Downcall den Träger eines virtuellen Threads pinnt |
| **Threads der nativen Bibliothek** | Win32-Kopierer, STA-Thread für Shell und COM | Betreten die JVM nie |

### 12.4 Fehler

Adapter übersetzen technische Fehler (`IOException`, Win32-Fehlercodes, SSH-Status) in eine Fehler-ADT der Domäne: *nicht gefunden, Zugriff verweigert, existiert bereits, nicht leer, kein Platz, in Benutzung, ungültiger Name, Verbindung verloren, Anmeldung fehlgeschlagen, nicht unterstützt, abgebrochen, sonstiger IO-Fehler*. Der Kern entscheidet nach der Art (bei „Zugriff verweigert" die Rechteerhöhung anbieten), die Oberfläche übersetzt in Text. Kein Fehler verschwindet an einer Threadgrenze: Tasks und Jobs liefern Ergebnis oder Fehler als Wert.

### 12.5 Internationalisierung

Kern und Adapter liefern nie fertigen Text, sondern `Message(key, args)`. Formatiert wird erst in der Oberfläche über den `I18nRuntime` von scala-jfx. Jedes Modul mit Oberfläche bringt seinen Katalog mit; Deutsch und Englisch sind von Anfang an vollständig, ein Test prüft die Schlüssel beider Kataloge.

### 12.6 Sicherheitsregeln

- Rekursives Löschen und Kopieren folgt nie Verknüpfungen oder Junctions aus dem Baum hinaus.
- Die Zip-Slip-Prüfung sitzt zentral im Archiv-Provider, nicht in den Backends.
- Geheimnisse stehen nie in `config.json`; Host-Keys werden geprüft und nur nach Rückfrage gemerkt.
- Temporäre Kopien liegen in einem nutzereigenen Cache-Verzeichnis und werden beim Schließen der `ContentSource` entfernt.

### 12.7 Startablauf

1. `Main` wertet Argumente aus (`--config`, `--portable`, Startpfade) und liest die Konfigurationsdatei als Text.
2. Der CDI-Container startet.
3. JavaFX startet. Auf dem App-Thread entsteht der Zustandsbaum, die Datei wird hineingemischt, der Plattform-Modus als unveränderlicher Schnappschuss festgehalten.
4. Backends werden beim ersten Bedarf ausgewählt (§5.3).
5. Fenster und Layoutbaum werden aus der Sitzung aufgebaut; jede Ansicht lädt ihren Inhalt als Task.
6. Beim Beenden: Rückfrage bei laufenden Aufträgen, Zustand speichern, Mounts schließen, Container schließen.

---

## 13. Build & Auslieferung

```scala
// build.sbt – Skizze
lazy val domain       = module("domain")
lazy val spi          = module("spi").dependsOn(domain)
lazy val state        = module("state").dependsOn(spi)
lazy val core         = module("core").dependsOn(spi, state)
lazy val presentation = module("presentation").dependsOn(core)      // kein JavaFX
lazy val ui           = module("ui").dependsOn(presentation)        // + scala-jfx-controls, scala-ee-property-javafx
lazy val viewer       = module("viewer").dependsOn(ui)
lazy val app          = module("app")
  .dependsOn(viewer, vfsLocal, vfsArchive, vfsSftp, platformPortable)
  .dependsOn(platformModulesForBuildOs*)                            // wie openJfxPlatform heute
  .settings(cdiApplication := true)                                 // nur hier
```

- **Versionen** der Familien-Snapshots (CDI, Reflection, Property, scala-jfx) werden an einer Stelle festgelegt; `scala-ee-property` ist bisher nicht veröffentlicht und kommt wie die anderen über `publishLocal`. Das Brückenmodul `scala-ee-property-javafx` trägt die Version von `scala-ee-property` und kommt mit ihm. Seine JavaFX-Abhängigkeit ist `Provided`; Version und Plattform-Classifier bestimmt JCommander.
- **Native Bibliothek:** Ein sbt-Task ruft CMake auf und legt das Ergebnis unter `native/<os>-<arch>/` in die Paketierung. Geladen wird aus dem Verzeichnis neben der Anwendung oder aus einem per System-Property gesetzten Pfad.
- **JVM-Paket:** jpackage-Abbild mit der nativen Bibliothek im Anwendungsverzeichnis.
- **Native Image:** Der vorhandene `nativeImage`-Task wandert nach `jcommander-app`. `reachability-metadata.json` enthält Ressourcen (CSS, Kataloge, Standard-Keymap) und den `foreign`-Abschnitt (§5.5).
- **CI:** `cdiValidate` und Tests auf allen Betriebssystemen; native Bibliothek, FFM-Tests und Native-Image-Start auf Windows.

---

## 14. Teststrategie

| Ebene | Gegenstand | Mittel |
| --- | --- | --- |
| **Domäne** | Sortierung, Pfadlogik, Konfliktregeln, Auswahl | Reine Unit-Tests |
| **Port-Verträge** | Jeder Port hat eine abstrakte Suite in `jcommander-spi-testkit` | Jede Implementierung besteht dieselbe Suite: lokal, Archiv, SFTP gegen einen eingebetteten Testserver; NIO-, Stream-, Win32- und Shell-Engine. **Das sichert die Gleichwertigkeit der Modi.** |
| **Kern** | Workspace, Befehle, Aufträge, Entscheidungsgedächtnis | `CdiTestKit`, `MemoryVfs`, deterministischer `AppThread`, geskriptete `Interaction` |
| **Präsentation** | View-Models | Ohne JavaFX und ohne Display; der Property-Graph läuft auf dem Test-Thread |
| **Brücke** | `scala-ee-property-javafx` | Tests in scala-ee-property, ohne Toolkit und Display (nur `javafx-base`): jede Schrittart einer Listenänderung, kein Echo bei Zwei-Wege-Bindung, Freigabe beim Schließen des `FxScope`, Lecktests nach dem Muster des Kerns. Das Zusammenspiel mit echten Controls prüft JCommander (Durchstich 0 c) |
| **Oberfläche** | Wenige Tests je Ansicht | FX-Tests von scala-jfx (brauchen ein Display) |
| **Zustand** | Format und Migrationen | Golden-Files für `config.json` |
| **Nativ** | C++-Tests; FFM-Durchstich aus Scala | Windows-CI |
| **Native Image** | Start, Listing, eine Kopie über die native Engine | Rauchtest |
| **Konsistenz** | Befehls-IDs, Keymap, Kataloge | Reflection-basierter Test (§12.2) |

---

## 15. Erweiterungen an den Bibliotheken

JCommander braucht Bausteine, die es in den Bibliotheken heute nicht gibt. Sie entstehen dort, wo sie hingehören – generisch, mit Tests und einem Abschnitt im Architekturdokument der jeweiligen Bibliothek: die Brücke zu JavaFX in scala-ee-property (§15.1), die UI-Bausteine in scala-jfx (§15.2). Die beiden Bibliotheken kennen einander auch danach nicht.

### 15.1 Das Brückenmodul `scala-ee-property-javafx`

Das Modul gibt es noch nicht; es entsteht als Erstes (Phase 0 und 1), und zwar im Repository von scala-ee-property. Es ist die einzige Stelle, an der `scala-ee-property` und JavaFX einander sehen (§3.1). Maßgeblich ist Abschnitt 24 im [Architekturdokument von scala-ee-property](../scala-ee-property/docs/ARCHITECTURE.md): ADR-P14, dort angenommen; Q-P63 bis Q-P66 sind entschieden (E-P69, E-P72), gebaut wird es in Phase 7 von scala-ee-property. Dieser Abschnitt fasst zusammen, was JCommander davon nutzt.

| Eigenschaft | Festlegung |
| --- | --- |
| **Ort** | Repository von scala-ee-property, Verzeichnis `javafx/`, Artefakt `scala-ee-property-javafx`, Package `com.anjunar.scalaee.property.javafx` |
| **Plattformen** | Nur die JVM-Zeile; sie läuft auch im GraalVM Native Image. Scala.js und Scala Native bekommen keine Zeile, weil es dort kein JavaFX gibt |
| **Abhängigkeiten** | Der Kern `scala-ee-property` und `javafx-base`, Letzteres als `Provided`: Version und Plattform-Classifier bringt die Anwendung mit. Keine Abhängigkeit von scala-jfx, von Controls oder von `javafx-graphics` |
| **Was unverändert bleibt** | Der Kern hängt weiter nur von der Standardbibliothek ab und behält seine vier Zielplattformen. scala-jfx bleibt frei von scala-ee-property; seine POM-Prüfung (`verifyPom`) gilt unverändert |
| **Warum dort** | Die Brücke übersetzt die Semantik des Kerns: Schrittarten der Listen, `batch`, `skipPending`, die Zustellung über die Warteschlange. Ändert sich davon etwas, bricht sie im selben Build. Außerdem kann sie jede JavaFX-Anwendung auf scala-ee-property nutzen, auch eine ohne scala-jfx |
| **Thread** | Ein Thread je Property-Graph, wie im Kern; für die Oberfläche ist das der FX Application Thread. Jede Anbindung prüft ihn beim Anlegen und vor jeder Lieferung an JavaFX über ihren `FxScope`; ein Schreibzugriff aus einem fremden Thread scheitert so beim Schreibenden. Die Brücke wechselt nie selbst den Thread |
| **Lebenszyklus** | Jede Anbindung gehört einem `FxScope` und endet mit ihm |
| **Inhalt** | Nur Verbindung. Keine Umrechnung, keine Formatierung, kein Zustand – das gehört als `computed` ins View-Model |

```scala
// scala-ee-property/build.sbt – Skizze
lazy val javafxMatrix = projectMatrix
  .in(file("javafx"))
  .withId("scalaEePropertyJavaFx")
  .dependsOn(coreMatrix)
  .settings(
    name := "scala-ee-property-javafx",
    libraryDependencies += "org.openjfx" % "javafx-base" % javafxV % Provided classifier javafxPlatform  // OpenJFX 25 wie scala-jfx
  )
  .jvmPlatform(scalaVersions = Seq(scalaV), settings = jvmSettings)   // keine JS- und keine Native-Zeile
```

Dazu gehören in scala-ee-property:

- ein Abschnitt und eine ADR in dessen Architekturdokument. Dort steht UI-Bindung bisher ausdrücklich außerhalb des Umfangs; für die Brücke wird das angepasst,
- eine eigene Verbotsprüfung in `project/` nach dem Muster der vorhandenen: Erlaubt sind nur die Pakete von `javafx-base` (`javafx.beans`, `javafx.collections`, `javafx.util`),
- der API-Check (MiMa und TASTy-MiMa) wie für Kern, Pfade und Engine, sobald das Modul mit einer Freigabe ausgeliefert wird.

**Besitzer, Thread und Fehlerweg.** Die Brücke kennt keine Komponenten. Was sie von ihrem Besitzer braucht, bekommt sie als Kontext – einen kleinen Trait der Brücke:

```scala
// scala-ee-property-javafx
trait FxScope:
  def own(subscription: javafx.util.Subscription): Unit   // endet mit dem Besitzer
  def checkThread(): Unit                                 // wirft außerhalb des Graph-Threads
  def report(error: Throwable): Unit                      // Fehler eines Controls beim Aktualisieren

object FxScope:
  def manual(): FxScope & AutoCloseable                   // Erzeuger-Thread als Graph-Thread; für Tests und Code ohne scala-jfx
```

```scala
// jcommander-ui, Package com.anjunar.jcommander.ui.bridge – die Klebeschicht:
// die einzige Stelle, die scala-jfx und die Brücke zusammensteckt
given componentScope(using c: AbstractComponent, errors: UiErrorHandler): FxScope with
  def own(s: Subscription): Unit = c.addSubscription(s)
  def checkThread(): Unit        = FxThreadGuard.requireFxThread("bridge")
  def report(e: Throwable): Unit = errors.handle(e, "bridge")
```

`addSubscription` nimmt eine `javafx.util.Subscription`, und dieser Typ liegt in `javafx-base` – die Klebeschicht braucht also keinen Umweg. Sie legt selbst keine Listener an und liegt in `jcommander-ui`, solange JCommander der einzige Nutzer ist (§17, Nr. 9).

**Anbindung am Aufrufort**

| Weg | Wofür | Am Aufrufort |
| --- | --- | --- |
| **Lesen** | Modell → Control. scala-jfx nimmt an vielen Stellen schon beliebige Quellen über Typklassen an (`TextValue`, `FxBooleanSource`, `FxDoubleSource`, `FxIntSource`), darunter `ObservableValue` von `Boolean`, `Int`, `Double` und `String` sowie von allem mit `TextValue`. Genau das liefert `asObservable`; Instanzen für `ReadOnlyProperty` braucht es dafür nicht | `when(model.loading.asObservable) { … }`, `label(model.title.asObservable)` |
| **Listen und zwei Wege** | Wo die DSL eine `ObservableList` oder eine beschreibbare JavaFX-Property verlangt: `tableView`, `listView`, `foreach`, `dynamic`, `bindText`, `bindValue`, `bindSelected`, `bindSelectedItem` | `model.rows.asObservableList`, `model.filter.asFxProperty` |
| **Rückrichtung** | Control → Modell: Werte, die im Control entstehen und die das Modell kennen soll: Fokus, Fenstergröße, Teilerposition, Scrollposition | `model.width.follow(stage.widthProperty)` |

| Element | Von → nach | Verhalten |
| --- | --- | --- |
| `asObservable` | `ReadOnlyProperty[T]` → `ObservableValue[T]` | Ein Weg: Modell → Control |
| `asFxProperty` | `Property[T]` → JavaFX-`Property[T]` | Zwei Wege. Für die typisierten JavaFX-Properties gibt es `asFxBooleanProperty`, `asFxIntegerProperty`, `asFxLongProperty` und `asFxDoubleProperty`; `String` braucht keine Variante |
| `asObservableList` | `ReadOnlyListProperty[T]` → `ObservableList[T]` | Für das Control nur lesbarer Spiegel der gelieferten Änderungen |
| `follow` | `Property[T]` folgt einem `ObservableValue[T]` | Ein Weg: Control → Modell. Die Property ist gebunden, solange der Scope offen ist; ein Schreibversuch wirft |
| `asObservableSet`, `asObservableMap` | Analog für `SetProperty` und `MapProperty` | Erst bei Bedarf |

Alle Elemente nehmen ihren Besitzer als Kontext (`using FxScope`). Im Renderer kommt er aus der Komponente, über die Klebeschicht oben.

**Verhalten, das festliegt**

1. **Am Anfang gewinnt das Modell.** Beim Anbinden übernimmt das Control den Wert der Property – wie bei `bindBidirectional` im Kern.
2. **Kein Echo.** Trägt die Brücke einen Wert aus dem Control ins Modell, sieht ihr eigener Listener diesen Schreibvorgang nicht. Dafür hat der Kern das Muster `Property.batch` mit `skipPending`. In der Gegenrichtung genügt ein Wiedereintrittsschutz, weil JavaFX-Listener synchron laufen.
3. **Ein Batch, eine Aktualisierung.** Änderungen innerhalb von `Property.batch` erreichen JavaFX einmal, am Ende des äußersten Batch und mit dem Nettoergebnis.
4. **Listenänderungen werden Schritt für Schritt übersetzt** (Tabelle unten). Alle Schritte einer `ListChange` bilden zusammen genau eine JavaFX-Änderung; `TableView` und `ListView` behalten dadurch Zellen und Scrollposition. Die JavaFX-Liste ist dafür ein Spiegel, keine Sicht auf die lebende Liste, weil JavaFX während des Aufbaus einer Änderung die Listengröße liest.
5. **Die Liste ist für das Control nur lesbar.** Sortieren, Umordnen und Bearbeiten gehen als Absicht ans View-Model, nie als Schreibzugriff auf die Liste. Deshalb setzt die Tabelle die externe Sortierung voraus (§15.2 Nr. 3).
6. **`null` gibt es im Modell nicht.** Nullbare JavaFX-Werte wie das ausgewählte Element werden als `Option` gebrückt.
7. **Control → Modell erzeugt echte Properties.** Nur der Kern implementiert `ReadOnlyProperty` (ADR-P02 in scala-ee-property); das gilt auch für die Brücke, obwohl sie im selben Repository liegt. Sie hüllt einen JavaFX-Wert deshalb nicht ein, sondern füttert eine eigene `Property`.
8. **Keine Lecks.** Schließt der Besitzer seinen `FxScope` – in JCommander beim Unmount der Komponente –, endet jede Anbindung. Ein `computed`, das nur die Oberfläche beobachtet, wird dann wieder kalt und hält nichts mehr fest.
9. **Fehler bleiben auf ihrer Seite.** Eine Ausnahme, die an der Übergangsstelle ankommt, gibt die Brücke an `FxScope.report`, in JCommander an den `UiErrorHandler`. Sonst käme sie im Schreibvorgang des View-Models an, der die Änderung ausgelöst hat. Scheitert ein Schreibvorgang vom Control ins Modell, setzt die Brücke das Control auf den Wert des Modells zurück. Einzige Ausnahme ist die Thread-Prüfung: Sie wirft, damit der Fehler beim Schreibenden ankommt.
10. **Gleichheit an der Grenze.** JavaFX ruft Change-Listener nur, wenn `equals` einen Unterschied meldet. Eine Property mit `Equality.reference` erreicht bei einem gleichwertigen neuen Objekt deshalb nur die Invalidation-Listener von JavaFX.

| `ListStep` | JavaFX-Änderung (`ObservableListBase`) |
| --- | --- |
| `Inserted` | Hinzugefügt (`nextAdd`) |
| `Removed` | Entfernt (`nextRemove`) |
| `Replaced` | Ersetzt (`nextReplace`) |
| `Moved` | Entfernt und hinzugefügt |
| `Permuted` | Permutation (`nextPermutation`) |

**Später möglich:** scala-jfx könnte die DSL-Eingänge, die heute fest eine `ObservableList` oder eine JavaFX-Property verlangen, auf Quell-Typklassen umstellen, wie `when` es schon tut. Dann entfiele der Adapter am Aufrufort (`tableView(model.rows)`). Die Instanzen für `ReadOnlyProperty` könnte aber weder scala-jfx liefern (es kennt scala-ee-property nicht) noch die Brücke (sie kennt scala-jfx nicht), sondern nur eine Klebeschicht. Das ändert `scala-jfx-core` und `scala-jfx-controls` und ist deshalb ein eigener Schritt (§17, Nr. 9).

### 15.2 Erweiterungen an `scala-jfx`

Diese Erweiterungen entstehen in scala-jfx und bleiben in der JavaFX-Welt: Ihre Signaturen nehmen `ObservableValue`, `ObservableList` und JavaFX-Properties. An das Modell kommen sie über die Brücke (§15.1).

| Nr. | Erweiterung | Wofür in JCommander | Ort | Ab Phase |
| --- | --- | --- | --- | --- |
| 1 | **`Action`**: Text, Symbol, Tastenkürzel, aktiv/inaktiv; `button(action)`, `menuItem(action)` | Befehle an Menü, Befehlsleiste und Kontextmenü binden | `controls` | 1 |
| 2 | **Tastatur**: `KeyChord` (lesen, anzeigen), Tastenfilter auf Scene-Ebene, beobachtbarer Zustand der Modifikatortasten | Keymap-Dispatcher; Befehlsleiste wechselt die Ebene | `core` | 1 |
| 3 | **Tabelle: externe Sortierung** über `sortPolicy` statt der eingebauten `SortedList` | Das Modell sortiert (§7.5) | `controls` | 1 |
| 4 | **Tabelle: leichte Textspalten** ohne Komponenten-Mount je Zelle, feste Zeilenhöhe | Ordner mit 100 000 Einträgen | `controls` | 1 |
| 5 | **Tabelle: Zeilenfabrik** mit Pseudo-Klassen, Steuerung von Fokus und Scrollposition, gebundene Spaltenbreiten und -reihenfolge | Markiert, ausgeschnitten, versteckt; Cursor; Spaltenlayout im Zustand | `controls` | 1 |
| 6 | **`TabPane` aus einer `ObservableList`**, Schließen mit Veto, Umsortieren (`TabDragPolicy`), Kontextmenü am Tab | Tabs als Zustand | `controls` | 1 |
| 7 | **Bindbare Geometrie**: Teilerposition sowie Position, Größe und Maximierung des Fensters als bindbare JavaFX-Properties | Layoutbaum und Fenster im Zustand | `controls`, `core` | 1 |
| 8 | **Bearbeiten in der Zelle** (der native Edit-Modus, dort bisher ausgeklammert) | F2 Umbenennen | `controls` | 2 |
| 9 | **Drag & Drop und Zwischenablage** als DSL (`dragSource`, `dropTarget`) | Dateien ziehen, auch von und zum Explorer | `core` | 2 |
| 10 | **`TreeView` mit Nachladen**: Kinder beim Aufklappen, `isLeaf` aus dem Modell, Aufklapp-Ereignisse | Baumansicht | `controls` | 5 |
| 11 | **Rich-Text-Wrapper** für `jfx.incubator.richtext` | Editor, Code-Betrachter | Neues Modul `scala-jfx-richtext` | 4 |
| 12 | **Virtualisierte Kachelansicht** | Vorschaubilder | `controls` | später |
| 13 | **Terminal-Control** | Eingebettetes Terminal | Neues Modul | später |
| 14 | **Fensterkopf** (`windowHeader`, `WindowHeaderBar`, `DialogHeader`) auf `HeaderBar`/`StageStyle.EXTENDED` mit austauschbarem OS-Layout (`WindowHeaderLayout.Windows/MacOS/Linux`); `FxRuntime.launch(stageStyle = …)` | Eigene Kopfzeile mit Menü und Dateisuche statt nativer Titelleiste, auch in Dialogen; Systemknöpfe und Fensterverhalten bleiben nativ. `Main` schaltet `javafx.enablePreview` ein; nur die zwischen 25 und 26 gleiche API wird genutzt | `core`, `controls` | 1 |
| 15 | **Popover** (`PopoverWindow`, `popover`) am Ankerknoten, mit `:showing` am Anker und `showAndWait` | Laufwerksauswahl unter dem Laufwerks-Button (`Interaction.chooseRoot`) | `core` | 1 |

Regeln dafür:

- Die Erweiterungen kennen JCommander nicht.
- Sie nutzen die native Mechanik von JavaFX (`sortPolicy`, `rowFactory`, `TreeItem`, `TabDragPolicy`, `Dragboard`) und bleiben beim Grundsatz „keine eigenen Controls" – einzige Ausnahme ist das Terminal.
- Rich-Text ist ein **optionales Modul**. `scala-jfx-core` und `scala-jfx-controls` bleiben frei von Drittabhängigkeiten und Incubator-Modulen – auch von scala-ee-property: Die Anbindung an Properties liegt in der Brücke (§15.1).

---

## 16. Stufenplan

Die Phasen 3 bis 7 sind Adapter hinter Ports und lassen sich umordnen oder nebeneinander bauen.

| Phase | Inhalt | Ergebnis |
| --- | --- | --- |
| **0 – Durchstiche** | (a) FFM-Downcall in eine C++-DLL, auf der JVM und im Native Image; (b) Mini-Zustandsbaum mit `scala-ee-property` und Übergangs-Codec; (c) Kern der Brücke `scala-ee-property-javafx` (das Modul in scala-ee-property, der Durchstich in JCommander): eine `ListProperty` mit 100 000 Zeilen in einer `TableView` mit leichten Spalten, dazu eine Zwei-Wege-Bindung ohne Echo; (d) Backend-Auswahl mit `@Candidate` und Produzent unter `cdiValidate`; (e) Incubator-Rich-Text im Native Image | Die fünf größten Risiken sind beantwortet |
| **1 – Skelett** | Module, CDI-Komposition, Zustand und `config.json`, Workspace mit Layoutbaum und Tabs, Listenansicht auf lokalem VFS im portablen Modus, Befehle, Keymap, Befehlsleiste, Navigation, Markieren, Sortieren, Schnellsuche; Brückenmodul `scala-ee-property-javafx` samt Abschnitt und ADR in scala-ee-property, Klebeschicht in `jcommander-ui`, scala-jfx-Erweiterungen 1–7 | Bedienbarer Commander ohne Operationen |
| **2 – Operationen** | `JobManager`, Stream- und NIO-Engine, Konflikte und „für alle", Papierkorb (portabel), Zwischenablage, Drag & Drop, Überwachung, Umbenennen in der Zeile, Favoriten, Laufwerke | Vollwertig lokal, portabel |
| **3 – Windows nativ** | C++-Bibliothek, `win32`- und `shell`-Engine, Icons, Kontextmenü, Eigenschaften, Zwischenablage mit Ausschneiden, Rechteerhöhung, Laufwerke, Überwachung, Taskleiste | Nativer Modus unter Windows |
| **4 – Betrachter & Editor** | `ContentSource`, Modi, Editor, Rich-Text-Modul | F3 und F4 für alle Provider |
| **5 – Weitere Ansichten** | Baum, Schnellansicht, Info, Layout-Befehle, Suche mit Ergebnis-Panel | Mehr als Tabellen |
| **6 – Archive** | Provider, Backends, Packen und Entpacken als Aufträge | Archive als Ordner |
| **7 – SFTP** | Provider, Profile, Host-Keys, `SecretStore` | Remote vollwertig |
| **8 – Ausbau** | Eingebettetes Terminal, native Backends für Linux und macOS | – |

Der Umstieg auf `scala-ee-json-mapper` ist an keine Phase gebunden: Er tauscht den Codec hinter `StateCodec`, sobald der Mapper existiert.

Aus dem Bestand übernommen werden CSS, Icons, Texte und Dialog-Layouts – als Material, nicht als Struktur.

---

## 17. Offene Entscheidungen & Annahmen

### Entschieden

| Datum | Entscheidung |
| --- | --- |
| 2026-12-05 | View-Models stehen direkt auf `scala-ee-property`. JavaFX-Properties werden ausschließlich über ein neu zu bauendes Brückenmodul angebunden (§3.1, §15.1). |
| 2026-12-05 | Das Brückenmodul entsteht im Repository von scala-ee-property (dort Q-P63, E-P69). Sein Zuschnitt steht dort in Abschnitt 24 und ist entschieden (ADR-P14 angenommen; Q-P64 bis Q-P66 wie empfohlen, E-P72): `scala-ee-property-javafx`, nur JVM, abhängig vom Kern und von `javafx-base`, nicht von scala-jfx. Was scala-jfx-spezifisch ist (Besitzer, Thread-Prüfung, Fehlerweg), steckt eine Klebeschicht in `jcommander-ui` über `FxScope` an (§15.1). |

### Offen

| Nr. | Thema | Stand |
| --- | --- | --- |
| 1 | **Modell des JSON-Mappers** | *Annahme:* `scala-ee-json-mapper` bildet Property-Halter ab und mischt in bestehende Objekte, wie der Pilot in `scala-ee-property`. Trifft das nicht zu, ändert sich der Codec in `jcommander-state`, nicht die übrige Architektur. |
| 2 | **SSH-Bibliothek** | Offen. Kriterien: Tauglichkeit fürs Native Image, Agent und Schlüsselformate, `known_hosts`. |
| 3 | **Archiv-Backends** | Offen: reine JVM-Bibliothek, `libarchive` in der nativen Bibliothek oder beides als Backends mit Priorität. Formatabdeckung (RAR, 7z, ISO) vorher prüfen. |
| 4 | **Rich-Text und Hervorhebung** | `jfx.incubator.richtext` ist ein Incubator-Modul mit beweglicher API; seine Tauglichkeit im Native Image ist ungeprüft (Phase 0). Die Engine für Syntaxhervorhebung ist offen. |
| 5 | **Shell-Erweiterungen im eigenen Prozess** | Kontextmenü, Eigenschaften und Icon-Handler laden fremde DLLs und können den Prozess mitreißen. Start im eigenen Prozess; das Abfrage-Protokoll (§5.4) erlaubt später einen Hilfsprozess. |
| 6 | **Mehrere Instanzen** | Offen: Sperrdatei, und nur die erste Instanz schreibt die Sitzung? |
| 7 | **JavaFX-Versionen** | scala-jfx baut gegen OpenJFX 25, JCommander läuft mit 26. Erweiterungen, die 26er-API brauchen, gehören in die optionalen Module. Die Brücke baut ebenfalls gegen 25 und bindet `javafx-base` nur als `Provided` ein. |
| 8 | **Windows auf ARM, macOS auf Intel** | FFM im Native Image ist dort nicht als unterstützt dokumentiert: portabler Modus oder JVM-Auslieferung. |
| 9 | **Brücke: Adapter oder Typklassen** | Start mit den Adaptern der Brücke; was nur gelesen wird, nimmt scala-jfx über seine vorhandenen Quell-Typklassen an. Ob scala-jfx auch `tableView`, `foreach`, `dynamic` und die `bind…`-Funktionen auf Typklassen umstellt, entscheidet sich nach den ersten Ansichten. Die Instanzen für `ReadOnlyProperty` lägen dann in einer Klebeschicht: zunächst in `jcommander-ui`, mit einem zweiten Nutzer in einem kleinen eigenen Modul (§15.1). |
| 10 | **Fenster-Handle** | JavaFX hat keine öffentliche API für das native Fenster-Handle. Für Taskleiste und Besitzerfenster ist der Weg im Durchstich zu klären. |

---

## Anhang A: Befehlskatalog & Standard-Keymap

| Taste | Befehl | Braucht |
| --- | --- | --- |
| F1 | `app.settings` | – |
| F2 | `file.rename` | `HasSelection` |
| F3 / F4 | `file.view` / `file.edit` | `HasSelection` |
| F5 / Umschalt+F5 | `file.copy` / `file.copyAs` | `HasSelection`, Ziel: `TransferTarget` |
| F6 | `file.move` | `HasSelection`, Ziel: `TransferTarget` |
| F7 / Umschalt+F4 | `file.makeDirectory` / `file.newFile` | `HasLocation` |
| F8 / Umschalt+F8 | `file.trash` / `file.delete` | `HasSelection` |
| F9 / Strg+Gravis | `terminal.open` / `terminal.focus` | `HasLocation` |
| F10 | `app.quit` | – |
| F11 | `remote.connect` | – |
| Alt+F1 / Alt+F2 | `panel.roots` (links / rechts) | `Navigable` |
| Strg+F3 … F6 | `sort.name` / `sort.extension` / `sort.date` / `sort.size` | `Sortable` |
| Alt+F7, Strg+Umschalt+F | `search.open` | `HasLocation` |
| Strg+D | `favorites.show` | `Navigable` |
| Alt+Eingabe | `file.properties` | `HasSelection` |
| Eingabe | `entry.open` | `HasSelection` |
| Rücktaste, ← | `nav.parent` | `Navigable` |
| Strg+\\ | `nav.root` | `Navigable` |
| Strg+R | `view.refresh` | `Refreshable` |
| Strg+. | `view.toggleHidden` | – |
| Tab | `panel.switch` | – |
| Strg+U | `panel.swap` | – |
| Strg+T / Strg+W / Strg+Tab | `tab.new` / `tab.close` / `tab.next` | – |
| Einfg / Leertaste | `mark.toggle` / `mark.toggleAndMeasure` | `Markable` |
| `*` / Strg+A | `mark.invert` / `mark.all` | `Markable` |
| Strg+C / Strg+X / Strg+V | `clipboard.copy` / `clipboard.cut` / `clipboard.paste` | `HasSelection` / `TransferTarget` |

Neu gegenüber der Vorlage (Tasten sind Vorschläge):

| Taste | Befehl |
| --- | --- |
| Strg+Q | `view.quickView` – Schnellansicht im Zielpanel ein und aus |
| Strg+L | `view.info` – Info im Zielpanel ein und aus |
| Strg+F8 | `view.tree` – Baum im aktiven Panel ein und aus |
| – | `layout.splitHorizontal`, `layout.splitVertical`, `panel.close`, `window.new`, `tab.detach`, `jobs.show` |

---

## Quellen

- GraalVM 25, Foreign Function and Memory API im Native Image: <https://docs.oracle.com/en/graalvm/jdk/25/docs/reference-manual/native-image/native-code-interoperability/ffm-api>
- JavaFX 26, Release Notes: <https://docs.oracle.com/en/java/java-components/javafx/26/release-notes/>
- JDK-8301121, RichTextArea als Incubator-Modul: <https://bugs.openjdk.org/browse/JDK-8301121>
