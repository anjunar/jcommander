package com.anjunar.jcommander.ui.bridge

import javafx.util.Subscription

import com.anjunar.scala.jfx.core.component.AbstractComponent
import com.anjunar.scala.jfx.core.fx.{FxThreadGuard, UiErrorHandler}
import com.anjunar.scalaee.property.javafx.FxScope

/** The 4-line glue layer connecting `scala-jfx` components to `scala-ee-property-javafx` (§15.1). */
object ComponentBridge:
  given componentScope(using c: AbstractComponent, errors: UiErrorHandler): FxScope with
    override def own(s: Subscription): Unit = c.addSubscription(s)
    override def checkThread(): Unit        = FxThreadGuard.requireFxThread("bridge")
    override def report(e: Throwable): Unit = errors.handle(e, "bridge")
