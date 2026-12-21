package com.anjunar.jcommander.ui

import javafx.scene.control.ButtonBar
import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.spi.Os

final class DesktopConventionsSpec extends AnyFunSuite:
  test("Plasma gets KDE's button order, GNOME, Windows and macOS keep JavaFX's"):
    assert(DesktopConventions.kde(Some("KDE"), None))
    assert(DesktopConventions.kde(Some("ubuntu:KDE"), None))
    assert(DesktopConventions.kde(None, Some("true")))
    assert(!DesktopConventions.kde(Some("GNOME"), None))
    assert(!DesktopConventions.kde(Some("ubuntu:GNOME"), Some("")))
    assert(DesktopConventions.buttonOrder(Os.Linux, Some("KDE"), None).contains(DesktopConventions.KdeButtonOrder))
    assert(DesktopConventions.buttonOrder(Os.Linux, Some("GNOME"), None).isEmpty)
    assert(DesktopConventions.buttonOrder(Os.Windows, Some("KDE"), None).isEmpty)
    assert(DesktopConventions.buttonOrder(Os.MacOs, None, Some("true")).isEmpty)

  test("KDE's order puts the affirmative action before Cancel, like JavaFX's Windows order"):
    val order = DesktopConventions.KdeButtonOrder
    assert(order.indexOf('O') < order.indexOf('C'))
    assert(order.indexOf('U') < order.indexOf('O'))
    assert(order.indexOf('H') < order.indexOf('U'))
    val linux = ButtonBar.BUTTON_ORDER_LINUX
    assert(linux.indexOf('C') < linux.indexOf('O'), "JavaFX's Linux order is GNOME's, Cancel first")

  test("menus leave out what the system does not offer, and separators that no longer separate"):
    val ids = Seq("a", "-", "b", "-", "c", "-", "d")
    assert(CommanderServices.offeredItems(ids, _ != "c") == Seq("a", "-", "b", "-", "d"))
    assert(CommanderServices.offeredItems(ids, id => id == "a") == Seq("a"))
    assert(CommanderServices.offeredItems(Seq("-", "x", "-"), _ => true) == Seq("x"))
