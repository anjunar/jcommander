package com.anjunar.jcommander.vfs.s3

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.jcommander.vfs.http.{HttpSettings, HttpSupport, KnownCertificates, TlsTrust}
import com.anjunar.scalaee.cdi.context.ApplicationScoped

/** S3 `VfsProvider` (`scheme = "s3"`, §4.4) for `RootRef.Remote("s3", profileId)`: AWS and compatible services (MinIO,
  * Ceph, Wasabi, Backblaze B2, Cloudflare R2, Hetzner …). Signature V4 over the JDK's HTTP client, no SDK: nothing to
  * add to the native image.
  *
  * The profile's user is the access key id; the secret access key comes from the [[SecretStore]] (`s3:<id>`) or
  * [[Interaction.askSecret]]. Without a user the buckets are read anonymously (public data).
  */
@ApplicationScoped
class S3VfsProvider(
    profiles: RemoteProfiles,
    interaction: Interaction,
    secrets: SecretStore,
    directories: AppDirectories
) extends VfsProvider:

  override val scheme: String = "s3"

  /** Test hook: timeouts and part sizes. */
  @volatile private[jcommander] var settings: HttpSettings = HttpSettings()

  override def open(root: RootRef)(using Cancel): VfsSession =
    summon[Cancel].check()
    root match
      case RootRef.Remote(s, profileId) if s == scheme =>
        val endpoint = profiles.find(profileId).getOrElse {
          throw VfsException(VfsError.NotFound(s"s3 profile '$profileId'"))
        }
        val current = settings
        val port    = if endpoint.port > 0 then endpoint.port else if endpoint.tls then 443 else 80
        val tls =
          Option.when(endpoint.tls) {
            val known = new KnownCertificates(directories.configDirectory.resolve("known_certificates"))
            new TlsTrust(known, interaction, current).contextFor(endpoint.host, port)
          }
        val client = new S3Client(endpoint.copy(port = port), HttpSupport.client(tls, current), current)
        val bucket = endpoint.directory.flatMap(_.split('/').iterator.map(_.trim).find(_.nonEmpty))
        val login  = new RemoteLogin(endpoint, SecretKind.AccessSecret, s"s3:${endpoint.id}", interaction, secrets)
        try client.signIn(login, bucket)
        catch
          case e: Throwable =>
            client.close()
            throw e
        new S3VfsSession(client, bucket)
      case other =>
        throw VfsException(VfsError.Unsupported(s"S3VfsProvider cannot open $other"))
