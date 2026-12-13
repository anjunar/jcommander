package com.anjunar.jcommander.domain

/** What Git says about an entry of a folder, strongest first: a folder shows the strongest of what lies
  * below it (but is not ignored for an ignored file inside it).
  */
enum GitMark(val letter: String, val rank: Int):
  case Conflict  extends GitMark("U", 6)
  case Modified  extends GitMark("M", 5)
  case Added     extends GitMark("A", 4)
  case Renamed   extends GitMark("R", 3)
  case Untracked extends GitMark("?", 2)
  case Ignored   extends GitMark("!", 1)

/** Reading `git status --porcelain=v1 -z`, whose paths are relative to the top of the repository. */
object GitStatus:
  /** The records of the output: status (`XY`) and path; the source of a rename or copy is left out. */
  def parse(output: String): Vector[(String, String)] =
    val parts = output.split('\u0000').iterator.filter(_.nonEmpty)
    val out   = Vector.newBuilder[(String, String)]
    while parts.hasNext do
      val record = parts.next()
      if record.length > 3 then
        val xy = record.substring(0, 2)
        out += xy -> record.substring(3)
        // A rename or copy is followed by the path it came from.
        if (xy.charAt(0) == 'R' || xy.charAt(0) == 'C') && parts.hasNext then parts.next()
    out.result()

  /** The mark of one status `XY`; `None` for a clean one. */
  def markOf(xy: String): Option[GitMark] =
    if xy.length != 2 then None
    else
      val (x, y) = (xy.charAt(0), xy.charAt(1))
      if xy == "??" then Some(GitMark.Untracked)
      else if xy == "!!" then Some(GitMark.Ignored)
      else if x == 'U' || y == 'U' || xy == "AA" || xy == "DD" then Some(GitMark.Conflict)
      else if x == 'A' then Some(GitMark.Added)
      else if x == 'R' || x == 'C' then Some(GitMark.Renamed)
      else if "MTD".contains(x) || "MTD".contains(y) then Some(GitMark.Modified)
      else None

  /** The marks of the entries of the folder at `prefix` (`src/main/`, empty at the top), by name: a file by
    * its own status, a folder by the strongest status below it.
    */
  def marksOf(prefix: String, records: Seq[(String, String)]): Map[String, GitMark] =
    val marks = scala.collection.mutable.HashMap.empty[String, GitMark]
    records.foreach { (xy, path) =>
      if path.startsWith(prefix) then
        val relative = path.substring(prefix.length)
        val inner    = relative.stripSuffix("/")
        val name     = inner.takeWhile(_ != '/')
        val below    = inner.length > name.length
        markOf(xy).filterNot(mark => below && mark == GitMark.Ignored).foreach { mark =>
          if name.nonEmpty && marks.get(name).forall(_.rank < mark.rank) then marks(name) = mark
        }
    }
    marks.toMap
