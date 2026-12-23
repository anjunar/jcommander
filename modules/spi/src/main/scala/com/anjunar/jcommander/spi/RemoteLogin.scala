package com.anjunar.jcommander.spi

import scala.util.control.NonFatal

import com.anjunar.jcommander.domain.{Cancel, VfsError, VfsException}

/** The secret of one remote connection (§4.4, §5.2): first the one that worked before on this connection, then the
  * password vault under `storeKey`, then the user (at most [[RemoteLogin.MaxPrompts]] times). A secret the user typed
  * goes into the vault only after the server accepted it and only when the user asked for it.
  */
final class RemoteLogin(
    endpoint: RemoteEndpoint,
    kind: SecretKind,
    storeKey: String,
    interaction: Interaction,
    secrets: SecretStore
):
  private var accepted: Option[Array[Char]] = None
  private var triedStore                    = false
  private var asks                          = 0

  /** The secret that worked last, for reconnecting without asking. */
  def remembered: Option[Array[Char]] = synchronized(accepted.map(_.clone()))

  /** Runs `attempt` with secrets until the server accepts one (`Some`); `None` from `attempt` means "rejected".
    * Other failures of `attempt` end the login as they are.
    */
  def login[A](attempt: Array[Char] => Option[A])(using cancel: Cancel): A = synchronized {
    var rejectedBefore = false
    var triedMemory    = false
    var result         = Option.empty[A]
    while result.isEmpty do
      cancel.check()
      val (secret, remember) =
        accepted.filter(_ => !triedMemory) match
          case Some(known) =>
            triedMemory = true
            known.clone() -> false
          case None =>
            triedMemory = true
            stored() match
              case Some(fromVault) => fromVault -> false
              case None            => ask(rejectedBefore)
      result = attempt(secret)
      if result.isDefined then
        accepted = Some(secret.clone())
        if remember && secrets.supported then
          try secrets.store(storeKey, secret.clone())
          catch case NonFatal(_) => ()
      else rejectedBefore = true
      java.util.Arrays.fill(secret, '\u0000')
    result.get
  }

  private def stored(): Option[Array[Char]] =
    if triedStore || !secrets.supported then None
    else
      triedStore = true
      try secrets.load(storeKey)
      catch case NonFatal(_) => None

  private def ask(rejectedBefore: Boolean)(using Cancel): (Array[Char], Boolean) =
    if asks >= RemoteLogin.MaxPrompts then throw VfsException(VfsError.AuthFailed(RemoteLogin.rejected(kind)))
    asks += 1
    val answer =
      try interaction.askSecret(SecretRequest(endpoint.id, endpoint.user, endpoint.host, kind, rejectedBefore))
      catch case NonFatal(_) => None
    answer match
      case Some(typed) => typed.secret.clone() -> typed.remember
      case None        => throw VfsException(VfsError.Cancelled)

object RemoteLogin:
  val MaxPrompts: Int = 3

  def rejected(kind: SecretKind): String = kind match
    case SecretKind.Password | SecretKind.Archive => "password rejected"
    case SecretKind.KeyPassphrase => "passphrase rejected"
    case SecretKind.AccessSecret  => "access key rejected"
