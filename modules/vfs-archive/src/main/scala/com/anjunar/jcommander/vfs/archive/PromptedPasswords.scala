package com.anjunar.jcommander.vfs.archive

import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.{Cancel, VfsError, VfsException}
import com.anjunar.jcommander.spi.{Interaction, RemoteLogin, SecretKind, SecretRequest}

/** Passwords of the archive `name` that the user enters (at most [[RemoteLogin.MaxPrompts]] times in a
  * row). Those that were right are tried first the next time. Several threads that need one wait for
  * the same answer.
  */
private[archive] final class PromptedPasswords(name: String, interaction: Interaction) extends ArchivePasswords:
  private var known = Vector.empty[String]

  override def unlock[A](entry: Option[String])(attempt: String => Option[A])(using cancel: Cancel): A = synchronized {
    known.iterator.map(attempt).collectFirst { case Some(result) => result }.getOrElse(ask(entry)(attempt))
  }

  private def ask[A](entry: Option[String])(attempt: String => Option[A])(using cancel: Cancel): A =
    if !cancel.attended then throw ArchivePasswords.missing(entry)
    var asked  = 0
    var result = Option.empty[A]
    while result.isEmpty do
      cancel.check()
      if asked >= RemoteLogin.MaxPrompts then throw VfsException(VfsError.AuthFailed(RemoteLogin.rejected(SecretKind.Archive)))
      val answer =
        try interaction.askSecret(SecretRequest(name, "", name, SecretKind.Archive, failedBefore = asked > 0))
        catch case NonFatal(_) => None
      val password = answer.getOrElse(throw VfsException(VfsError.Cancelled)).secret
      asked += 1
      val text = new String(password)
      java.util.Arrays.fill(password, '\u0000')
      result = attempt(text)
      if result.isDefined then known = known :+ text
    result.get
