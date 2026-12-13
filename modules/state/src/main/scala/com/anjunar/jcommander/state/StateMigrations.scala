package com.anjunar.jcommander.state

import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.json.Json

/** Version 1 → 2 (2026-12-08): the file list shows the operating system's icons by default. A session saved before
  * kept the old default `"theme"`, which nobody had chosen: it becomes `"system"`. Where the system has no icons, the
  * design's line icons still stand in (§5.2). A later choice of `"theme"` in the settings stays.
  */
@ApplicationScoped
class SystemIconsByDefault extends StateMigration:
  override def fromVersion: Int = 1

  override def migrate(tree: Json.Obj): Json.Obj =
    StateMigrations.update(tree, Seq("settings", "panels", "iconStyle")) {
      case Some(Json.Str("theme")) => Some(Json.Str("system"))
      case other                   => other
    }

object StateMigrations:
  /** Changes the value at `path` (object keys): `None` removes it, a new key is appended. Missing objects on the way
    * leave the tree as it is.
    */
  def update(tree: Json.Obj, path: Seq[String])(change: Option[Json] => Option[Json]): Json.Obj =
    path match
      case Seq() => tree
      case Seq(last) =>
        change(tree.get(last)) match
          case Some(value) =>
            if tree.contains(last) then new Json.Obj(tree.fields.map((k, v) => if k == last then k -> value else k -> v))
            else new Json.Obj(tree.fields :+ (last -> value))
          case None => new Json.Obj(tree.fields.filterNot(_._1 == last))
      case head +: rest =>
        tree.get(head) match
          case Some(child: Json.Obj) =>
            val next = update(child, rest)(change)
            new Json.Obj(tree.fields.map((k, v) => if k == head then k -> next else k -> v))
          case _ => tree

/** Version 2 → 3 (2026-12-08): `settings.tools` holds the user's own tools (Tools menu, command palette, own keys).
  * A file before it has none: the list starts empty, so the file says so.
  */
@ApplicationScoped
class CustomToolsAdded extends StateMigration:
  override def fromVersion: Int = 2

  override def migrate(tree: Json.Obj): Json.Obj =
    StateMigrations.update(tree, Seq("settings", "tools")) {
      case None  => Some(Json.Arr(Vector.empty))
      case other => other
    }

/** Version 3 → 4 (2026-12-08): a saved server has a protocol (`sftp`, `webdav`, `smb`, `s3`), HTTPS for WebDAV and S3
  * (`tls`) and the region of S3. Servers saved before were all SFTP: the file says so.
  */
@ApplicationScoped
class RemoteProtocolsAdded extends StateMigration:
  override def fromVersion: Int = 3

  override def migrate(tree: Json.Obj): Json.Obj =
    StateMigrations.update(tree, Seq("remotes")) {
      case Some(Json.Arr(remotes)) =>
        Some(Json.Arr(remotes.map {
          case remote: Json.Obj =>
            val defaults = Seq("protocol" -> Json.Str("sftp"), "tls" -> Json.Bool(true), "region" -> Json.Str(""))
            defaults.foldLeft(remote) { case (obj, (key, value)) =>
              StateMigrations.update(obj, Seq(key)) {
                case None  => Some(value)
                case other => other
              }
            }
          case other => other
        }))
      case other => other
    }
