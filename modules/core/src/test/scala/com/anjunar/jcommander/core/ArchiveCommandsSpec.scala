package com.anjunar.jcommander.core

import java.util.HexFormat

import org.scalatest.funsuite.AnyFunSuite

final class ArchiveCommandsSpec extends AnyFunSuite:
  test("the name decides the format of a new archive"):
    val formats = Seq("a.zip", "a.7z", "a.tar", "a.tar.gz", "a.TGZ", "A.RAR")
    assert(formats.forall(ArchiveCommands.emptyArchive(_).isDefined))
    assert(Seq("a", "a.iso", "a.tar.xz", "rar").forall(ArchiveCommands.emptyArchive(_).isEmpty))

  test("an empty RAR archive is what the writer in the rar module makes of one"):
    // RarWriterSpec compares with the same bytes.
    assert(HexFormat.of.formatHex(ArchiveCommands.EmptyRar) == "526172211a070100c51a3332030100001d77565103050400")
