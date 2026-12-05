package com.anjunar.jcommander.ui

import javafx.application.Platform

import com.anjunar.jcommander.spi.AppThread
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** Production `AppThread` dispatching onto the JavaFX Application Thread (§3, §12.3). */
@ApplicationScoped
class FxAppThread extends AppThread:
  override def isAppThread: Boolean = Platform.isFxApplicationThread
  override def execute(task: () => Unit): Unit =
    Platform.runLater(() => task())
