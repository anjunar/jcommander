package com.anjunar.jcommander.core

import java.nio.file.{FileSystems, Files}
import java.nio.file.attribute.PosixFilePermissions
import java.util.Locale

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*

final class EntryPropertiesReaderSpec extends AnyFunSuite:
  private def posix = FileSystems.getDefault.supportedFileAttributeViews.contains("posix")

  test("a local file shows owner, group, times and permissions, which can be changed"):
    assume(posix, "a POSIX file system is needed")
    val dir = Files.createTempDirectory("jc-properties")
    val file = Files.writeString(dir.resolve("notes.txt"), "hello")
    try
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"))
      val item = Item(Location.fromLocalPath(file), Entry("notes.txt", EntryKind.File, Some(5L), None))
      val properties = EntryPropertiesReader.read(item, Some(file), Locale.ENGLISH)
      val ids = properties.facts.map(_._1)
      assert(Seq("name", "folder", "type", "size", "modified", "owner", "group", "permissions").forall(ids.contains), ids)
      assert(properties.facts.toMap.apply("permissions") == Message.of("text.literal", "text" -> "rw-r----- (640)"))
      assert(properties.permissions.contains("rw-r-----"))
      EntryPropertiesReader.setPermissions(file, "rwxr-x---")
      assert(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)) == "rwxr-x---")
      assert(scala.util.Try(EntryPropertiesReader.setPermissions(file, "777")).isFailure)
    finally
      Files.deleteIfExists(file)
      Files.deleteIfExists(dir)

  test("a folder shows what it holds; a remote entry only what its listing knows"):
    val dir = Files.createTempDirectory("jc-properties")
    val inner = Files.createDirectory(dir.resolve("inner"))
    val file = Files.writeString(dir.resolve("a.txt"), "a")
    try
      val folder = Item(Location.fromLocalPath(dir), Entry(dir.getFileName.toString, EntryKind.Directory, None, None))
      val facts = EntryPropertiesReader.read(folder, Some(dir), Locale.ENGLISH).facts.toMap
      assert(facts("contents") == Message.of("info.contents", "files" -> 1L, "folders" -> 1L))
      val remote = Item(Location.fromLocalPath(file), Entry("a.txt", EntryKind.File, Some(2048L), None))
      val properties = EntryPropertiesReader.read(remote, None, Locale.ENGLISH)
      assert(properties.permissions.isEmpty)
      assert(properties.facts.toMap.apply("size") == Message.of("text.literal", "text" -> "2 KB (2,048 B)"))
    finally Seq(file, inner, dir).foreach(Files.deleteIfExists)

  test("permissions in octal"):
    assert(EntryPropertiesReader.octal("rwxr-xr-x") == "755")
    assert(EntryPropertiesReader.octal("rw-------") == "600")
