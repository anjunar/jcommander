package com.anjunar.jcommander.spi

import java.util.Locale
import scala.annotation.StaticAnnotation

import com.anjunar.scalaee.cdi.inject.Qualifier
import com.anjunar.scalaee.reflection.annotation.{notInherited, reflect}

/** Operating system target of a [[Backend]] (§5.1, §5.3). */
@reflect
enum Os:
  case Any, Windows, Linux, MacOs

  def matchesHost(host: Os): Boolean =
    this == Os.Any || this == host

object Os:
  def current: Os =
    val raw = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
    if raw.startsWith("windows") then Windows
    else if raw.startsWith("mac") || raw.startsWith("darwin") then MacOs
    else if raw.startsWith("linux") then Linux
    else Any

/** Marks a platform backend bean as a candidate so `@Default` injection resolves solely to the
  * producer in `jcommander-core` (§5.3).
  */
@Qualifier
@reflect
@notInherited
final class Candidate extends StaticAnnotation

/** Build-time metadata read by `BackendSelector` without instantiating candidate beans (§5.3). */
@reflect
@notInherited
final class Backend(
    val id: String,
    val os: Os,
    val priority: Int,
    val native: Boolean = false
) extends StaticAnnotation

enum Availability:
  case Available
  case Unavailable(reason: String)

  def isAvailable: Boolean = this == Available

/** Common super-trait of all OS capability ports (§5.3). */
@reflect
trait PlatformBackend:
  def probe(): Availability = Availability.Available
