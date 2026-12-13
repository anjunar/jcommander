package com.anjunar.jcommander.vfs.sftp

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.Base64
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

import com.jcraft.jsch.{HostKey, HostKeyRepository, JSch, UserInfo}

import com.anjunar.jcommander.spi.{HostKeyDecision, HostKeyQuestion, Interaction}

/** The two `known_hosts` files of the provider (§12.6): the app's own file (read/write) in the
  * configuration directory and the user's OpenSSH file (read-only). Both use the OpenSSH format,
  * including hashed host names and markers, parsed by JSch.
  */
private[sftp] final class KnownHostsFiles(val appFile: Path, val userFile: Option[Path]):
  private val lock = new AnyRef

  private def load(path: Path): Option[HostKeyRepository] =
    if !Files.isRegularFile(path) then None
    else
      try
        val jsch = new JSch()
        Using.resource(Files.newInputStream(path))(in => jsch.setKnownHosts(in))
        Some(jsch.getHostKeyRepository)
      catch case NonFatal(_) => None

  /** Fresh snapshot of both files; the app file comes first. */
  def repositories: Seq[HostKeyRepository] = lock.synchronized {
    (load(appFile).toSeq ++ userFile.flatMap(load).toSeq)
  }

  /** Remembers a key in the app file, replacing plain entries of the same host and key type. */
  def remember(host: String, keyType: String, blob: Array[Byte]): Unit = lock.synchronized {
    Option(appFile.getParent).foreach(Files.createDirectories(_))
    val existing =
      if Files.isRegularFile(appFile) then Files.readAllLines(appFile, UTF_8).asScala.toVector else Vector.empty
    val kept = existing.filterNot { line =>
      val fields = line.trim.split("\\s+")
      fields.length >= 2 && !fields(0).startsWith("@") && !fields(0).startsWith("#") &&
      fields(0) == host && fields(1) == keyType
    }
    val entry = s"$host $keyType ${Base64.getEncoder.encodeToString(blob)}"
    val tmp   = appFile.resolveSibling(appFile.getFileName.toString + ".tmp")
    Files.write(tmp, (kept :+ entry).mkString("", "\n", "\n").getBytes(UTF_8))
    try Files.move(tmp, appFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    catch case NonFatal(_) => Files.move(tmp, appFile, StandardCopyOption.REPLACE_EXISTING)
  }

/** Host-key check of one connection: known keys pass silently; unknown or changed keys go to
  * [[Interaction.trustHostKey]]. `acceptedOnce` holds keys accepted for this connection only, so a
  * transparent reconnect does not ask again.
  */
private[sftp] final class VerifyingHostKeyRepository(
    files: KnownHostsFiles,
    interaction: Interaction,
    host: String,
    port: Int,
    acceptedOnce: java.util.Set[String]
) extends HostKeyRepository:

  @volatile var rejected: Boolean = false

  override def check(knownHostName: String, key: Array[Byte]): Int =
    val repos   = files.repositories
    val results = repos.map(_.check(knownHostName, key))
    if results.contains(HostKeyRepository.OK) then HostKeyRepository.OK
    else
      val probe   = new HostKey(knownHostName, HostKey.GUESS, key)
      val keyType = probe.getType
      val id      = s"$knownHostName $keyType ${probe.getKey}"
      if acceptedOnce.contains(id) then HostKeyRepository.OK
      else
        val previous =
          if !results.contains(HostKeyRepository.CHANGED) then None
          else
            repos.iterator
              .flatMap(r => Option(r.getHostKey(knownHostName, keyType)).map(_.toSeq).getOrElse(Nil))
              .filter(k => k.getMarker == null || k.getMarker.isEmpty)
              .map(k => SftpSupport.sha256Fingerprint(Base64.getDecoder.decode(k.getKey)))
              .nextOption()
        val question = HostKeyQuestion(host, port, keyType, SftpSupport.sha256Fingerprint(key), previous)
        val decision =
          try interaction.trustHostKey(question)
          catch case NonFatal(_) => HostKeyDecision.Reject
        decision match
          case HostKeyDecision.AcceptOnce =>
            acceptedOnce.add(id)
            HostKeyRepository.OK
          case HostKeyDecision.AcceptAndRemember =>
            files.remember(knownHostName, keyType, key)
            acceptedOnce.add(id)
            HostKeyRepository.OK
          case HostKeyDecision.Reject =>
            rejected = true
            if previous.isDefined then HostKeyRepository.CHANGED else HostKeyRepository.NOT_INCLUDED

  // Keys are persisted by `check` itself; JSch never adds on its own with StrictHostKeyChecking=yes.
  override def add(hostkey: HostKey, ui: UserInfo): Unit = ()

  override def remove(host: String, `type`: String): Unit = ()

  override def remove(host: String, `type`: String, key: Array[Byte]): Unit = ()

  override def getKnownHostsRepositoryID: String = "jcommander-known-hosts"

  override def getHostKey: Array[HostKey] =
    files.repositories.flatMap(r => Option(r.getHostKey).map(_.toSeq).getOrElse(Nil)).toArray

  override def getHostKey(host: String, `type`: String): Array[HostKey] =
    files.repositories.flatMap(r => Option(r.getHostKey(host, `type`)).map(_.toSeq).getOrElse(Nil)).toArray
