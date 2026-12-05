package com.anjunar.jcommander.state

import java.util.Locale
import scala.collection.immutable.VectorMap
import scala.collection.mutable

import com.anjunar.jcommander.domain.Location
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.Instance
import com.anjunar.scalaee.property.{ListProperty, MapProperty, Property, SetProperty}
import com.anjunar.scalaee.reflection.{
  Arguments,
  ClassDescriptor,
  ClassKind,
  ClassRegistry,
  EnumDescriptor,
  Property as MemberProperty,
  Reflection,
  SymbolId,
  Type,
  TypeToken
}
import com.anjunar.scalaee.reflection.annotation.reflect

/** Port behind which `config.json` is serialized and merged in-place (§9.3). */
@reflect
trait StateCodec:
  def write(state: AppState): String
  def merge(json: String, into: AppState): Unit

/** Custom scalar converter registered on [[ReflectiveStateCodec]] (§9.3 item 6). */
final case class StateValueConverter[T](
    toJson: T => JsonValue,
    fromJson: JsonValue => Option[T]
)

/** JSON tree migration executed before merging an older `config.json` into `AppState` (§9.2). */
@reflect
trait StateMigration:
  def fromVersion: Int
  def migrate(tree: JsonValue.JObj): JsonValue.JObj

/** Transitional reflection-driven implementation of [[StateCodec]] matching the target format of
  * `scala-ee-json-mapper` (§9.3):
  *   - Maps classes with `Property`, `ListProperty`, `SetProperty`, and `MapProperty` members.
  *   - Merges into existing object graphs inside a single `Property.batch` so bindings survive.
  *   - Resolves `"kind"` polymorphism via `Reflection.registry.annotatedWith[stateKind]`.
  *   - Tolerates unknown JSON fields and unknown `"kind"` discriminators.
  */
