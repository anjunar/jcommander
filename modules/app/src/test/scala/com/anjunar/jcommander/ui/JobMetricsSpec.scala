package com.anjunar.jcommander.ui

import java.util.Locale

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.core.JobState
import com.anjunar.jcommander.domain.{Location, OperationCount, OperationProgress, OperationRequest, TrashProgress}
import com.anjunar.jcommander.ui.i18n.Languages
import com.anjunar.jcommander.ui.i18n.RuntimeTexts.resolveNow
import com.anjunar.scalaee.ui.i18n.I18nRuntime

final class JobMetricsSpec extends AnyFunSuite:
  private val folder = Location.fromLocalPath(java.nio.file.Path.of("folder").toAbsolutePath)
  private val copy   = OperationRequest.Transfer(Vector(folder / "a"), folder, move = false)
  private val delete = OperationRequest.Remove(Vector(folder / "a"), trash = false)

  private def text(
      request: OperationRequest,
      state: JobState,
      counted: OperationCount = OperationCount(),
      value: OperationProgress = OperationProgress(),
      language: String = "de"
  ): String =
    given I18nRuntime = Languages.createRuntime(Some(language))
    JobPanel.metricsText(request, state, counted, value, Locale.forLanguageTag(language))(_.resolveNow)

  test("the scan shows what it has found so far"):
    val counted = OperationCount(files = 240L, folders = 12L)
    assert(text(copy, JobState.Scanning, counted) == "bisher 240 Dateien in 12 Ordnern …")
    assert(text(delete, JobState.Paused, counted) == "bisher 240 Dateien in 12 Ordnern …")
    assert(text(copy, JobState.Cancelled, counted) == "240 Dateien in 12 Ordnern")
    assert(text(copy, JobState.Scanning, counted.copy(bytes = 2048L)).startsWith("bisher 240 Dateien in 12 Ordnern … · 2"))
    assert(text(copy, JobState.Queued) == "")

  test("a running job shows percentage, entries and bytes"):
    val value = OperationProgress(totalItems = 200L, totalBytes = 1000L, itemsDone = 20L, bytesDone = 500L)
    assert(text(copy, JobState.Running, value = value).startsWith("50 % · 20 von 200 Einträgen · "))
    // Deleting takes its time per entry, not per byte.
    assert(text(delete, JobState.Running, value = value).startsWith("10 % · 20 von 200 Einträgen · "))
    assert(text(copy, JobState.Running, value = value, language = "en").startsWith("50 % · 20 of 200 entries · "))

  test("the meter only moves on its own while a job without totals is at work"):
    val unknown = OperationProgress()
    assert(JobPanel.meterValue(delete, JobState.Scanning, unknown) < 0.0)
    Seq(JobState.Queued, JobState.Paused, JobState.Waiting, JobState.Cancelled, JobState.Failed).foreach { state =>
      assert(JobPanel.meterValue(delete, state, unknown) == 0.0, state)
    }
    val half = OperationProgress(totalItems = 4L, itemsDone = 2L)
    assert(JobPanel.meterValue(delete, JobState.Cancelled, half) == 0.5)

  test("the trash shows the entries it checks, then that it moves them"):
    val trash    = OperationRequest.Remove(Vector(folder / "a"), trash = true)
    val checking = OperationProgress(200L, 1000L, itemsDone = 50L, trash = Some(TrashProgress.Checking(50L)))
    assert(text(trash, JobState.Running, value = checking) == "25 % · 50 von 200 Einträgen geprüft")
    assert(JobPanel.meterValue(trash, JobState.Running, checking) == 0.25)
    val moving = checking.copy(itemsDone = 200L, trash = Some(TrashProgress.Moving))
    assert(text(trash, JobState.Running, value = moving) == "Wird in den Papierkorb verschoben …")
    assert(JobPanel.meterValue(trash, JobState.Running, moving) == -1.0)
    // With more to come, the meter keeps its place.
    assert(JobPanel.meterValue(trash, JobState.Running, moving.copy(itemsDone = 100L)) == 0.5)

  test("skipped entries count as done, and 100 % only shows when nothing is left"):
    val value = OperationProgress(totalItems = 1000L, itemsDone = 990L, skipped = 9L)
    assert(text(delete, JobState.Running, value = value) == "99 % · 999 von 1000 Einträgen")
    assert(text(delete, JobState.Finished, value = value.copy(itemsDone = 991L)) == "100 % · 1000 von 1000 Einträgen")
