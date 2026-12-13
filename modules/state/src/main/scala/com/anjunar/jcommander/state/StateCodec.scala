package com.anjunar.jcommander.state

import com.anjunar.jcommander.domain.Location
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.Instance
import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.json.mapper.{JsonMapper, PreparedChange, Problem}
import com.anjunar.scalaee.json.mapper.spi.{AccessControl, JsonCodec}
import com.anjunar.scalaee.reflection.annotation.reflect

/** Port behind which `config.json` is serialized and merged in place (§9.3). */
@reflect
trait StateCodec:
  def write(state: AppState): String
  def merge(json: String, into: AppState): Unit

/** A change of the JSON tree from one version of `config.json` to the next, run before the tree is merged (§9.2). */
@reflect
trait StateMigration:
  def fromVersion: Int
  def migrate(tree: Json.Obj): Json.Obj

/** [[StateCodec]] on `scala-ee-json-mapper` (§9.3):
  *   - `write` writes every bound member of the state tree: the holders of the state classes, the constructor values of
  *     the case classes; `None` as `null`, in declaration order, indented by two.
  *   - `merge` migrates the tree to [[AppState.CurrentVersion]], then merges it into the existing objects in one
  *     `Property.batch` (the mapper's two phases), so bindings and listeners survive.
  *   - Polymorphism through `"kind"` and `@JsonTypeName`; the mapper finds the subtypes through Reflection.
  *   - A file of a newer version or one edited by hand loads as far as it can: unknown fields are ignored, and a value
  *     the mapper refuses (an unknown `kind`, a wrong type, a missing required field) is dropped with the smallest
  *     object around it, so that it keeps its default. Only a file that is no JSON object fails as a whole.
  */
@ApplicationScoped
class JsonStateCodec(migrationsInstance: Instance[StateMigration]) extends StateCodec:

  private var givenMigrations: Seq[StateMigration] | Null = null

  /** Without CDI (tests, tools): with these migrations. */
  def this(migrations: Seq[StateMigration]) =
    this(null.asInstanceOf[Instance[StateMigration]])
    givenMigrations = migrations

  /** Without CDI and without migrations. */
  def this() = this(Seq.empty[StateMigration])

  private def migrations: Seq[StateMigration] =
    if givenMigrations != null then givenMigrations
    else if migrationsInstance == null then Nil
    else migrationsInstance.iterator.toVector

  private lazy val mapper: JsonMapper =
    JsonMapper.builder
      .access(AccessControl.permitAll)
      .typeKey(JsonStateCodec.TypeKey)
      // Also where only one kind is known yet: a file stays readable when a new kind of view comes.
      .typeKeyEverywhere(true)
      .codec[Location](JsonStateCodec.LocationCodec)
      .codec[SplitOrientation](JsonStateCodec.OrientationCodec)
      .build()

  override def write(state: AppState): String =
    mapper.write(state).render(2) + "\n"

  override def merge(json: String, into: AppState): Unit =
    Json.parse(json) match
      case tree: Json.Obj => mergeAsFarAsPossible(migrate(tree), into)
      case other          => throw IllegalArgumentException(s"config.json holds no JSON object but ${other.getClass.getSimpleName}")

  private def migrate(tree: Json.Obj): Json.Obj =
    val byVersion = migrations.map(m => m.fromVersion -> m).toMap
    var current   = tree
    var version   = JsonStateCodec.versionOf(current)
    while version < AppState.CurrentVersion && byVersion.contains(version) do
      version += 1
      current = StateMigrations.update(byVersion(version - 1).migrate(current), Seq("version"))(_ => Some(Json.Num(version)))
    current

  /** Prepares the merge; while the mapper refuses values, drops them from the document and prepares again. */
  private def mergeAsFarAsPossible(tree: Json.Obj, into: AppState): Unit =
    var document: Json                   = tree
    var change: PreparedChange[AppState] = mapper.prepare(document, into)
    var rounds                           = 0
    while !change.ok do
      val pruned = JsonStateCodec.without(document, change.problems.all)
      if pruned == document || rounds == JsonStateCodec.MaxRounds then change.orThrow()
      document = pruned
      rounds += 1
      change = mapper.prepare(document, into)
    change.apply()

object JsonStateCodec:
  /** The type key of `config.json`, the format since version 1 (§9.1). */
  final val TypeKey = "kind"

  /** Each round removes every refused value of one prepare; a value inside a removed one cannot fail again. */
  private val MaxRounds = 8

  /** `Location` as its URI: `file:///C:/Projekte`, `sftp://nas/home`. */
  object LocationCodec extends JsonCodec[Location]:
    def encode(value: Location): Json = Json.Str(value.toUri)
    def decode(json: Json): Either[String, Location] = json match
      case Json.Str(uri) => Location.parseUri(uri)
      case other         => Left(s"expected a location URI, found $other")

  /** `horizontal`, `vertical`; anything else is horizontal. */
  object OrientationCodec extends JsonCodec[SplitOrientation]:
    def encode(value: SplitOrientation): Json = Json.Str(value.id)
    def decode(json: Json): Either[String, SplitOrientation] = json match
      case Json.Str(id) => Right(SplitOrientation.fromId(id))
      case other        => Left(s"expected horizontal or vertical, found $other")

  /** The file's `version`; a file without one is version 1. */
  def versionOf(tree: Json.Obj): Int =
    tree.get("version") match
      case Some(n: Json.Num) if n.isIntegerLexeme => n.lexeme.toIntOption.getOrElse(1)
      case _                                      => 1

  /** `document` without the values the problems point at. A problem at the type key, or at a key the document lacks
    * (a required field), drops the object around it. A problem at the root drops nothing.
    */
  private[state] def without(document: Json, problems: Seq[Problem]): Json =
    val targets = problems.iterator.flatMap { problem =>
      val path = problem.path.map(_.toString)
      val at   = if path.lastOption.contains(TypeKey) || !exists(document, path) then path.dropRight(1) else path
      Option.when(at.nonEmpty)(at)
    }.toSet
    if targets.isEmpty then document else dropped(document, targets, Vector.empty)

  private def child(json: Json, key: String): Option[Json] = json match
    case o: Json.Obj   => o.get(key)
    case Json.Arr(all) => key.toIntOption.flatMap(all.lift)
    case _             => None

  private def exists(document: Json, path: Seq[String]): Boolean =
    path.foldLeft(Option(document))((json, key) => json.flatMap(child(_, key))).isDefined

  private def dropped(json: Json, targets: Set[Vector[String]], at: Vector[String]): Json = json match
    case o: Json.Obj =>
      new Json.Obj(o.fields.collect { case (key, value) if !targets(at :+ key) => key -> dropped(value, targets, at :+ key) })
    case Json.Arr(all) =>
      Json.Arr(all.zipWithIndex.collect { case (value, i) if !targets(at :+ i.toString) => dropped(value, targets, at :+ i.toString) })
    case other => other
