package com.anjunar.jcommander.presentation

import java.time.ZoneId
import java.util.Locale

import com.anjunar.jcommander.core.*
import com.anjunar.jcommander.domain.*
import com.anjunar.scalaee.property.{
  Equality,
  ListProperty,
  Property,
  ReadOnlyListProperty,
  ReadOnlyProperty,
  Subscription,
  computed
}

/** One row of the multi-rename preview. */
final class RenameLine(val preview: RenamePreview, val iconKey: IconKey):
  def oldName: String                 = preview.entry.name
  def newName: String                 = preview.newName
  def problem: Option[RenameProblem] = preview.problem

/** View-model of the multi-rename dialog, without JavaFX: the form, the live preview of every new
  * name with its problems, and the job that renames them all at once.
  *
  * @param windows    whether Windows' rules for names apply
  * @param ignoreCase whether names that differ only in case are the same in this folder
  */
final class MultiRenameModel(
    folder: Location,
    items: Vector[Item],
    vfs: Vfs,
    operations: OperationService,
    tasks: Tasks,
    windows: Boolean = MultiRenameModel.onWindows,
    ignoreCase: Boolean = MultiRenameModel.caseInsensitiveDefault,
    zone: ZoneId = ZoneId.systemDefault()
):
  private val last = MultiRenameModel.lastRule

  val namePattern: Property[String]      = Property(last.name)
  val extensionPattern: Property[String] = Property(last.extension)
  val search: Property[String]           = Property(last.search)
  val replace: Property[String]          = Property(last.replace)
  val regex: Property[Boolean]           = Property(last.regex)
  val matchCase: Property[Boolean]       = Property(last.matchCase)
  val caseChange: Property[CaseChange]   = Property(last.caseChange)
  val counterStart: Property[String]     = Property(last.counterStart.toString)
  val counterStep: Property[String]      = Property(last.counterStep.toString)
  val counterDigits: Property[String]    = Property(last.counterDigits.toString)

  private val existing   = Property(Option.empty[Vector[String]])
  private val linesList  = ListProperty.from[RenameLine](Nil, Equality.reference)
  private val submitted  = Property(false)
  private val loading    = tasks.run(cancel => vfs.listAll(folder)(using cancel).map(_.name)) {
    case Right(names) => existing.set(Some(names))
    case Left(_)      => existing.set(Some(items.map(_.name))) // the folder cannot be listed: check the batch only
  }

  /** The rule of the form, or what is wrong with its counter. */
  val rule: ReadOnlyProperty[Either[Message, RenameRule]] =
    computed {
      val numbers =
        for
          start  <- counterStart().trim.toLongOption
          step   <- counterStep().trim.toLongOption
          digits <- counterDigits().trim.toIntOption.filter(d => d >= 1 && d <= 18)
        yield (start, step, digits)
      numbers.toRight(Message.of("rename.invalidCounter")).map { (start, step, digits) =>
        RenameRule(
          name = namePattern(),
          extension = extensionPattern(),
          search = search(),
          replace = replace(),
          regex = regex(),
          matchCase = matchCase(),
          caseChange = caseChange(),
          counterStart = start,
          counterStep = step,
          counterDigits = digits
        )
      }
    }

  /** The new names, or what is wrong with the form. */
  val preview: ReadOnlyProperty[Either[Message, Vector[RenamePreview]]] =
    computed {
      for
        chosen <- rule()
        names  <- MultiRename.preview(
                    items.map(_.entry),
                    chosen,
                    folder.name,
                    existing().getOrElse(items.map(_.name)),
                    windows,
                    ignoreCase,
                    zone
                  )
      yield names
    }

  val lines: ReadOnlyListProperty[RenameLine] = linesList

  /** What the preview says: an error of the form, the problems, or how many names change. */
  val status: ReadOnlyProperty[Message] =
    computed {
      preview() match
        case Left(error) => error
        case Right(rows) =>
          val problems = rows.count(_.problem.isDefined)
          if existing().isEmpty then Message.of("rename.loading")
          else if problems > 0 then Message.of("rename.problems", "count" -> problems)
          else Message.of("rename.summary", "count" -> rows.count(_.changed), "total" -> rows.size)
    }

  val canRename: ReadOnlyProperty[Boolean] =
    computed {
      !submitted() && existing().isDefined &&
      preview().exists(rows => rows.exists(_.changed) && rows.forall(_.problem.isEmpty))
    }

  private val subscription: Subscription = preview.onChange((_, _) => rebuild())
  rebuild()

  /** Inserts `placeholder` into the name pattern at `caret` (the end when it is out of range). */
  def insert(placeholder: String, caret: Int): Int =
    val text = namePattern.get
    val at   = if caret < 0 || caret > text.length then text.length else caret
    namePattern.set(text.substring(0, at) + placeholder + text.substring(at))
    at + placeholder.length

  /** Back to the plain pattern that keeps every name. */
  def reset(): Unit =
    val plain = RenameRule()
    Property.batch {
      namePattern.set(plain.name)
      extensionPattern.set(plain.extension)
      search.set(plain.search)
      replace.set(plain.replace)
      regex.set(plain.regex)
      matchCase.set(plain.matchCase)
      caseChange.set(plain.caseChange)
      counterStart.set(plain.counterStart.toString)
      counterStep.set(plain.counterStep.toString)
      counterDigits.set(plain.counterDigits.toString)
    }

  /** Renames all changed entries as one job; `renamed` hears the first new name once it is done.
    * `false` when the preview has problems or nothing changes.
    */
  def rename(renamed: String => Unit): Boolean =
    if !canRename.get then false
    else
      val rows  = preview.get.getOrElse(Vector.empty).filter(_.changed)
      val byName = items.map(item => item.name -> item.location).toMap
      val moves = rows.map(row => byName(row.entry.name) -> OperationRequest.child(folder, row.newName))
      rule.get.foreach(chosen => MultiRenameModel.lastRule = chosen)
      submitted.set(true)
      operations.submitThen(OperationRequest.Relocate(moves)) { () =>
        rows.headOption.foreach(row => renamed(row.newName))
      }
      true

  private def rebuild(): Unit =
    val built = preview.get.getOrElse(Vector.empty).map { row =>
      new RenameLine(row, if row.entry.isDirectory then IconKey.Folder else IconKey.File)
    }
    linesList.setAll(built)

  def close(): Unit =
    loading.cancel()
    subscription.close()

object MultiRenameModel:
  /** The rule of the last rename, offered again the next time the dialog opens. */
  @volatile private[presentation] var lastRule: RenameRule = RenameRule()

  private def osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)

  def onWindows: Boolean = osName.startsWith("windows")

  /** Windows and macOS keep names that differ only in case apart for display only. */
  def caseInsensitiveDefault: Boolean = onWindows || osName.contains("mac")
