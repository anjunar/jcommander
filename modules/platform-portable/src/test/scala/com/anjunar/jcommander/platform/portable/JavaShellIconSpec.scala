package com.anjunar.jcommander.platform.portable

import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

class JavaShellIconSpec extends AnyFunSuite:
  private val windows = System.getProperty("os.name", "").startsWith("Windows")

  test("the shell's icons come through the JDK for files by name, real files and folders"):
    assume(windows, "The shell's icons are Windows only")
    val icons = new JavaShellIconService
    def visible(icon: Option[com.anjunar.jcommander.spi.IconImage]): Boolean =
      icon.exists(image => image.width == 32 && image.argb.exists(pixel => (pixel >>> 24) != 0))
    assert(icons.probe().isAvailable)
    assert(visible(icons.iconFor(None, "notes.txt", directory = false, 32)))
    assert(visible(icons.iconFor(None, "folder", directory = true, 32)))
    val program = Files.createTempFile("jcommander-icon", ".exe")
    try assert(visible(icons.iconFor(Some(program), program.getFileName.toString, directory = false, 32)))
    finally Files.deleteIfExists(program)
