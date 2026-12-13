package com.anjunar.jcommander.vfs.sftp

import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** SFTP `VfsProvider` (`scheme = "sftp"`, §4.4) for `RootRef.Remote("sftp", profileId)`.
  *
  * Every `open` holds one SSH connection for the returned session (the core's `MountManager` shares
  * it between tabs and jobs). Host keys are checked against the app's `known_hosts` in the
  * configuration directory and the user's `~/.ssh/known_hosts`; unknown or changed keys are only
  * trusted after [[Interaction.trustHostKey]]. Passwords and key passphrases come from the
  * [[SecretStore]] (`sftp:<id>`, `sftp:<id>:passphrase`) or [[Interaction.askSecret]]; both
  * interaction calls happen on the calling (background) thread.
  */
@ApplicationScoped
class SftpVfsProvider(
    profiles: RemoteProfiles,
    interaction: Interaction,
    secrets: SecretStore,
    directories: AppDirectories
) extends VfsProvider:

  override val scheme: String = "sftp"

  /** Test hook: timeouts, pool size and the user's `.ssh` directory. */
  @volatile private[sftp] var settings: SftpSettings = SftpSettings.Default

  private def knownHosts: KnownHostsFiles =
    new KnownHostsFiles(
      directories.configDirectory.resolve("known_hosts"),
      Some(settings.userSshDirectory.resolve("known_hosts"))
    )

  override def open(root: RootRef)(using Cancel): VfsSession =
    summon[Cancel].check()
    root match
      case RootRef.Remote(s, profileId) if s == scheme =>
        val endpoint = profiles.find(profileId).getOrElse {
          throw VfsException(VfsError.NotFound(s"sftp profile '$profileId'"))
        }
        val current    = settings
        val connection = new SftpConnection(endpoint, SftpContext(interaction, secrets, knownHosts, current))
        try connection.ensureConnected()
        catch
          case NonFatal(e) =>
            connection.close()
            throw e
        new SftpVfsSession(connection, current)
      case other =>
        throw VfsException(VfsError.Unsupported(s"SftpVfsProvider cannot open $other"))
