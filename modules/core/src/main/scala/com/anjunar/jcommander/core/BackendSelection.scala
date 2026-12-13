package com.anjunar.jcommander.core

import com.anjunar.jcommander.domain.PlatformMode
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.state.StateStore
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.inject.{Instance, Produces}
import com.anjunar.scalaee.reflection.{Reflection, TypeToken}
import com.anjunar.scalaee.reflection.annotation.reflect

/** Selects the highest-priority available `@Candidate` backend per OS capability port using
  * build-time `@Backend` metadata without instantiating non-matching beans (§5.3).
  */
@reflect
trait BackendSelector:
  def choose[P <: PlatformBackend](portKey: String, candidates: Instance[P])(using TypeToken[P]): P

@ApplicationScoped
class DefaultBackendSelector(
    stateStore: StateStore
) extends BackendSelector:

  override def choose[P <: PlatformBackend](
      portKey: String,
      candidates: Instance[P]
  )(using TypeToken[P]): P =
    val hostOs    = Os.current
    val mode      = stateStore.effectivePlatformMode
    val overrides = stateStore.backendOverrides
    val forcedId  = overrides.get(portKey)

    val handles = candidates.handles.toVector
    val eligible = handles.flatMap { handle =>
      handle.bean.beanClass.annotation[Backend].collect {
        case meta if meta.os.matchesHost(hostOs) && mode.allows(meta.native) =>
          val boost = if forcedId.contains(meta.id) then 1_000_000 else 0
          (handle, meta, boost + meta.priority)
      }
    }.sortBy(entry => -entry._3)

    if mode == PlatformMode.Strict && !eligible.exists(_._2.native) then
      eligible.foreach(_._1.destroy())
      throw new IllegalStateException(
        s"PlatformMode.Strict requires a native backend for port '$portKey' on $hostOs, none found."
      )

    var chosen: Option[(Instance.Handle[P], Backend, P)] = None
    val iter = eligible.iterator
    while iter.hasNext && chosen.isEmpty do
      val (handle, meta, _) = iter.next()
      if mode == PlatformMode.Strict && !meta.native then
        handle.destroy()
      else
        val instance = handle.get
        instance.probe() match
          case Availability.Available =>
            chosen = Some((handle, meta, instance))
          case Availability.Unavailable(_) =>
            handle.destroy()

    // Destroy unused Dependent handles if any were not selected
    chosen match
      case Some((_, _, winner)) => winner
      case None =>
        throw new IllegalStateException(
          s"No available PlatformBackend found for port '$portKey' (os=$hostOs, mode=$mode)."
        )

@ApplicationScoped
class PlatformProducers(selector: BackendSelector):

  @Produces
  @ApplicationScoped
  def volumeService(@Candidate candidates: Instance[VolumeService]): VolumeService =
    selector.choose("volumes", candidates)

  @Produces
  @ApplicationScoped
  def shellService(@Candidate candidates: Instance[ShellService]): ShellService =
    selector.choose("shell", candidates)

  @Produces
  @ApplicationScoped
  def terminalService(@Candidate candidates: Instance[TerminalService]): TerminalService =
    selector.choose("terminal", candidates)

  @Produces
  @ApplicationScoped
  def trashService(@Candidate candidates: Instance[TrashService]): TrashService =
    selector.choose("trash", candidates)

  @Produces
  @ApplicationScoped
  def directoryWatcher(@Candidate candidates: Instance[DirectoryWatcher]): DirectoryWatcher =
    selector.choose("watch", candidates)

  @Produces
  @ApplicationScoped
  def secretStore(@Candidate candidates: Instance[SecretStore]): SecretStore =
    selector.choose("secrets", candidates)

  @Produces
  @ApplicationScoped
  def iconService(@Candidate candidates: Instance[IconService]): IconService =
    selector.choose("icons", candidates)

  @Produces
  @ApplicationScoped
  def elevationService(@Candidate candidates: Instance[ElevationService]): ElevationService =
    selector.choose("elevation", candidates)

  @Produces
  @ApplicationScoped
  def windowIntegration(@Candidate candidates: Instance[WindowIntegration]): WindowIntegration =
    selector.choose("window", candidates)

  @Produces
  @ApplicationScoped
  def nativeFileClipboard(@Candidate candidates: Instance[NativeFileClipboard]): NativeFileClipboard =
    selector.choose("clipboard", candidates)
