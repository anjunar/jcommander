package com.anjunar.jcommander.viewer

import com.anjunar.scalaee.ui.component.{AbstractComponent, AbstractCustomComponent}
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, i18n}
import com.anjunar.scalaee.ui.javafx.fx.ownFx
import java.util.Locale
import javafx.beans.property.SimpleStringProperty
import javafx.scene.layout.Priority
import scala.util.control.NonFatal

import com.anjunar.jcommander.core.{ContentService, ContentSource, Tasks}
import com.anjunar.jcommander.domain.{Cancel, CancelToken, Location, Message, VfsError, VfsException}
import com.anjunar.jcommander.state.StateStore
import com.anjunar.scalaee.ui.javafx.fx.FxBridgeScope.given
import com.anjunar.jcommander.ui.CommanderTheme
import com.anjunar.jcommander.ui.i18n.{Languages, Texts}
import com.anjunar.scalaee.ui.javafx.control.button.Segmented.{segment, segmented}
import com.anjunar.scalaee.ui.javafx.control.input.ProgressIndicator.progressIndicator
import com.anjunar.scalaee.ui.javafx.control.text.Label.label
import com.anjunar.scalaee.ui.dsl.DslLayer.render
import com.anjunar.scalaee.ui.javafx.dsl.LayoutConstraintsDsl.vgrow
import com.anjunar.scalaee.ui.javafx.dsl.StyleClassDsl.addClass
import com.anjunar.scalaee.ui.javafx.layout.StackPane.stackPane
import com.anjunar.scalaee.ui.javafx.layout.VBox.vbox
import com.anjunar.scalaee.ui.javafx.statement.DynamicComponentRenderer.dynamic
import com.anjunar.scalaee.cdi.inject.{Instance, Singleton}
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty, computed}
import com.anjunar.scalaee.property.javafx.*

/** Services of the viewer, editor and quick view, collected once. */
@Singleton
class ViewerEnvironment(
    val content: ContentService,
    val tasks: Tasks,
    val store: StateStore,
    modeBeans: Instance[ViewerMode]
):
  lazy val modes: Seq[ViewerMode] = modeBeans.iterator.toVector.sortBy(_.id)

  def limits: ViewerLimits =
    val viewer = store.state.settings.get.viewer.get
    ViewerLimits(
      parseBytes = math.max(1, viewer.parseLimitMb.get).toLong << 20,
      imageBytes = math.max(1, viewer.imageLimitMb.get).toLong << 20,
      editorBytes = math.max(1, viewer.editorLimitMb.get).toLong << 20
    )

  def localeCode: String = store.state.settings.get.general.get.locale.get

  def language: I18nRuntime = Languages.createRuntime(Some(localeCode))

  def context: ViewerContext =
    val theme = store.state.settings.get.general.get.theme
    val light = CommanderTheme.lightness(new SimpleStringProperty(theme.get)).getValue
    ViewerContext(tasks, limits, Languages.javaLocale(Languages.localeFor(localeCode)), theme, light)

/** Shows one content in its best mode and offers the other modes that accept it (§10). Used by the
  * viewer window and, without its own frame, by the quick view.
  *
  * @param attended whether opening may ask the user, for instance for the password of an archive
  */
