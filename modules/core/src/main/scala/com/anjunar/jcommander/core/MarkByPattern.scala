package com.anjunar.jcommander.core

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.Interaction
import com.anjunar.scalaee.cdi.inject.Singleton

/** Marking and unmarking by a pattern such as `*.jpg;*.png` (Num+ and Num−, see [[MarkPattern]]).
  * The patterns of the session are offered again, newest first.
  */
@Singleton
class MarkByPatternCommands(interaction: Interaction) extends CommandSet:

  private var recent = Vector.empty[String]

  @Command("mark.byPattern")
  def markByPattern(markable: Markable, workspace: Workspace): Unit =
    apply(markable, workspace, mark = true)

  @Command("mark.unmarkByPattern")
  def unmarkByPattern(markable: Markable, workspace: Workspace): Unit =
    apply(markable, workspace, mark = false)

  /** The patterns entered before, newest first. */
  def history: Vector[String] = recent

  private def apply(markable: Markable, workspace: Workspace, mark: Boolean): Unit =
    val title = Message.of(if mark then "mark.byPatternTitle" else "mark.unmarkByPatternTitle")
    interaction.askPattern(title, Message.of("mark.patternPrompt"), recent).map(_.trim).filter(_.nonEmpty).foreach { text =>
      recent = (text +: recent.filterNot(_ == text)).take(MarkByPatternCommands.HistoryLimit)
      MarkPattern.parse(text) match
        case Left(problem) => workspace.postNotice(problem)
        case Right(pattern) =>
          val count = markable.markWhere(item => pattern.matches(item.entry), mark)
          if count == 0 then workspace.postNotice(Message.of("mark.noMatch", "pattern" -> text))
    }

object MarkByPatternCommands:
  final val HistoryLimit = 20
