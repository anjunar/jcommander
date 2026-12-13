package com.anjunar.jcommander.vfs.webdav

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.vfs.http.{HttpSettings, HttpSupport, KnownCertificates, TlsTrust}
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** WebDAV `VfsProvider` (`scheme = "webdav"`, §4.4) for `RootRef.Remote("webdav", profileId)`: Nextcloud, ownCloud,
  * Apache `mod_dav`, NAS systems. Over the JDK's HTTP client: nothing to add to the native image.
  *
  * The profile's folder is the root of the mount (`/remote.php/dav/files/<user>` for Nextcloud). Passwords come from the
  * [[SecretStore]] (`webdav:<id>`) or [[Interaction.askSecret]]; a certificate the system does not trust is shown to
  * the user like an SSH host key and remembered in `known_certificates`.
  */
@ApplicationScoped
class WebDavVfsProvider(
    profiles: RemoteProfiles,
    interaction: Interaction,
    secrets: SecretStore,
    directories: AppDirectories
) extends VfsProvider:

  override val scheme: String = "webdav"

  /** Test hook: timeouts and batch sizes. */
  @volatile private[jcommander] var settings: HttpSettings = HttpSettings()

  override def open(root: RootRef)(using Cancel): VfsSession =
    summon[Cancel].check()
    root match
      case RootRef.Remote(s, profileId) if s == scheme =>
        val endpoint = profiles.find(profileId).getOrElse {
          throw VfsException(VfsError.NotFound(s"webdav profile '$profileId'"))
        }
        val current = settings
        val port    = if endpoint.port > 0 then endpoint.port else if endpoint.tls then 443 else 80
        val tls =
          Option.when(endpoint.tls) {
            val known = new KnownCertificates(directories.configDirectory.resolve("known_certificates"))
            new TlsTrust(known, interaction, current).contextFor(endpoint.host, port)
          }
        val login  = new RemoteLogin(endpoint, SecretKind.Password, s"webdav:${endpoint.id}", interaction, secrets)
        val client = new WebDavClient(endpoint.copy(port = port), HttpSupport.client(tls, current), login, current)
        try client.signIn()
        catch
          case e: Throwable =>
            client.close()
            throw e
        new WebDavVfsSession(client, directories.cacheDirectory.resolve("webdav"))
      case other =>
        throw VfsException(VfsError.Unsupported(s"WebDavVfsProvider cannot open $other"))
