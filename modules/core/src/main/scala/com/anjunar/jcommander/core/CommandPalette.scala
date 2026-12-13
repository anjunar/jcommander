package com.anjunar.jcommander.core

import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.reflection.annotation.reflect

/** UI port of the command palette: it lists the commands that can run now and runs the chosen one. */
@reflect
trait CommandPaletteDialog:
  def open(): Unit

  /** The palette with only the commands whose ID starts with `prefix` (`tool:` for the own tools). */
  def openWith(prefix: String): Unit

@Singleton
class CommandPaletteCommands(dialog: CommandPaletteDialog) extends CommandSet:

  /** Finds any command by a few letters of its name (Ctrl+Shift+P). */
  @Command("app.commandPalette")
  def commandPalette(workspace: Workspace): Unit =
    dialog.open()
