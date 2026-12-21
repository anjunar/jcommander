package com.anjunar.jcommander.app

import scala.util.Using

import com.anjunar.jcommander.core.{
  CommandRegistry,
  JobManager,
  Keymap,
  MountManager,
  PlatformIntegration,
  Tasks,
  Workspace
}
import com.anjunar.jcommander.document.EmberLanguages
import com.anjunar.jcommander.spi.{Interaction, Os}
import com.anjunar.jcommander.state.{StartupConfig, StateStore}
import com.anjunar.jcommander.ui.{CommanderServices, CommanderWindow, CommanderWindows, ViewRenderers}
import com.anjunar.scalaee.ui.javafx.component.FxRuntime
import com.anjunar.scalaee.ui.javafx.fx.FxEnvironment
import com.anjunar.jcommander.ui.i18n.Languages
import com.anjunar.scalaee.ui.javafx.stage.WindowHeaderBar
import com.anjunar.scalaee.cdi.se.SeContainerInitializer

object Main:
  def main(args: Array[String]): Unit =
    SmokeTest.folderOf(args) match
      case Some(folder) => System.exit(SmokeTest.run(folder))
      case None         => launch(args)

  private def launch(args: Array[String]): Unit =
    enableWindowHeader()
    val startup = StartupConfig.parseArgs(args.toVector)
    StartupConfig.install(startup)
    val config = StartupConfig.readConfig(startup.configPath)
    Using.resource(SeContainerInitializer().initialize()) { container =>
      val store = container.select[StateStore].get
      val jobs = container.select[JobManager].get
      var integration: AutoCloseable = () => ()
      try
        // The tree's language is the window's (Scala EE UI 9.1): one managed runtime in the root's environment.
        FxRuntime.launch(
          "JCommander",
          stageStyle = WindowHeaderBar.stageStyle,
          environment = FxEnvironment(i18n = Languages.createRuntime(None, EmberLanguages.catalog)),
          icons = applicationIcons
        ) {
          store.initializeFrom(config)
          val workspace = container.select[Workspace].get
          workspace.ensureInitialized(startup.initialLocations)
          integration = container.select[PlatformIntegration].get.install("JCommander")
          val services = CommanderServices(
            workspace,
            store,
            container.select[CommandRegistry].get,
            container.select[Keymap].get,
            container.select[ViewRenderers].get,
            jobs,
            container.select[Interaction].get,
            container.select[CommanderWindows].get
          )
          new CommanderWindow(workspace.windows(0), services)
        }
      finally
        try integration.close()
        finally
          try jobs.close()
          finally
            try container.select[Tasks].get.close()
            finally
              try container.select[MountManager].get.close()
              finally store.close()
    }

  /** The "JC" icon of every window in the sizes title bar, task bar and switcher ask for (packaging/icons). */
  private[app] val applicationIcons: Seq[String] =
    Seq(16, 24, 32, 48, 64, 128, 256).flatMap { size =>
      Option(getClass.getResource(s"icons/jcommander-$size.png")).map(_.toExternalForm)
    }

  /** The own window header replaces the native title bar through JavaFX's `HeaderBar` preview, which
    * must be enabled before JavaFX starts. An explicit `-Djavafx.enablePreview=false` keeps the
    * native title bar.
    *
    * Not on Linux and the BSDs: there the preview draws the whole frame itself, so the window
    * manager's decoration is gone, and with it the shadow, its button order, shading and the window
    * menu. The header then becomes an ordinary bar below the native title bar.
    * `-Djavafx.enablePreview=true` still opts in.
    */
  private def enableWindowHeader(): Unit =
    if Main.ownWindowFrame(System.getProperty("javafx.enablePreview"), Os.current) then
      System.setProperty("javafx.enablePreview", "true")
      System.setProperty("javafx.suppressPreviewWarning", "true")

  /** Whether JCommander turns on the preview for its own window frame: only where nobody decided,
    * and only on Windows and macOS, where the system still draws shadow and border around it.
    */
  private[app] def ownWindowFrame(explicit: String | Null, os: Os): Boolean =
    explicit == null && (os == Os.Windows || os == Os.MacOs)
