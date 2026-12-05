package com.anjunar.jcommander.ui

import java.util.Locale
import javafx.beans.value.ObservableValue
import javafx.css.PseudoClass
import javafx.geometry.Pos
import javafx.scene.layout.Priority

import com.anjunar.jcommander.core.{JobManager, JobState, OperationJob}
import com.anjunar.jcommander.domain.{OperationProgress, OperationRequest}
import com.anjunar.jcommander.presentation.RowFormatting
import com.anjunar.jcommander.ui.bridge.ComponentBridge.given
import com.anjunar.jcommander.ui.i18n.Catalog
import com.anjunar.scala.jfx.control.Action
import com.anjunar.scala.jfx.control.button.Button.button
import com.anjunar.scala.jfx.control.container.ScrollPane.scrollPane
import com.anjunar.scala.jfx.control.input.ProgressBar.progressBar
import com.anjunar.scala.jfx.control.text.Label.label
import com.anjunar.scala.jfx.core.component.AbstractComponent
import com.anjunar.scala.jfx.core.dsl.LayoutConstraintsDsl.hgrow_=
import com.anjunar.scala.jfx.core.i18n.I18nRuntime
import com.anjunar.scala.jfx.core.layout.HBox.hbox
import com.anjunar.scala.jfx.core.layout.Region.region
import com.anjunar.scala.jfx.core.layout.VBox.vbox
import com.anjunar.scala.jfx.core.statement.Foreach.foreach
import com.anjunar.scalaee.property.computed
import com.anjunar.scalaee.property.javafx.*

