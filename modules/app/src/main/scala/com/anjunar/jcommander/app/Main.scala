package com.anjunar.jcommander.app

import scala.util.Using

import com.anjunar.jcommander.core.{CommandRegistry, JobManager, Keymap, MountManager, Tasks, Workspace}
import com.anjunar.jcommander.spi.Interaction
import com.anjunar.jcommander.state.{StartupConfig, StateStore}
import com.anjunar.jcommander.ui.{CommanderServices, CommanderWindow, ViewRenderers}
import com.anjunar.scala.jfx.core.component.FxRuntime
import com.anjunar.scala.jfx.core.stage.WindowHeaderBar
import com.anjunar.scalaee.cdi.se.SeContainerInitializer

object Main:
  def main(args: Array[String]): Unit =
    enableWindowHeader()
    val startup = StartupConfig.parseArgs(args.toVector)
    StartupConfig.install(startup)
    val config = StartupConfig.readConfig(startup.configPath)
    Using.resource(SeContainerInitializer().initialize()) { container =>
      val store = container.select[StateStore].get
      val jobs = container.select[JobManager].get
      try
        FxRuntime.launch("JCommander", stageStyle = WindowHeaderBar.stageStyle) {
          store.initializeFrom(config)
          val workspace = container.select[Workspace].get
          workspace.ensureInitialized(startup.initialLocations)
          val services = CommanderServices(
            workspace,
            store,
            container.select[CommandRegistry].get,
            container.select[Keymap].get,
            container.select[ViewRenderers].get,
            jobs,
            container.select[Interaction].get
          )
          new CommanderWindow(workspace.windows(0), services)
        }
      finally
        try jobs.close()
        finally
          try container.select[Tasks].get.close()
          finally
            try container.select[MountManager].get.close()
            finally store.close()
    }

  /** The own window header replaces the native title bar through JavaFX's `HeaderBar` preview, which
    * must be enabled before JavaFX starts. An explicit `-Djavafx.enablePreview=false` keeps the
    * native title bar.
    */
  private def enableWindowHeader(): Unit =
    if System.getProperty("javafx.enablePreview") == null then
      System.setProperty("javafx.enablePreview", "true")
      System.setProperty("javafx.suppressPreviewWarning", "true")
