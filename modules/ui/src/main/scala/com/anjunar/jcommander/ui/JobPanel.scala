package com.anjunar.jcommander.ui

import com.anjunar.scalaee.ui.component.AbstractComponent
import com.anjunar.scalaee.ui.i18n.{I18nRuntime, RuntimeMessage, i18n}
import java.util.Locale
import javafx.beans.value.ObservableValue
import javafx.geometry.Pos
import javafx.scene.layout.Priority

import com.anjunar.jcommander.core.{JobManager, JobState, OperationJob, SearchJob}
import com.anjunar.jcommander.domain.{Message, OperationCount, OperationProgress, OperationRequest, TrashProgress}
import com.anjunar.jcommander.presentation.RowFormatting
import com.anjunar.scalaee.ui.javafx.fx.FxBridgeScope.given
import com.anjunar.jcommander.ui.i18n.{Languages, Texts}
import com.anjunar.scalaee.ui.javafx.control.Action
import com.anjunar.scalaee.ui.javafx.control.button.Button.button
import com.anjunar.scalaee.ui.javafx.control.container.ScrollPane.{fitToWidth, scrollPane}
import com.anjunar.scalaee.ui.javafx.control.input.ProgressBar.progressBar
import com.anjunar.scalaee.ui.javafx.control.input.ProgressIndicator.progress
import com.anjunar.scalaee.ui.javafx.control.text.Label.label
import com.anjunar.scalaee.ui.javafx.dsl.LayoutConstraintsDsl.{hgrow, vgrow}
import com.anjunar.scalaee.ui.javafx.dsl.LayoutDsl.alignment
import com.anjunar.scalaee.ui.javafx.dsl.NodeDsl.{focusTraversable, id, visibleAndManaged}
import com.anjunar.scalaee.ui.javafx.dsl.PseudoClassDsl.pseudoClass
import com.anjunar.scalaee.ui.javafx.dsl.RegionDsl.{maxHeight, maxWidth}
import com.anjunar.scalaee.ui.javafx.dsl.StyleClassDsl.addClass
import com.anjunar.scalaee.ui.i18n.I18n.named
import com.anjunar.scalaee.ui.javafx.layout.HBox
import com.anjunar.scalaee.ui.javafx.layout.HBox.hbox
import com.anjunar.scalaee.ui.javafx.layout.Region.region
import com.anjunar.scalaee.ui.javafx.layout.VBox.vbox
import com.anjunar.scalaee.ui.javafx.statement.Foreach.foreach
import com.anjunar.scalaee.property.computed
import com.anjunar.scalaee.property.javafx.*

