package com.anjunar.jcommander.ui

import java.util.Locale
import javafx.scene.control.{ButtonBar, Dialog}
import scala.jdk.CollectionConverters.*

import com.anjunar.jcommander.spi.Os

/** Conventions of the desktop the program runs on, as far as JavaFX leaves them to the program. */
private[ui] object DesktopConventions:
  /** KDE's order (Plasma HIG): help at the start, then the other buttons, the affirmative action
    * before Apply and Cancel at the end. JavaFX knows a single order for all of Linux, GNOME's, with
    * Cancel before OK.
    */
  val KdeButtonOrder = "L_HE+U+FBXI_YNOAC_R"

  /** Whether the session is a KDE Plasma session (`XDG_CURRENT_DESKTOP` names KDE, or the older
    * `KDE_FULL_SESSION` is set).
    */
  def kde(currentDesktop: Option[String], fullSession: Option[String]): Boolean =
    currentDesktop.exists(_.split(':').exists(_.trim.toUpperCase(Locale.ROOT) == "KDE")) ||
      fullSession.exists(_.trim.equalsIgnoreCase("true"))

  /** The button order dialogs follow, or `None` for JavaFX's own choice (Windows, macOS, GNOME and
    * the other GTK desktops).
    */
  def buttonOrder(os: Os, currentDesktop: Option[String], fullSession: Option[String]): Option[String] =
    Option.when(os != Os.Windows && os != Os.MacOs && kde(currentDesktop, fullSession))(KdeButtonOrder)

  lazy val currentButtonOrder: Option[String] =
    buttonOrder(Os.current, sys.env.get("XDG_CURRENT_DESKTOP"), sys.env.get("KDE_FULL_SESSION"))

  /** Puts the dialog's buttons into the desktop's order; every button bar of the pane counts, also one
    * that a pane wraps into its own footer.
    */
  def applyButtonOrder(dialog: Dialog[?], order: Option[String] = currentButtonOrder): Unit =
    order.foreach { value =>
      dialog.getDialogPane.lookupAll(".button-bar").asScala.foreach {
        case bar: ButtonBar => bar.setButtonOrder(value)
        case _              => ()
      }
    }