@ApplicationScoped
class ReflectiveStateCodec(migrationsInstance: Instance[StateMigration]) extends StateCodec:

  private var customRegistry: ClassRegistry | Null         = null
  private var customMigrations: Seq[StateMigration] | Null = null

  def this() =
    this(null.asInstanceOf[Instance[StateMigration]])
    customRegistry = Reflection.registry
    customMigrations = Nil

  private def registry: ClassRegistry =
    if customRegistry != null then customRegistry
    else Reflection.registry

  private def migrations: Seq[StateMigration] =
    if customMigrations != null then customMigrations
    else if migrationsInstance == null then Nil
    else migrationsInstance.iterator.toVector

  private val propertySym     = Reflection.typeOf[Property[?]].classSymbol.get
  private val listPropertySym = Reflection.typeOf[ListProperty[?]].classSymbol.get
  private val setPropertySym  = Reflection.typeOf[SetProperty[?]].classSymbol.get
  private val mapPropertySym  = Reflection.typeOf[MapProperty[?, ?]].classSymbol.get
  private val optionSym       = Reflection.typeOf[Option[?]].classSymbol.get

  private val intSym     = Reflection.typeOf[Int].classSymbol.get
  private val longSym    = Reflection.typeOf[Long].classSymbol.get
  private val doubleSym  = Reflection.typeOf[Double].classSymbol.get
  private val booleanSym = Reflection.typeOf[Boolean].classSymbol.get
  private val stringSym  = Reflection.typeOf[String].classSymbol.get

  private val converters = mutable.Map.empty[SymbolId, StateValueConverter[Any]]

  registerConverter[Location](
    loc => JsonValue.JStr(loc.toUri),
    jv => jv.asString.flatMap(s => Location.parseUri(s).toOption)
  )
  registerConverter[SplitOrientation](
    o => JsonValue.JStr(o.id),
    jv => jv.asString.map(SplitOrientation.fromId)
  )

  def registerConverter[T](
      toJson: T => JsonValue,
      fromJson: JsonValue => Option[T]
  )(using token: TypeToken[T]): Unit =
    token.tpe.classSymbol.foreach { sym =>
      converters.put(
        sym,
        StateValueConverter[Any](v => toJson(v.asInstanceOf[T]), jv => fromJson(jv))
      )
    }

  private lazy val kindToDesc: Map[String, ClassDescriptor[?]] =
    registry
      .annotatedWith[stateKind]
      .flatMap(d => d.annotation[stateKind].map(_.value -> d))
      .toMap

  private lazy val descToKind: Map[SymbolId, String] =
    kindToDesc.iterator.map((k, d) => d.id -> k).toMap

  override def write(state: AppState): String =
    val desc = registry.resolve[AppState]
    val obj  = encodeHolder(state, desc, includeKind = None)
    JsonAst.render(obj)

  override def merge(json: String, into: AppState): Unit =
    JsonAst.parse(json) match
      case Left(err) =>
        throw new IllegalArgumentException(s"Malformed state JSON: ${err.getMessage}", err)
      case Right(rootObj: JsonValue.JObj) =>
        val migrated = applyMigrations(rootObj)
        val desc     = registry.resolve[AppState]
        Property.batch {
          mergeIntoHolder(migrated, into, desc)
        }
      case Right(other) =>
        throw new IllegalArgumentException(s"Expected root JSON object, got ${other.getClass.getSimpleName}")

  private def applyMigrations(obj: JsonValue.JObj): JsonValue.JObj =
    if migrations.isEmpty then obj
    else
      val byVersion = migrations.map(m => m.fromVersion -> m).toMap
      var current   = obj
      var ver       = current.fields.get("version").flatMap(_.asInt).getOrElse(1)
      while ver < AppState.CurrentVersion && byVersion.contains(ver) do
        current = byVersion(ver).migrate(current)
        ver += 1
        current = JsonValue.JObj(current.fields.updated("version", JsonValue.JNum(ver.toString)))
      current

  private def isPropertyWrapperSymbol(sym: SymbolId): Boolean =
    sym == propertySym || sym == listPropertySym || sym == setPropertySym || sym == mapPropertySym

  private def isHolderDescriptor(desc: ClassDescriptor[?]): Boolean =
    !desc.modifiers.isCase &&
      desc.kind == ClassKind.Class &&
      desc.declared.properties.exists(p => p.tpe.classSymbol.exists(isPropertyWrapperSymbol))

  private def isPolymorphicBase(desc: ClassDescriptor[?]): Boolean =
    desc.kind == ClassKind.Trait || desc.modifiers.isAbstract || desc.modifiers.isSealed

  private def instantiateFresh(desc: ClassDescriptor[?]): AnyRef =
    val ctor = desc.primaryConstructor.getOrElse(
      throw new IllegalStateException(s"State class ${desc.fullName} has no described primary constructor")
    )
    if ctor.parameters.isEmpty then ctor.newInstance().asInstanceOf[AnyRef]
    else ctor.newInstanceWith(Arguments.named()).asInstanceOf[AnyRef]

  // --- Encoding ---

  private def encodeHolder(
      instance: Any,
      desc: ClassDescriptor[?],
      includeKind: Option[String]
  ): JsonValue.JObj =
    var fields = VectorMap.empty[String, JsonValue]
    includeKind.foreach(k => fields = fields.updated("kind", JsonValue.JStr(k)))

    val castDesc = desc.asInstanceOf[ClassDescriptor[Any]]
    for prop <- castDesc.declared.properties if prop.isReadable do
      prop.tpe.classSymbol match
        case Some(sym) if sym == propertySym =>
          val innerType = prop.tpe.typeArguments.head
          val p         = prop.get(instance).asInstanceOf[Property[Any]]
          encodeAny(p.get, innerType).foreach { jv =>
            fields = fields.updated(prop.name, jv)
          }
        case Some(sym) if sym == listPropertySym =>
          val elemType = prop.tpe.typeArguments.head
          val lp       = prop.get(instance).asInstanceOf[ListProperty[Any]]
          val encoded  = lp.iterator.flatMap(e => encodeAny(e, elemType)).toVector
          fields = fields.updated(prop.name, JsonValue.JArr(encoded))
        case Some(sym) if sym == setPropertySym =>
          val elemType = prop.tpe.typeArguments.head
          val sp       = prop.get(instance).asInstanceOf[SetProperty[Any]]
          val encoded  = sp.iterator.flatMap(e => encodeAny(e, elemType)).toVector
          fields = fields.updated(prop.name, JsonValue.JArr(encoded))
        case Some(sym) if sym == mapPropertySym =>
          val valType = prop.tpe.typeArguments(1)
          val mp      = prop.get(instance).asInstanceOf[MapProperty[Any, Any]]
          var mFields = VectorMap.empty[String, JsonValue]
          mp.iterator.foreach { (k, v) =>
            encodeAny(v, valType).foreach { jv =>
              mFields = mFields.updated(String.valueOf(k), jv)
            }
          }
          fields = fields.updated(prop.name, JsonValue.JObj(mFields))
        case _ => ()

    JsonValue.JObj(fields)

  private def encodeAny(value: Any, tpe: Type): Option[JsonValue] =
    if value == null then return None
    tpe.classSymbol match
      case Some(sym) if sym == optionSym =>
        val inner = tpe.typeArguments.head
        value.asInstanceOf[Option[Any]] match
          case None       => None // Omitted when None (§9.4)
          case Some(elem) => encodeAny(elem, inner)
      case Some(sym) if converters.contains(sym) =>
        Some(converters(sym).toJson(value))
      case Some(sym) if sym == intSym =>
        Some(JsonValue.JNum(value.asInstanceOf[Int].toString))
      case Some(sym) if sym == longSym =>
        Some(JsonValue.JNum(value.asInstanceOf[Long].toString))
      case Some(sym) if sym == doubleSym =>
        val d = value.asInstanceOf[Double]
        if d.isNaN || d.isInfinite then Some(JsonValue.JNum("0.0"))
        else if d == d.toLong.toDouble then Some(JsonValue.JNum(d.toLong.toString))
        else Some(JsonValue.JNum(d.toString))
      case Some(sym) if sym == booleanSym =>
        Some(JsonValue.JBool(value.asInstanceOf[Boolean]))
      case Some(sym) if sym == stringSym =>
        Some(JsonValue.JStr(value.asInstanceOf[String]))
      case Some(sym) =>
        registry.bySymbol(sym) match
          case Some(enumDesc: EnumDescriptor[?]) =>
            val name = value.toString.toLowerCase(Locale.ROOT)
            Some(JsonValue.JStr(name))
          case Some(desc) if isPolymorphicBase(desc) =>
            Reflection.ofInstance(value.asInstanceOf[AnyRef]).flatMap { concrete =>
              descToKind.get(concrete.id).map { k =>
                if isHolderDescriptor(concrete) then encodeHolder(value, concrete, Some(k))
                else encodeCaseClass(value, concrete, Some(k))
              }
            }
          case Some(desc) if isHolderDescriptor(desc) =>
            Some(encodeHolder(value, desc, descToKind.get(desc.id)))
          case Some(desc) if desc.modifiers.isCase =>
            Some(encodeCaseClass(value, desc, descToKind.get(desc.id)))
          case _ =>
            None
      case None => None

  private def encodeCaseClass(
      instance: Any,
      desc: ClassDescriptor[?],
      includeKind: Option[String]
  ): JsonValue.JObj =
    var fields = VectorMap.empty[String, JsonValue]
    includeKind.foreach(k => fields = fields.updated("kind", JsonValue.JStr(k)))
    val castDesc = desc.asInstanceOf[ClassDescriptor[Any]]
    for prop <- castDesc.declared.properties if prop.isReadable do
      encodeAny(prop.get(instance), prop.tpe).foreach { jv =>
        fields = fields.updated(prop.name, jv)
      }
    JsonValue.JObj(fields)

  // --- Merging / Decoding ---

  private def mergeIntoHolder(
      jObj: JsonValue.JObj,
      instance: Any,
      desc: ClassDescriptor[?]
  ): Unit =
    val castDesc = desc.asInstanceOf[ClassDescriptor[Any]]
    for prop <- castDesc.declared.properties if prop.isReadable do
      jObj.fields.get(prop.name).foreach { jv =>
        prop.tpe.classSymbol match
          case Some(sym) if sym == propertySym =>
            val innerType = prop.tpe.typeArguments.head
            val p         = prop.get(instance).asInstanceOf[Property[Any]]
            mergeIntoProperty(jv, p, innerType)
          case Some(sym) if sym == listPropertySym =>
            val elemType = prop.tpe.typeArguments.head
            val lp       = prop.get(instance).asInstanceOf[ListProperty[Any]]
            jv match
              case JsonValue.JArr(items) => mergeIntoListProperty(items, lp, elemType)
              case _                     => ()
          case Some(sym) if sym == setPropertySym =>
            val elemType = prop.tpe.typeArguments.head
            val sp       = prop.get(instance).asInstanceOf[SetProperty[Any]]
            jv match
              case JsonValue.JArr(items) =>
                val decoded = items.flatMap(item => decodeValue(item, elemType, None))
                sp.clear()
                decoded.foreach(sp.add)
              case _ => ()
          case Some(sym) if sym == mapPropertySym =>
            val valType = prop.tpe.typeArguments(1)
            val mp      = prop.get(instance).asInstanceOf[MapProperty[String, Any]]
            jv match
              case JsonValue.JObj(entries) =>
                val decoded = entries.iterator.flatMap { (k, v) =>
                  decodeValue(v, valType, mp.get(k)).map(k -> _)
                }.toVector
                mp.putAll(decoded)
              case _ => ()
          case _ => ()
      }

  private def mergeIntoProperty(
      jv: JsonValue,
      prop: Property[Any],
      innerType: Type
  ): Unit =
    innerType.classSymbol.flatMap(registry.bySymbol) match
      case Some(desc) if !isPolymorphicBase(desc) && isHolderDescriptor(desc) =>
        jv match
          case subObj: JsonValue.JObj =>
            val current = prop.get
            if current != null then mergeIntoHolder(subObj, current, desc)
            else
              val fresh = instantiateFresh(desc)
              mergeIntoHolder(subObj, fresh, desc)
              prop.set(fresh)
          case _ => ()
      case _ =>
        decodeValue(jv, innerType, Option(prop.get)).foreach { next =>
          prop.set(next)
        }

  private def mergeIntoListProperty(
      items: Vector[JsonValue],
      lp: ListProperty[Any],
      elemType: Type
  ): Unit =
    val existing = lp.snapshot
    val merged = items.zipWithIndex.flatMap { (itemJson, idx) =>
      decodeValue(itemJson, elemType, existing.lift(idx))
    }
    lp.setAll(merged)

  private def decodeValue(
      jv: JsonValue,
      tpe: Type,
      existing: Option[Any]
  ): Option[Any] =
    tpe.classSymbol match
      case Some(sym) if sym == optionSym =>
        val inner = tpe.typeArguments.head
        jv match
          case JsonValue.JNull => Some(None)
          case other           => decodeValue(other, inner, existing.flatMap(_.asInstanceOf[Option[Any]])).map(Some(_))
      case Some(sym) if converters.contains(sym) =>
        converters(sym).fromJson(jv)
      case Some(sym) if sym == intSym =>
        jv.asInt
      case Some(sym) if sym == longSym =>
        jv.asLong
      case Some(sym) if sym == doubleSym =>
        jv.asDouble
      case Some(sym) if sym == booleanSym =>
        jv.asBoolean
      case Some(sym) if sym == stringSym =>
        jv.asString
      case Some(sym) =>
        registry.bySymbol(sym) match
          case Some(enumDesc: EnumDescriptor[?]) =>
            jv.asString.flatMap { raw =>
              enumDesc.cases.find(_.name.equalsIgnoreCase(raw)).flatMap(_.value)
            }
          case Some(baseDesc) if isPolymorphicBase(baseDesc) =>
            jv match
              case obj: JsonValue.JObj =>
                obj.fields
                  .get("kind")
                  .flatMap(_.asString)
                  .flatMap(kindToDesc.get)
                  .filter(d => baseDesc.runtimeClass.isAssignableFrom(d.runtimeClass))
                  .flatMap(concrete => decodeObjectByDescriptor(obj, concrete, existing))
              case _ => None
          case Some(desc) =>
            jv match
              case obj: JsonValue.JObj => decodeObjectByDescriptor(obj, desc, existing)
              case _                   => None
          case None => None
      case None => None

  private def decodeObjectByDescriptor(
      obj: JsonValue.JObj,
      desc: ClassDescriptor[?],
      existing: Option[Any]
  ): Option[Any] =
    if isHolderDescriptor(desc) then
      val target = existing.filter(desc.isInstance).getOrElse(instantiateFresh(desc))
      mergeIntoHolder(obj, target, desc)
      Some(target)
    else if desc.modifiers.isCase then
      decodeCaseClass(obj, desc)
    else None

  private def decodeCaseClass(obj: JsonValue.JObj, desc: ClassDescriptor[?]): Option[Any] =
    desc.primaryConstructor.flatMap { ctor =>
      var namedArgs = Vector.empty[(String, Any)]
      var failed    = false
      for param <- ctor.parameters if !failed do
        obj.fields.get(param.name) match
          case Some(jv) =>
            decodeValue(jv, param.tpe, None) match
              case Some(v) => namedArgs :+= (param.name -> v)
              case None =>
                if !param.hasDefault then failed = true
          case None =>
            if !param.hasDefault then failed = true
      if failed then None
      else Some(ctor.newInstanceWith(Arguments.named(namedArgs*)))
    }
