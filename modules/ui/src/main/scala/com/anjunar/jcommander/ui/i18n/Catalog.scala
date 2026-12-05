package com.anjunar.jcommander.ui.i18n

import java.util.Locale
import javafx.beans.value.ObservableValue

import com.anjunar.jcommander.domain.Message
import com.anjunar.scala.jfx.core.i18n.*

/** Bilingual (English & German) UI message catalog (§12.5).
  * Every `@Command` ID has a matching `"command.<id>"` entry in both languages.
  */
object Catalog:

  final case class BilingualEntry(keyId: String, en: String, de: String, placeholders: Seq[String] = Nil)

  val entries: Vector[BilingualEntry] = Vector(
    // --- Menus ---
    BilingualEntry("menu.file", "File", "Datei"),
    BilingualEntry("menu.mark", "Mark", "Markieren"),
    BilingualEntry("menu.navigate", "Navigate", "Navigation"),
    BilingualEntry("menu.view", "View", "Ansicht"),

    // --- Commands (1:1 with @Command IDs) ---
    BilingualEntry("command.app.settings", "Settings", "Einstellungen"),
    BilingualEntry("command.app.quit", "Quit", "Beenden"),
    BilingualEntry("command.entry.open", "Open", "Öffnen"),
    BilingualEntry("command.entry.enterFolder", "Enter folder", "Ordner betreten"),
    BilingualEntry("command.nav.parent", "Parent folder", "Übergeordneter Ordner"),
    BilingualEntry("command.nav.root", "Root folder", "Wurzelverzeichnis"),
    BilingualEntry("command.panel.roots.left", "Choose left root", "Linkes Laufwerk wählen"),
    BilingualEntry("command.panel.roots.right", "Choose right root", "Rechtes Laufwerk wählen"),
    BilingualEntry("command.panel.roots.active", "Choose root", "Laufwerk wählen"),
    BilingualEntry("command.panel.switch", "Switch panel", "Panel wechseln"),
    BilingualEntry("command.panel.swap", "Swap panels", "Panels tauschen"),
    BilingualEntry("command.panel.close", "Close panel", "Panel schließen"),
    BilingualEntry("command.layout.splitHorizontal", "Split horizontally", "Horizontal teilen"),
    BilingualEntry("command.layout.splitVertical", "Split vertically", "Vertikal teilen"),
    BilingualEntry("command.tab.new", "New tab", "Neuer Tab"),
    BilingualEntry("command.tab.close", "Close tab", "Tab schließen"),
    BilingualEntry("command.tab.next", "Next tab", "Nächster Tab"),
    BilingualEntry("command.tab.prev", "Previous tab", "Vorheriger Tab"),
    BilingualEntry("command.view.refresh", "Refresh", "Aktualisieren"),
    BilingualEntry("command.view.toggleHidden", "Show hidden files", "Versteckte Dateien anzeigen"),
    BilingualEntry("command.sort.name", "Sort by name", "Nach Name sortieren"),
    BilingualEntry("command.sort.extension", "Sort by type", "Nach Typ sortieren"),
    BilingualEntry("command.sort.date", "Sort by date", "Nach Datum sortieren"),
    BilingualEntry("command.sort.size", "Sort by size", "Nach Größe sortieren"),
    BilingualEntry("command.mark.toggle", "Toggle mark", "Markierung umschalten"),
    BilingualEntry("command.mark.toggleAndMeasure", "Mark entry", "Eintrag markieren"),
    BilingualEntry("command.mark.invert", "Invert marks", "Markierung umkehren"),
    BilingualEntry("command.mark.all", "Mark all", "Alle markieren"),
    BilingualEntry("command.favorites.show", "Favorites", "Favoriten"),
    BilingualEntry("command.favorites.toggle", "Add or remove favorite", "Favorit hinzufügen oder entfernen"),
    BilingualEntry("command.terminal.open", "Terminal", "Terminal"),
    BilingualEntry("command.terminal.focus", "Focus terminal", "Terminal fokussieren"),
    BilingualEntry("command.file.properties", "Properties", "Eigenschaften"),
    BilingualEntry("command.file.rename", "Rename", "Umbenennen"),
    BilingualEntry("command.file.view", "View", "Ansehen"),
    BilingualEntry("command.file.edit", "Edit", "Bearbeiten"),
    BilingualEntry("command.file.copy", "Copy", "Kopieren"),
    BilingualEntry("command.file.copyAs", "Copy as…", "Kopieren als …"),
    BilingualEntry("command.file.move", "Move", "Verschieben"),
    BilingualEntry("command.file.makeDirectory", "New folder", "Neuer Ordner"),
    BilingualEntry("command.file.newFile", "New file", "Neue Datei"),
    BilingualEntry("command.file.trash", "Delete", "Löschen"),
    BilingualEntry("command.file.delete", "Delete permanently", "Endgültig löschen"),
    BilingualEntry("command.remote.connect", "Connect remote", "Server verbinden"),
    BilingualEntry("command.search.open", "Find files", "Dateien suchen"),
    BilingualEntry("command.clipboard.copy", "Copy to clipboard", "In Zwischenablage kopieren"),
    BilingualEntry("command.clipboard.cut", "Cut to clipboard", "In Zwischenablage ausschneiden"),
    BilingualEntry("command.clipboard.paste", "Paste files", "Dateien einfügen"),
    BilingualEntry("clipboard.unavailable", "Could not write these files to the system clipboard.", "Diese Dateien konnten nicht in die Systemzwischenablage geschrieben werden."),

    // --- Short titles for the command bar (fall back to "command.<id>") ---
    BilingualEntry("bar.panel.roots.left", "Left", "Links"),
    BilingualEntry("bar.panel.roots.right", "Right", "Rechts"),
    BilingualEntry("bar.search.open", "Find", "Suchen"),
    BilingualEntry("bar.file.delete", "Erase", "Endgültig"),
    BilingualEntry("bar.sort.name", "By name", "Nach Name"),
    BilingualEntry("bar.sort.extension", "By type", "Nach Typ"),
    BilingualEntry("bar.sort.date", "By date", "Nach Datum"),
    BilingualEntry("bar.sort.size", "By size", "Nach Größe"),
    BilingualEntry("keys.shift", "Shift", "Umschalt"),
    BilingualEntry("keys.alt", "Alt", "Alt"),
    BilingualEntry("keys.ctrl", "Ctrl", "Strg"),

    // --- Panel & Table ---
    BilingualEntry("panel.drives", "Drives", "Laufwerke"),
    BilingualEntry("panel.home", "Home", "Persönlicher Ordner"),
    BilingualEntry("panel.location", "Location", "Pfad"),
    BilingualEntry("panel.filterPrompt", "Filter…", "Filter …"),
    BilingualEntry("panel.empty", "No entries", "Keine Einträge"),
    BilingualEntry("panel.loading", "Loading…", "Lade …"),
    BilingualEntry("panel.loadingCount", "Loading… {count} entries so far", "Lade … {count} Einträge bisher", Seq("count")),
    BilingualEntry("panel.target", "Target", "Ziel"),
    BilingualEntry(
      "panel.entryCount",
      "Entries: {count} · marked: {marked}",
      "Einträge: {count} · markiert: {marked}",
      Seq("count", "marked")
    ),
    BilingualEntry(
      "panel.entryCountSize",
      "Entries: {count} · marked: {marked} · {size}",
      "Einträge: {count} · markiert: {marked} · {size}",
      Seq("count", "marked", "size")
    ),
    BilingualEntry("column.name", "Name", "Name"),
    BilingualEntry("column.extension", "Type", "Typ"),
    BilingualEntry("column.date", "Modified", "Geändert"),
    BilingualEntry("column.size", "Size", "Größe"),
    BilingualEntry("column.attributes", "Attributes", "Attribute"),

    // --- Dialogs & Settings ---
    BilingualEntry("dialog.ok", "OK", "OK"),
    BilingualEntry("dialog.cancel", "Cancel", "Abbrechen"),
    BilingualEntry("dialog.choose", "Choose", "Auswählen"),
    BilingualEntry("dialog.error.title", "Error", "Fehler"),
    BilingualEntry("dialog.roots.title", "Choose a drive or root", "Laufwerk oder Wurzel auswählen"),
    BilingualEntry("dialog.roots.capacity", "{free} free of {total}", "{free} frei von {total}", Seq("free", "total")),
    BilingualEntry("dialog.roots.drives", "Drives", "Laufwerke"),
    BilingualEntry("volume.Home", "Home folder", "Persönlicher Ordner"),
    BilingualEntry("volume.Fixed", "Local disk", "Lokaler Datenträger"),
    BilingualEntry("volume.Removable", "Removable disk", "Wechseldatenträger"),
    BilingualEntry("volume.Network", "Network drive", "Netzlaufwerk"),
    BilingualEntry("volume.Optical", "Optical drive", "Optisches Laufwerk"),
    BilingualEntry("volume.Other", "Drive", "Laufwerk"),
    BilingualEntry("dialog.favorites.empty", "No favorites saved yet", "Noch keine Favoriten gespeichert"),
    BilingualEntry("dialog.settings.language", "Language", "Sprache"),
    BilingualEntry("dialog.settings.theme", "Theme", "Erscheinungsbild"),
    BilingualEntry("dialog.settings.theme.system", "System", "System"),
    BilingualEntry("dialog.settings.theme.dark", "Dark", "Dunkel"),
    BilingualEntry("dialog.settings.theme.light", "Light", "Hell"),
    BilingualEntry("dialog.settings.showHidden", "Show hidden and system files", "Versteckte und Systemdateien anzeigen"),
    BilingualEntry("dialog.settings.foldersFirst", "Sort folders before files", "Ordner vor Dateien einsortieren"),
    BilingualEntry("dialog.settings.restoreSession", "Restore session on startup", "Sitzung beim Start wiederherstellen"),
    BilingualEntry("dialog.apply", "Apply", "Anwenden"),
    BilingualEntry("dialog.abortJob", "Cancel job", "Auftrag abbrechen"),
    BilingualEntry("dialog.destination.from", "From", "Von"),
    BilingualEntry("dialog.destination.to", "To", "Nach"),
    BilingualEntry("dialog.destination.count", "{count} entries", "{count} Einträge", Seq("count")),
    BilingualEntry("dialog.destination.more", "+ {count} more", "+ {count} weitere", Seq("count")),
    BilingualEntry("dialog.destination.route", "Route: {from} → {to}", "Weg: {from} → {to}", Seq("from", "to")),
    BilingualEntry("dialog.destination.invalid", "This is not a valid folder path", "Das ist kein gültiger Ordnerpfad"),
    BilingualEntry("route.local", "local", "lokal"),
    BilingualEntry("route.archive", "archive", "Archiv"),
    BilingualEntry("dialog.conflict.source", "Source", "Quelle"),
    BilingualEntry("dialog.conflict.target", "Destination", "Ziel"),
    BilingualEntry("dialog.conflict.newer", "newer", "neuer"),
    BilingualEntry("dialog.conflict.folder", "Folder", "Ordner"),
    BilingualEntry("dialog.failure.where", "Location", "Ort"),
    BilingualEntry("dialog.favorites.hint", "Double-click or Enter opens the favorite", "Doppelklick oder Eingabe öffnet den Favoriten"),
    BilingualEntry("dialog.roots.hint", "Double-click or Enter switches the panel", "Doppelklick oder Eingabe wechselt das Panel"),
    BilingualEntry("dialog.settings.general", "General", "Allgemein"),
    BilingualEntry("dialog.settings.panels", "Panels", "Panels"),
    BilingualEntry("dialog.settings.platform", "Platform", "Plattform"),
    BilingualEntry("dialog.settings.mode", "Platform mode", "Plattformmodus"),
    BilingualEntry("dialog.settings.mode.auto", "Automatic: native where available", "Automatisch: nativ, wo verfügbar"),
    BilingualEntry("dialog.settings.mode.portable", "Portable: Java implementations only", "Portabel: nur Java-Implementierungen"),
    BilingualEntry("dialog.settings.mode.strict", "Strict: native backends required", "Streng: native Backends erforderlich"),
    BilingualEntry("dialog.settings.modeHint", "Set in config.json, takes effect after a restart.", "Wird in config.json festgelegt und wirkt nach einem Neustart."),
    BilingualEntry("dialog.settings.config", "Configuration file", "Konfigurationsdatei"),
    BilingualEntry("operation.destination", "Destination folder for {count} entries", "Zielordner für {count} Einträge", Seq("count")),
    BilingualEntry("operation.name", "Name", "Name"),
    BilingualEntry("operation.confirmTrash", "Move {count} entries to the trash?", "{count} Einträge in den Papierkorb verschieben?", Seq("count")),
    BilingualEntry("operation.confirmDelete", "Permanently delete {count} entries?", "{count} Einträge endgültig löschen?", Seq("count")),
    BilingualEntry("operation.conflict", "Destination already exists", "Ziel existiert bereits"),
    BilingualEntry("operation.conflictDetail", "Source\n{source}\n\nDestination\n{target}", "Quelle\n{source}\n\nZiel\n{target}", Seq("source", "target")),
    BilingualEntry("operation.failure", "File operation failed", "Dateioperation fehlgeschlagen"),
    BilingualEntry("operation.action", "Action", "Aktion"),
    BilingualEntry("operation.action.Replace", "Replace", "Überschreiben"),
    BilingualEntry("operation.action.ReplaceOlder", "Replace if newer", "Überschreiben, wenn neuer"),
    BilingualEntry("operation.action.Merge", "Merge folders", "Ordner zusammenführen"),
    BilingualEntry("operation.action.Rename", "Use a different name", "Anderen Namen verwenden"),
    BilingualEntry("operation.action.Skip", "Skip", "Überspringen"),
    BilingualEntry("operation.action.Retry", "Retry", "Wiederholen"),
    BilingualEntry("operation.scope", "Apply to", "Anwenden auf"),
    BilingualEntry("operation.scope.Entry", "This entry", "Diesen Eintrag"),
    BilingualEntry("operation.scope.Similar", "Similar cases", "Gleichartige Fälle"),
    BilingualEntry("operation.scope.All", "All applicable cases", "Alle passenden Fälle"),
    BilingualEntry("jobs.title", "Jobs", "Aufträge"),
    BilingualEntry("jobs.clear", "Clear finished jobs", "Abgeschlossene Aufträge entfernen"),
    BilingualEntry("jobs.pause", "Pause", "Pausieren"),
    BilingualEntry("jobs.resume", "Resume", "Fortsetzen"),
    BilingualEntry("jobs.cancel", "Cancel", "Abbrechen"),
    BilingualEntry("jobs.quit", "Cancel active jobs and quit?", "Laufende Aufträge abbrechen und beenden?"),
    BilingualEntry("jobs.progress", "{done} / {total} · skipped {skipped}", "{done} / {total} · übersprungen {skipped}", Seq("done", "total", "skipped")),
    BilingualEntry("jobs.metrics", "{done} / {total} · {percent} %", "{done} / {total} · {percent} %", Seq("done", "total", "percent")),
    BilingualEntry("jobs.remaining", "{time} left", "noch {time}", Seq("time")),
    BilingualEntry("jobs.skipped", "skipped {count}", "übersprungen {count}", Seq("count")),
    BilingualEntry("jobs.describe.transfer", "{count} entries to {target}", "{count} Einträge nach {target}", Seq("count", "target")),
    BilingualEntry("jobs.describe.transferOne", "{name} to {target}", "{name} nach {target}", Seq("name", "target")),
    BilingualEntry("jobs.describe.trash", "{count} entries to the trash", "{count} Einträge in den Papierkorb", Seq("count")),
    BilingualEntry("jobs.describe.delete", "{count} entries, permanently", "{count} Einträge, endgültig", Seq("count")),
    BilingualEntry("jobs.describe.rename", "{name} → {target}", "{name} → {target}", Seq("name", "target")),
    BilingualEntry("jobs.describe.create", "{name} in {target}", "{name} in {target}", Seq("name", "target")),
    BilingualEntry("jobs.state.Queued", "Queued", "Wartend"),
    BilingualEntry("jobs.state.Scanning", "Scanning", "Scanne"),
    BilingualEntry("jobs.state.Running", "Running", "Läuft"),
    BilingualEntry("jobs.state.Paused", "Paused", "Pausiert"),
    BilingualEntry("jobs.state.Waiting", "Waiting for a decision", "Warte auf Entscheidung"),
    BilingualEntry("jobs.state.Finished", "Finished", "Fertig"),
    BilingualEntry("jobs.state.Cancelled", "Cancelled", "Abgebrochen"),
    BilingualEntry("jobs.state.Failed", "Failed", "Fehlgeschlagen"),
    BilingualEntry(
      "dialog.properties.details",
      "{path}\n\nLast modified: {date}\nSize: {size}\nAttributes: {flags}",
      "{path}\n\nGeändert: {date}\nGröße: {size}\nAttribute: {flags}",
      Seq("path", "date", "size", "flags")
    ),

    // --- Notices & Errors ---
    BilingualEntry("status.empty", " ", " "),
    BilingualEntry("notice.favoriteAdded", "Favorite added", "Favorit hinzugefügt"),
    BilingualEntry("notice.favoriteRemoved", "Favorite removed", "Favorit entfernt"),
    BilingualEntry(
      "notice.unsupportedRemoteOpen",
      "Direct OS open requires a local file: {path}",
      "Direktes Öffnen erfordert eine lokale Datei: {path}",
      Seq("path")
    ),
    BilingualEntry(
      "state.corruptConfig",
      "Corrupt configuration moved aside to {path}; defaults loaded.",
      "Beschädigte Konfiguration nach {path} verschoben; Vorgaben geladen.",
      Seq("path")
    ),
    BilingualEntry("error.notFound", "Path not found: {path}", "Pfad nicht gefunden: {path}", Seq("path")),
    BilingualEntry("error.accessDenied", "Access denied: {path}", "Zugriff verweigert: {path}", Seq("path")),
    BilingualEntry("error.alreadyExists", "Already exists: {path}", "Existiert bereits: {path}", Seq("path")),
    BilingualEntry("error.notDirectory", "Not a folder: {path}", "Kein Ordner: {path}", Seq("path")),
    BilingualEntry("error.notEmpty", "Directory is not empty: {path}", "Ordner ist nicht leer: {path}", Seq("path")),
    BilingualEntry("error.noSpace", "Insufficient disk space: {path}", "Nicht genügend Speicherplatz: {path}", Seq("path")),
    BilingualEntry("error.inUse", "File is in use: {path}", "Datei wird verwendet: {path}", Seq("path")),
    BilingualEntry("error.invalidName", "Invalid name or path: {name}", "Ungültiger Name oder Pfad: {name}", Seq("name")),
    BilingualEntry("error.sameFile", "Source and target are identical: {path}", "Quelle und Ziel sind identisch: {path}", Seq("path")),
    BilingualEntry("error.withinSource", "Cannot place a folder inside itself: {path}", "Ordner kann nicht in sich selbst liegen: {path}", Seq("path")),
    BilingualEntry("error.connectionLost", "Connection lost: {detail}", "Verbindung verloren: {detail}", Seq("detail")),
    BilingualEntry("error.authFailed", "Authentication failed: {detail}", "Anmeldung fehlgeschlagen: {detail}", Seq("detail")),
    BilingualEntry("error.unsupported", "Operation not supported: {operation}", "Nicht unterstützt: {operation}", Seq("operation")),
    BilingualEntry("error.openFailed", "Could not open: {path}", "Konnte nicht geöffnet werden: {path}", Seq("path")),
    BilingualEntry("error.cancelled", "Operation cancelled", "Vorgang abgebrochen"),
    BilingualEntry("error.io", "I/O error: {detail}", "E/A-Fehler: {detail}", Seq("detail"))
  )

  val keysEn: Set[String] = entries.iterator.filter(_.en.nonEmpty).map(_.keyId).toSet
  val keysDe: Set[String] = entries.iterator.filter(_.de.nonEmpty).map(_.keyId).toSet

  private val messageKeysById: Map[String, MessageKey] = entries.map { e =>
    e.keyId -> MessageKey(
      e.en,
      Some(MessageContext(e.keyId)),
      MessageFingerprint(e.keyId),
      e.placeholders.toVector,
      None
    )
  }.toMap

  private val catalog: MessageCatalog = MessageCatalog(
    entries.map { e =>
      val mk = messageKeysById(e.keyId)
      I18n.entry(mk).translations(I18nLocale.En -> e.en, I18nLocale.De -> e.de)
    }*
  )

  private val config: I18nConfig =
    I18nConfig(new I18nResolver(catalog), Seq(I18nLocale.En, I18nLocale.De))

  def createRuntime(savedLocaleCode: Option[String]): I18nRuntime =
    val resolved = savedLocaleCode
      .map(_.toLowerCase(Locale.ROOT))
      .flatMap(config.localesByCode.get)
      .orElse(config.localesByCode.get(Locale.getDefault.getLanguage.toLowerCase(Locale.ROOT)))
      .getOrElse(config.defaultLocale)
    I18nRuntime.managed(config, resolved)

  def localeForCode(code: String): I18nLocale =
    if code != null && code.equalsIgnoreCase("de") then I18nLocale.De else I18nLocale.En

  def toRuntimeMessage(keyId: String, args: Seq[(String, Any)] = Nil): RuntimeMessage =
    val mk = messageKeysById.getOrElse(
      keyId,
      I18n.literal(keyId).key.copy(placeholders = args.map(_._1).toVector)
    )
    RuntimeMessage(
      mk.copy(placeholders = if args.nonEmpty then args.map(_._1).toVector else mk.placeholders),
      args.map((n, v) => MessageArg(n, v)).toVector
    )

  def toRuntimeMessage(msg: Message): RuntimeMessage =
    toRuntimeMessage(msg.key, msg.args)

  def has(keyId: String): Boolean = messageKeysById.contains(keyId)

  def text(keyId: String, args: (String, Any)*)(using rt: I18nRuntime): ObservableValue[String] =
    rt.text(toRuntimeMessage(keyId, args))

  /** Short command title for the command bar: `bar.<id>` where one exists, else `command.<id>`. */
  def barText(commandId: String)(using I18nRuntime): ObservableValue[String] =
    text(if has(s"bar.$commandId") then s"bar.$commandId" else s"command.$commandId")

  def textNow(keyId: String, args: (String, Any)*)(using rt: I18nRuntime): String =
    rt.resolveNow(toRuntimeMessage(keyId, args))

  def textNow(msg: Message)(using rt: I18nRuntime): String =
    rt.resolveNow(toRuntimeMessage(msg))
