package com.anjunar.jcommander.vfs.smb

import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** SMB `VfsProvider` (`scheme = "smb"`, §4.4) for `RootRef.Remote("smb", profileId)`: Windows shares, Samba, NAS
  * systems, on every platform and without mounting. SMB 2 and 3 with smbj.
  *
  * The profile's folder starts with the share (`Public/Photos`). The user may be `DOMAIN\user`; without one the
  * server is asked as guest. Passwords come from the [[SecretStore]] (`smb:<id>`) or [[Interaction.askSecret]].
  */
@ApplicationScoped
class SmbVfsProvider(profiles: RemoteProfiles, interaction: Interaction, secrets: SecretStore) extends VfsProvider:

  override val scheme: String = "smb"

  /** Test hooks: timeouts, and the server behind a session (a fake share without network). */
  @volatile private[smb] var settings: SmbSettings = SmbSettings()
  @volatile private[smb] var connector: Option[(RemoteEndpoint, RemoteLogin) => SmbServer] = None

  override def open(root: RootRef)(using Cancel): VfsSession =
    summon[Cancel].check()
    root match
      case RootRef.Remote(s, profileId) if s == scheme =>
        val endpoint = profiles.find(profileId).getOrElse {
          throw VfsException(VfsError.NotFound(s"smb profile '$profileId'"))
        }
        val login = new RemoteLogin(endpoint, SecretKind.Password, s"smb:${endpoint.id}", interaction, secrets)
        val share = endpoint.directory.toVector.flatMap(_.split("[/\\\\]").iterator.map(_.trim).filter(_.nonEmpty)).headOption
        val server = connector match
          case Some(connect) => connect(endpoint, login)
          case None =>
            val smbj = new SmbjServer(endpoint, login, settings)
            try
              smbj.connect()
              share.foreach(name => smbj.share(name)) // a wrong share name shows now, not in the first listing
            catch
              case NonFatal(e) =>
                smbj.close()
                e match
                  case v: VfsException => throw v
                  case f: SmbFailure =>
                    val where = share.getOrElse(endpoint.host)
                    val error = f.status match
                      case SmbStatus.NotFound     => VfsError.NotFound(where)
                      case SmbStatus.AccessDenied => VfsError.AccessDenied(where)
                      case SmbStatus.LogonFailure => VfsError.AuthFailed("password rejected")
                      case _                      => VfsError.ConnectionLost(f.getMessage)
                    throw VfsException(error, f)
                  case other => throw other
            smbj
        new SmbVfsSession(server, share.toVector)
      case other =>
        throw VfsException(VfsError.Unsupported(s"SmbVfsProvider cannot open $other"))