/** Job strip between the panels and the command bar (§10, design artboard "Aufträge"). */
private object JobPanel:
  private val stateNames = Seq("running", "paused", "waiting", "failed", "done", "cancelled")

  private def stateClass(state: JobState): String = state match
    case JobState.Queued | JobState.Scanning | JobState.Running => "running"
    case JobState.Paused                                        => "paused"
    case JobState.Waiting                                       => "waiting"
    case JobState.Failed                                        => "failed"
    case JobState.Finished                                      => "done"
    case JobState.Cancelled                                     => "cancelled"

  /** The job bar below the panels, or (`inTab`) the whole list as a `jobs` tab (§7.2). */
  def render(manager: JobManager, inTab: Boolean = false)(using AbstractComponent, I18nRuntime): Unit =
    vbox {
      if inTab then
        addClass("jobs-tab")
        vgrow = Priority.ALWAYS
      else
        id = "jobs"
        visibleAndManaged = computed { manager.jobs().size > 0 }.asObservable
      val hasFinished = computed { manager.jobs().asSeq.exists(job => !job.state().active) }
      hbox {
        addClass("jobs-header")
        alignment = Pos.CENTER_LEFT
        label(i18n"Jobs") { addClass("jobs-title") }
        region {
          addClass("jobs-rule")
          hgrow = Priority.ALWAYS
        }
        actionButton(
          Action.enabled(i18n"Clear finished jobs", hasFinished.asObservableBoolean)(manager.dismissFinished()),
          hasFinished.asObservable
        )
      }
      val empty = computed { manager.jobs().size == 0 }
      if inTab then
        vbox {
          addClass("view-notice")
          vgrow = Priority.ALWAYS
          visibleAndManaged = empty.asObservable
          label(i18n"No jobs. Copying, moving, deleting and searches show up here while they run.") {}
        }
      scrollPane {
        addClass("jobs-scroll")
        fitToWidth = true
        if inTab then
          vgrow = Priority.ALWAYS
          visibleAndManaged = empty.asObservable.map[Boolean](!_)
        else maxHeight = 132.0
        vbox {
          addClass("job-list")
          foreach(manager.jobs.asObservableList) { job => (item: AbstractComponent) ?=>
            job match
              case operation: OperationJob => renderJob(manager, operation)
              case search: SearchJob       => renderSearch(manager, search)
              case _                       => ()
          }
        }
      }
    }

  private def renderJob(manager: JobManager, job: OperationJob)(using AbstractComponent, I18nRuntime): Unit =
    val language = summon[I18nRuntime]
    hbox {
      val state = job.state.asObservable
      rowStyle(state)

      vbox {
        addClass("job-text")
        label(Texts.command(job.request.commandId)) { addClass("job-title") }
        label(describe(job.request)) { addClass("job-detail") }
      }

      val meter = new RateMeter
      val snapshot = computed { (job.state(), job.progress()) }
      val metrics = computed {
        val (status, value) = snapshot()
        val locale          = Languages.javaLocale(language.locale())
        val base            = metricsText(job.request, status, job.counted(), value, locale)(_.text())
        val (done, total)   = measure(job.request, value)
        // How long the trash takes for its last step cannot be told.
        meter.remaining(done, total, status == JobState.Running && value.trash.isEmpty) match
          case Some(seconds) =>
            val time = Texts.duration(seconds).text()
            s"$base · ${i18n"$time left".text()}"
          case None => base
      }
      vbox {
        addClass("job-gauge")
        hgrow = Priority.ALWAYS
        progressBar() {
          addClass("job-meter")
          maxWidth = Double.MaxValue
          progress = computed { meterValue(job.request, job.state(), job.progress()) }.asObservable.map[Double](identity)
        }
        label(metrics) { addClass("job-metrics") }
      }

      val status = computed {
        job.error() match
          case Some(error) => Texts.of(error.toMessage).text()
          case None =>
            val (value, progress) = snapshot()
            val stateText         = Texts.jobState(value).text()
            if progress.skipped > 0 then
              val count = progress.skipped
              s"$stateText · ${i18n"skipped $count".text()}"
            else stateText
      }
      label(status) { addClass("job-state") }

      val pausable = computed { Set(JobState.Scanning, JobState.Running, JobState.Paused).contains(job.state()) }
      val cancellable = computed { job.state().active }
      val pauseText = computed((if job.state() == JobState.Paused then i18n"Resume" else i18n"Pause").text())
      // Fixed-width action area keeps the meters of all rows aligned.
      hbox {
        addClass("job-actions")
        alignment = Pos.CENTER_RIGHT
        actionButton(Action.enabled(pauseText, pausable.asObservableBoolean)(manager.togglePause(job)), pausable.asObservable)
        actionButton(Action.enabled(i18n"Cancel", cancellable.asObservableBoolean)(manager.cancel(job)), cancellable.asObservable)
      }
    }

  /** A search (§11): no known total, so the meter runs until it ends; hits and folders as metrics. */
  private def renderSearch(manager: JobManager, job: SearchJob)(using AbstractComponent, I18nRuntime): Unit =
    val language = summon[I18nRuntime]
    hbox {
      val state = job.state.asObservable
      rowStyle(state)

      vbox {
        addClass("job-text")
        label(Texts.command("search.open")) { addClass("job-title") }
        val pattern = job.request.pattern
        val target = job.request.root.displayString
        label(i18n"“$pattern” in $target") { addClass("job-detail") }
      }

      vbox {
        addClass("job-gauge")
        hgrow = Priority.ALWAYS
        progressBar() {
          addClass("job-meter")
          maxWidth = Double.MaxValue
          progress = state.map[Double](value => if value.active then -1.0 else 1.0)
        }
        val counts = computed { (job.hits().size, job.folders()) }
        val metrics = computed {
          val (hits, folders) = counts()
          i18n"$hits hits · $folders folders".text()
        }
        label(metrics) { addClass("job-metrics") }
      }

      val status = computed {
        job.error() match
          case Some(error) => Texts.of(error.toMessage).text()
          case None        => Texts.jobState(job.state()).text()
      }
      label(status) { addClass("job-state") }

      val cancellable = computed { job.state().active }
      hbox {
        addClass("job-actions")
        alignment = Pos.CENTER_RIGHT
        actionButton(Action.enabled(i18n"Cancel", cancellable.asObservableBoolean)(manager.cancel(job)), cancellable.asObservable)
      }
    }

  /** Style of a job row: `job-row`, and one of the state pseudo-classes (`:running`, `:failed`, ...). */
  private def rowStyle(state: ObservableValue[JobState])(using HBox): Unit =
    addClass("job-row")
    alignment = Pos.CENTER_LEFT
    stateNames.foreach(name => pseudoClass(name, state.map[Boolean](value => stateClass(value) == name)))

  private def actionButton(action: Action, shown: ObservableValue[Boolean])(using AbstractComponent): Unit =
    button(action) { control ?=>
      addClass("job-action")
      focusTraversable = false
      visibleAndManaged = shown
      ()
    }

  private def describe(request: OperationRequest): RuntimeMessage = request match
    case OperationRequest.Transfer(Vector(source), directory, _, asName) =>
      i18n"${named("name", asName.getOrElse(source.name))} to ${named("target", directory.displayString)}"
    case OperationRequest.Transfer(sources, directory, _, _) =>
      i18n"${named("count", sources.size)} entries to ${named("target", directory.displayString)}"
    case OperationRequest.Remove(sources, true)  => i18n"${named("count", sources.size)} entries to the trash"
    case OperationRequest.Remove(sources, false) => i18n"${named("count", sources.size)} entries, permanently"
    case OperationRequest.Rename(source, name) =>
      i18n"${named("name", source.name)} → ${named("target", name)}"
    case OperationRequest.Create(directory, name, _) =>
      i18n"$name in ${named("target", directory.displayString)}"
    case OperationRequest.Sync(copies, removals, _) =>
      i18n"Synchronize: ${named("copies", copies.size)} to copy, ${named("removals", removals.size)} to delete"
    case OperationRequest.Relocate(moves, _) => i18n"Rename ${named("count", moves.size)} entries"
    case OperationRequest.Restore(entries)  => i18n"${named("count", entries.size)} entries back from the trash"

  /** Done and total of what a job is measured by: bytes, but entries when it deletes (the size of a file hardly
    * matters there) or has no bytes.
    */
  private def measure(request: OperationRequest, value: OperationProgress): (Long, Long) =
    val deletes = request match
      case _: OperationRequest.Remove => true
      case _                          => false
    if value.totalBytes > 0L && !deletes then (value.bytesDone, value.totalBytes)
    else (value.itemsDone + value.skipped, value.totalItems)

  private def fraction(request: OperationRequest, value: OperationProgress): Double =
    // The bytes of skipped entries are unknown: then entries tell the share.
    val (done, total) =
      if value.skipped > 0L then (value.itemsDone + value.skipped, value.totalItems) else measure(request, value)
    if total > 0L then math.min(1.0, done.toDouble / total) else -1.0

  /** What the meter shows. Without totals it moves on its own (-1), but only while the job is at work: a job cancelled
    * or failed during its scan never gets totals, and its meter must stand still.
    */
  def meterValue(request: OperationRequest, state: JobState, value: OperationProgress): Double =
    val working = state == JobState.Scanning || state == JobState.Running
    val ratio   = fraction(request, value)
    // The last step of a trash has no progress of its own.
    if working && ratio >= 1.0 && value.trash.contains(TrashProgress.Moving) then -1.0
    else if ratio >= 0.0 then ratio
    else if working then -1.0
    else if state == JobState.Finished then 1.0
    else 0.0

  /** The line below the meter: what the scan has found so far, then percentage, entries and bytes done. */
  def metricsText(
      request: OperationRequest,
      state: JobState,
      counted: OperationCount,
      value: OperationProgress,
      locale: Locale
  )(resolve: RuntimeMessage => String): String =
    def bytes(value: Long) = RowFormatting.formatBytes(value, locale)
    if value.totalItems <= 0L then
      if state == JobState.Queued then ""
      else
        val key  = if state.active then "info.counting" else "info.contents"
        val text = resolve(Texts.of(Message.of(key, "files" -> counted.files, "folders" -> counted.folders)))
        if counted.bytes > 0L then s"$text · ${bytes(counted.bytes)}" else text
    else
      val ratio = fraction(request, value)
      // 100 % only when nothing is left.
      val percent = if ratio >= 1.0 then 100 else math.min(99, math.round(ratio * 100).toInt)
      val done    = value.itemsDone + value.skipped
      val total   = value.totalItems
      if value.trash.contains(TrashProgress.Moving) && state.active then return resolve(i18n"Moving to the trash …")
      if value.trash.isDefined then return resolve(i18n"$percent % · $done of $total entries checked")
      val text    = resolve(i18n"$percent % · $done of $total entries")
      if value.totalBytes > 0L then s"$text · ${bytes(value.bytesDone)} / ${bytes(value.totalBytes)}" else text

  /** Rate since the first running sample; the job model keeps no timestamps. */
  private final class RateMeter:
    private var start: Option[(Long, Long)] = None

    def remaining(done: Long, total: Long, running: Boolean): Option[Long] =
      if !running || total <= 0L then None
      else
        val now = System.nanoTime()
        start match
          case None =>
            start = Some(now -> done)
            None
          case Some((startedAt, doneAtStart)) =>
            val elapsed = (now - startedAt) / 1e9
            val moved = done - doneAtStart
            if elapsed < 1.0 || moved <= 0L then None
            else Some(math.ceil((total - done) / (moved / elapsed)).toLong)
