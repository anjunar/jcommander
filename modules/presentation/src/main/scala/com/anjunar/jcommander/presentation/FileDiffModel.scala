package com.anjunar.jcommander.presentation

import com.anjunar.jcommander.core.{ContentService, ContentText, Tasks}
import com.anjunar.jcommander.domain.*
import com.anjunar.scalaee.property.{Property, ReadOnlyProperty, computed}

/** The two texts of a comparison, line by line. */
final case class DiffTexts(left: Vector[String], right: Vector[String])

/** Comparing two text files side by side (`file.compare`): loads both in the background, refuses
  * binary files and files above `limitBytes`, and compares again when the options change.
  */
final class FileDiffModel(
    val left: Location,
    val right: Location,
    content: ContentService,
    tasks: Tasks,
    limitBytes: Long
):
  val ignoreWhitespace: Property[Boolean] = Property(false)
  val ignoreCase: Property[Boolean]       = Property(false)

  private val textsProp   = Property(Option.empty[DiffTexts])
  private val problemProp = Property(Option.empty[Message])
  private val currentProp = Property(-1)

  /** The loaded texts; `None` while loading or after a problem. */
  val texts: ReadOnlyProperty[Option[DiffTexts]] = textsProp

  /** Why there is nothing to compare: a file is binary, too large or cannot be read. */
  val problem: ReadOnlyProperty[Option[Message]] = problemProp

  val rows: ReadOnlyProperty[Vector[DiffRow]] = computed {
    textsProp().fold(Vector.empty[DiffRow]) { loaded =>
      TextDiff.compare(loaded.left, loaded.right, DiffOptions(ignoreWhitespace(), ignoreCase()))
    }
  }

  val blocks: ReadOnlyProperty[Vector[Int]] = computed(TextDiff.blockStarts(rows()))

  /** The difference block shown last (index into [[blocks]]), -1 before the first. */
  val current: ReadOnlyProperty[Int] = currentProp

  val status: ReadOnlyProperty[Message] = computed {
    problemProp() match
      case Some(message) => message
      case None =>
        textsProp() match
          case None => Message.of("diff.loading")
          case Some(_) =>
            val counts = TextDiff.counts(rows())
            if counts.identical then Message.of("diff.identical")
            else
              Message.of(
                "diff.summary",
                "blocks" -> counts.blocks,
                "changed" -> counts.changed,
                "deleted" -> counts.deleted,
                "inserted" -> counts.inserted
              )
  }

  private val loading = tasks.run { cancel =>
    given Cancel = cancel
    for
      leftLines  <- read(left)
      rightLines <- read(right)
    yield DiffTexts(leftLines, rightLines)
  } {
    case Right(Right(loaded)) => textsProp.set(Some(loaded))
    case Right(Left(refused)) => problemProp.set(Some(refused))
    case Left(error)          => problemProp.set(Some(error.toMessage))
  }

  /** Steps to the next (`+1`) or previous (`-1`) difference block and returns the row it starts at. */
  def step(delta: Int): Option[Int] =
    val starts = blocks.get
    if starts.isEmpty then None
    else
      val next = currentProp.get + delta
      val index = if next < 0 then 0 else if next >= starts.size then starts.size - 1 else next
      currentProp.set(index)
      Some(starts(index))

  def close(): Unit = loading.cancel()

  /** The lines of a text file, or why it is not compared. */
  private def read(location: Location)(using Cancel): Either[Message, Vector[String]] =
    val source = content.open(location)
    try
      if source.size > limitBytes then Left(Message.of("diff.tooLarge", "name" -> location.name, "limit" -> (limitBytes >> 20)))
      else
        val bytes = source.readAll(limitBytes)
        if ContentText.looksBinary(bytes.take(4096)) then Left(Message.of("diff.binary", "name" -> location.name))
        else Right(TextDiff.lines(ContentText.decode(bytes)))
    finally source.close()