/** Job strip between the panels and the command bar (§10, design artboard "Aufträge"). */
private object JobPanel:
  private val statePseudo: Map[String, PseudoClass] =
    Seq("running", "paused", "waiting", "failed", "done", "cancelled").map(name => name -> PseudoClass.getPseudoClass(name)).toMap

  private def stateClass(state: JobState): String = state match
    case JobState.Queued | JobState.Scanning | JobState.Running => "running"
    case JobState.Paused                                        => "paused"
    case JobState.Waiting                                       => "waiting"
    case JobState.Failed                                        => "failed"
    case JobState.Finished                                      => "done"
    case JobState.Cancelled                                     => "cancelled"

  def render(manager: JobManager)(using AbstractComponent, I18nRuntime): Unit =
    vbox { panel ?=>
      val node = panel.node
      node.setId("jobs")
      val visible = computed { manager.jobs().size > 0 }
      panel.addSubscription(visible.asObservable.subscribe { shown =>
        node.setVisible(shown)
        node.setManaged(shown)
      })
      val hasFinished = computed { manager.jobs().asSeq.exists(job => !job.state().active) }
      hbox { header ?=>
        header.node.getStyleClass.add("jobs-header")
        header.node.setAlignment(Pos.CENTER_LEFT)
        label(Catalog.text("jobs.title")) { title ?=> title.node.getStyleClass.add("jobs-title") }
        region { rule ?=>
          rule.node.getStyleClass.add("jobs-rule")
          hgrow_=(Priority.ALWAYS)
        }
        button(Action.enabled(Catalog.text("jobs.clear"), hasFinished.asObservableBoolean)(manager.dismissFinished())) { clear ?=>
          clear.node.getStyleClass.add("job-action")
          clear.node.setFocusTraversable(false)
          clear.addSubscription(hasFinished.asObservable.subscribe { shown =>
            clear.node.setVisible(shown)
            clear.node.setManaged(shown)
          })
          ()
        }
      }
      scrollPane { scroll ?=>
        scroll.node.getStyleClass.add("jobs-scroll")
        scroll.node.setFitToWidth(true)
        scroll.node.setMaxHeight(132)
        vbox { items ?=>
          items.node.getStyleClass.add("job-list")
          foreach(manager.jobs.asObservableList) { job => (item: AbstractComponent) ?=> renderJob(manager, job) }
        }
      }
    }

  private def renderJob(manager: JobManager, job: OperationJob)(using AbstractComponent, I18nRuntime): Unit =
    val language = summon[I18nRuntime]
    hbox { row ?=>
      row.node.getStyleClass.add("job-row")
      row.node.setAlignment(Pos.CENTER_LEFT)
      val state = job.state.asObservable
      row.addSubscription(state.subscribe { value =>
        val active = stateClass(value)
        statePseudo.foreach((name, pseudo) => row.node.pseudoClassStateChanged(pseudo, name == active))
      })

      vbox { text ?=>
        text.node.getStyleClass.add("job-text")
        label(Catalog.text(s"command.${job.request.commandId}")) { title ?=> title.node.getStyleClass.add("job-title") }
        label(describe(job.request)) { detail ?=> detail.node.getStyleClass.add("job-detail") }
      }

      val meter = new RateMeter
      val snapshot = computed { (job.state(), job.progress()) }
      val metrics = snapshot.asObservable.flatMap { (status, value) =>
        language.locale.flatMap { code =>
          val locale = if code.code.equalsIgnoreCase("de") then Locale.GERMAN else Locale.ENGLISH
          val base = metricsText(value, locale)
          meter.remaining(value, status == JobState.Running) match
            case Some(seconds) => base.flatMap(head => Catalog.text("jobs.remaining", "time" -> formatDuration(seconds)).map(tail => s"$head · $tail"))
            case None          => base
        }
      }
      vbox { gauge ?=>
        gauge.node.getStyleClass.add("job-gauge")
        hgrow_=(Priority.ALWAYS)
        progressBar() { bar ?=>
          bar.node.getStyleClass.add("job-meter")
          bar.node.setMaxWidth(Double.MaxValue)
          val ratio = job.progress.asObservable.map[java.lang.Number](value => java.lang.Double.valueOf(fraction(value)))
          val progress = bar.node.progressProperty()
          progress.bind(ratio)
          bar.addSubscription(() => progress.unbind())
        }
        label(metrics) { line ?=> line.node.getStyleClass.add("job-metrics") }
      }

      val status = job.error.asObservable.flatMap {
        case Some(error) => language.text(Catalog.toRuntimeMessage(error.toMessage))
        case None =>
          snapshot.asObservable.flatMap { (value, progress) =>
            val stateText = Catalog.text(s"jobs.state.$value")
            if progress.skipped > 0 then
              stateText.flatMap(head => Catalog.text("jobs.skipped", "count" -> progress.skipped).map(tail => s"$head · $tail"))
            else stateText
          }
      }
      label(status) { line ?=> line.node.getStyleClass.add("job-state") }

      val pausable = computed { Set(JobState.Scanning, JobState.Running, JobState.Paused).contains(job.state()) }
      val cancellable = computed { job.state().active }
      val pauseText = state.flatMap { value =>
        Catalog.text(if value == JobState.Paused then "jobs.resume" else "jobs.pause")
      }
      // Fixed-width action area keeps the meters of all rows aligned.
      hbox { actions ?=>
        actions.node.getStyleClass.add("job-actions")
        actions.node.setAlignment(Pos.CENTER_RIGHT)
        actionButton(Action.enabled(pauseText, pausable.asObservableBoolean)(manager.togglePause(job)), pausable.asObservable)
        actionButton(Action.enabled(Catalog.text("jobs.cancel"), cancellable.asObservableBoolean)(manager.cancel(job)), cancellable.asObservable)
      }
    }

  private def actionButton(action: Action, shown: ObservableValue[Boolean])(using AbstractComponent): Unit =
    button(action) { control ?=>
      control.node.getStyleClass.add("job-action")
      control.node.setFocusTraversable(false)
      control.addSubscription(shown.subscribe { value =>
        control.node.setVisible(value)
        control.node.setManaged(value)
      })
      ()
    }

  private def describe(request: OperationRequest)(using I18nRuntime): ObservableValue[String] = request match
    case OperationRequest.Transfer(Vector(source), directory, _, asName) =>
      Catalog.text("jobs.describe.transferOne", "name" -> asName.getOrElse(source.name), "target" -> directory.displayString)
    case OperationRequest.Transfer(sources, directory, _, _) =>
      Catalog.text("jobs.describe.transfer", "count" -> sources.size, "target" -> directory.displayString)
    case OperationRequest.Remove(sources, true)  => Catalog.text("jobs.describe.trash", "count" -> sources.size)
    case OperationRequest.Remove(sources, false) => Catalog.text("jobs.describe.delete", "count" -> sources.size)
    case OperationRequest.Rename(source, name)   => Catalog.text("jobs.describe.rename", "name" -> source.name, "target" -> name)
    case OperationRequest.Create(directory, name, _) =>
      Catalog.text("jobs.describe.create", "name" -> name, "target" -> directory.displayString)

  private def fraction(value: OperationProgress): Double =
    if value.totalBytes > 0L && value.skipped == 0L then math.min(1.0, value.bytesDone.toDouble / value.totalBytes)
    else if value.totalItems > 0L then math.min(1.0, (value.itemsDone + value.skipped).toDouble / value.totalItems)
    else -1.0

  private def metricsText(value: OperationProgress, locale: Locale)(using I18nRuntime): ObservableValue[String] =
    val ratio = fraction(value)
    val percent = if ratio < 0 then 0 else math.round(ratio * 100).toInt
    if value.totalBytes > 0L then
      Catalog.text(
        "jobs.metrics",
        "done" -> RowFormatting.formatBytes(value.bytesDone, locale),
        "total" -> RowFormatting.formatBytes(value.totalBytes, locale),
        "percent" -> percent
      )
    else Catalog.text("jobs.metrics", "done" -> value.itemsDone, "total" -> value.totalItems, "percent" -> percent)

  private def formatDuration(seconds: Long): String =
    if seconds < 60 then s"$seconds s"
    else if seconds < 3600 then f"${seconds / 60}%d:${seconds % 60}%02d min"
    else f"${seconds / 3600}%d:${seconds % 3600 / 60}%02d h"

  /** Byte rate since the first running sample; the job model keeps no timestamps. */
  private final class RateMeter:
    private var start: Option[(Long, Long)] = None

    def remaining(value: OperationProgress, running: Boolean): Option[Long] =
      if !running || value.totalBytes <= 0L then None
      else
        val now = System.nanoTime()
        start match
          case None =>
            start = Some(now -> value.bytesDone)
            None
          case Some((startedAt, bytesAtStart)) =>
            val elapsed = (now - startedAt) / 1e9
            val moved = value.bytesDone - bytesAtStart
            if elapsed < 1.0 || moved <= 0L then None
            else Some(math.ceil((value.totalBytes - value.bytesDone) / (moved / elapsed)).toLong)
