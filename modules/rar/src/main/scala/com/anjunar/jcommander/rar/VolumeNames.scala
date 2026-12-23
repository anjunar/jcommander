/* Ported from rars (https://github.com/bitplane/rars), volume_name.rs
 * Copyright the rars authors. Licensed under the Apache License, Version 2.0; see
 * modules/rar/LICENSE. Changed: translated to Scala and reduced to reading; see modules/rar/NOTICE.
 */
package com.anjunar.jcommander.rar

import java.nio.file.{Files, Path}
import java.util.Locale
import scala.jdk.CollectionConverters.*

/** The names of the files of a multi-volume set: `name.part1.rar`, `name.part2.rar` and so on, or
  * `name.rar`, `name.r00` to `name.r99`, `name.s00` and so on.
  */
private[rar] object VolumeNames:
  private val Part  = """(.*\.part)(\d{1,9})\.(rar|exe|sfx)""".r
  private val First = """(.*)\.(rar|exe|sfx)""".r
  private val Later = """(.*)\.([r-z])(\d\d)""".r

  /** @param base  what the names of the set share
    * @param index the place in the set, from 0
    */
  private final case class Place(base: String, part: Boolean, index: Int, plain: Boolean)

  private def places(name: String): Seq[Place] =
    name.toLowerCase(Locale.ROOT) match
      case lower @ Part(base, number, extension) =>
        // `set.part1.rar` may also be followed by `set.part1.r00`.
        Seq(
          Place(base, part = true, number.toInt - 1, extension == "rar"),
          Place(lower.dropRight(4), part = false, 0, extension == "rar")
        )
      case First(base, extension) => Seq(Place(base, part = false, 0, extension == "rar"))
      case Later(base, letter, number) =>
        Seq(Place(base, part = false, 1 + (letter.head - 'r') * 100 + number.toInt, plain = true))
      case _ => Nil

  /** The volume `step` places after `volume`, if it is there. */
  def neighbour(volume: Path, step: Int): Option[Path] =
    lookup(volume, place => place.index + step)

  /** The first volume of the set, if it is there and is not `volume` itself. */
  def first(volume: Path): Option[Path] =
    lookup(volume, _ => 0).filterNot(_.getFileName.toString.equalsIgnoreCase(volume.getFileName.toString))

  private def lookup(volume: Path, index: Place => Int): Option[Path] =
    val wanted = places(volume.getFileName.toString)
    if wanted.isEmpty then None
    else
      val listing = Files.list(volume.toAbsolutePath.getParent)
      val files =
        try listing.iterator.asScala.map(file => file -> places(file.getFileName.toString)).filter(_._2.nonEmpty).toVector
        finally listing.close()
      wanted.iterator.flatMap { place =>
        files
          .flatMap((file, all) =>
            all.find(p => p.base == place.base && p.part == place.part && p.index == index(place)).map(file -> _)
          )
          // Other programs may end in .exe too, so the plain name comes first.
          .sortBy((_, p) => !p.plain)
          .headOption
          .map((file, _) => volume.resolveSibling(file.getFileName))
      }.nextOption()