final class ViewerPane(
    environment: ViewerEnvironment,
    val location: Location,
    focusContent: Boolean = false,
    attended: Boolean = true
) extends AbstractCustomComponent:
  private final case class Opened(source: ContentSource, probe: ContentProbe)

  private val modesOf   = Property(Seq.empty[ViewerMode])
  private val failureOf = Property(Option.empty[Message])
  private val busyOf    = Property(true)
  private val viewOf    = Property(Option.empty[(ViewerMode, ModeView)])
  private var opened    = Option.empty[Opened]
  private var task      = Option.empty[CancelToken]

  /** The selected mode; writing it switches the view. */
  val mode: Property[Option[ViewerMode]] = Property(None)
  val modes: ReadOnlyProperty[Seq[ViewerMode]]      = modesOf
  val busy: ReadOnlyProperty[Boolean]               = busyOf
  val failure: ReadOnlyProperty[Option[Message]]    = failureOf
  val view: ReadOnlyProperty[Option[ModeView]]      = computed { viewOf().map(_._2) }
  val size: ReadOnlyProperty[Option[Long]]          = computed { viewOf().flatMap(_ => opened.map(_.source.size)) }

  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = ViewerLanguage.key.inject.getOrElse(environment.language)
    ViewerLanguage.key.provide(summon[I18nRuntime])
    load()
    val modeChanges = mode.onChange((_, next) => next.foreach(switchTo))
    this.ownFx(() => modeChanges.close())
    render(this) {
      vbox {
        addClass("viewer-pane")
        vgrow = Priority.ALWAYS
        val shown = computed { (busyOf(), failureOf(), viewOf()) }
        dynamic(shown.asObservable.map[AbstractComponent] {
          case (true, _, _)                => new ViewerNotice(None, spinner = true)
          case (_, Some(message), None)    => new ViewerNotice(Some(message), spinner = false)
          case (_, _, Some((_, modeView))) => new ModeHost(modeView, focusContent)
          case _                           => new ViewerNotice(None, spinner = false)
        })
      }
    }

  /** Segmented switch between the accepted modes, for a toolbar outside the pane. */
  def modeBar()(using AbstractComponent, I18nRuntime): Unit =
    dynamic(modes.asObservable.map[AbstractComponent](list => new ModeBar(list, mode)))

  private def load(): Unit =
    val limits  = environment.limits
    val context = environment.context
    val all     = environment.modes
    busyOf.set(true)
    task = Some(environment.tasks.run { cancel =>
      given Cancel = if attended then cancel else Cancel.unattended(cancel)
      val source = environment.content.open(location)
      try
        val probe  = ContentProbe(location.name, source.size, source.head(8192))
        val ranked = ViewerMode.ranked(all, probe, limits)
        // The best mode that can open the content wins; a parse error falls through to the next one.
        var firstError = Option.empty[Throwable]
        val chosen = ranked.iterator.map { candidate =>
          try Some(candidate -> candidate.open(source, probe, context))
          catch
            case error: VfsException if error.error == VfsError.Cancelled => throw error
            case NonFatal(error) =>
              if firstError.isEmpty then firstError = Some(error)
              None
        }.collectFirst { case Some(found) => found }
        (Opened(source, probe), ranked, chosen, firstError)
      catch
        case NonFatal(error) =>
          source.close()
          throw error
    } {
      case Right((open, ranked, chosen, firstError)) =>
        if isDisposed then
          chosen.foreach(_._2.close())
          open.source.close()
        else
          opened = Some(open)
          Property.batch {
            modesOf.set(ranked)
            viewOf.set(chosen)
            mode.set(chosen.map(_._1))
            failureOf.set(firstError.filter(_ => chosen.isEmpty).map(failure))
            busyOf.set(false)
          }
      case Left(error) =>
        if !isDisposed then
          Property.batch {
            failureOf.set(Some(error.toMessage))
            busyOf.set(false)
          }
    })

  private def switchTo(next: ViewerMode): Unit =
    if !viewOf.get.exists(_._1 eq next) then
      opened.foreach { open =>
        task.foreach(_.cancel())
        busyOf.set(true)
        val context = environment.context
        task = Some(environment.tasks.run { cancel =>
          given Cancel = cancel
          next.open(open.source, open.probe, context)
        } {
          case Right(modeView) =>
            if isDisposed then modeView.close()
            else
              val previous = viewOf.get
              Property.batch {
                viewOf.set(Some(next -> modeView))
                failureOf.set(None)
                busyOf.set(false)
              }
              previous.foreach(_._2.close())
          case Left(error) =>
            if !isDisposed then
              Property.batch {
                failureOf.set(Some(error.toMessage))
                busyOf.set(false)
              }
        })
      }

  private def failure(error: Throwable): Message = error match
    case vfs: VfsException => vfs.error.toMessage
    case other             => Message.of("error.io", "detail" -> Option(other.getMessage).getOrElse(other.getClass.getSimpleName))

  override protected def onDispose(): Unit =
    task.foreach(_.cancel())
    viewOf.get.foreach(_._2.close())
    opened.foreach(_.source.close())
    opened = None


/** Renders a prepared mode view; in the viewer window the content takes the keyboard. */
private final class ModeHost(modeView: ModeView, takeFocus: Boolean) extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = ViewerNotice.language(this)
    render(this) {
      vbox {
        addClass("mode-host")
        vgrow = Priority.ALWAYS
        modeView.render()
      }
    }
    if takeFocus then modeView.focus()

/** A spinner while loading, or the reason why nothing can be shown. */
private final class ViewerNotice(message: Option[Message], spinner: Boolean) extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = ViewerNotice.language(this)
    render(this) {
      stackPane {
        addClass("viewer-notice")
        vgrow = Priority.ALWAYS
        if spinner then progressIndicator() { addClass("viewer-spinner") }
        else message.foreach(text => label(Texts.of(text))())
      }
    }

private object ViewerNotice:
  /** The language of the enclosing pane, window or quick view. */
  def language(component: AbstractComponent): I18nRuntime =
    ViewerLanguage.key.inject(using component).getOrElse(Languages.createRuntime(None))

/** Hands the language down to the components below a viewer pane, window or editor. */
object ViewerLanguage:
  val key = com.anjunar.scalaee.ui.context.Context.create[I18nRuntime]("JCommander viewer language")

private final class ModeBar(list: Seq[ViewerMode], selected: Property[Option[ViewerMode]]) extends AbstractCustomComponent:
  override def compose(): Unit =
    given AbstractComponent = this
    given I18nRuntime = ViewerNotice.language(this)
    render(this) {
      if list.size > 1 then
        segmented(selected.asFxProperty) {
          addClass("viewer-modes")
          list.foreach(mode => segment(Option(mode), mode.title)())
        }
      else vbox(())
    }
