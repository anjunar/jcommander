package com.anjunar.jcommander.viewer

import com.anjunar.scalaee.ui.component.AbstractCustomComponent
import com.anjunar.scalaee.ui.javafx.stage.StageComponent

import com.anjunar.jcommander.domain.Location
import com.anjunar.scalaee.reflection.annotation.reflect

/** What F4 asks an editor to open: the file and how to leave.
  *
  * @param onClosed
  *   called once the window is gone
  * @param openAsText
  *   opens the same file in the text editor; the calling window closes itself first
  */
final case class EditRequest(location: Location, onClosed: () => Unit, openAsText: () => Unit)

/** The content of an editor window. */
abstract class EditorComponent extends AbstractCustomComponent:
  def bringToFront(): Unit =
    if !isDisposed then StageComponent.toFront()(using this)

/** An editor for a kind of content (§10.1), found as a bean like a [[ViewerMode]]. The highest rank opens
  * the file; a file that no editor accepts opens in the text editor.
  */
@reflect
trait ContentEditor:
  def id: String
  def accepts(probe: ContentProbe, limits: ViewerLimits): Option[Int]
  def open(request: EditRequest): EditorComponent

object ContentEditor:
  /** The editor for the probe, if one accepts it. */
  def choose(editors: Seq[ContentEditor], probe: ContentProbe, limits: ViewerLimits): Option[ContentEditor] =
    editors.flatMap(editor => editor.accepts(probe, limits).map(editor -> _))
      .sortBy((editor, rank) => (-rank, editor.id)).headOption.map(_._1)
