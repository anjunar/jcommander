package com.anjunar.jcommander.app

import java.nio.file.{Files, Paths}
import java.util.Comparator

import org.scalatest.funsuite.AnyFunSuite

final class SmokeTestSpec extends AnyFunSuite:
  test("the smoke test of a delivered build lists a folder and copies a file without a window"):
    val folder = Files.createTempDirectory("jcommander-smoke-spec")
    try
      assert(SmokeTest.run(folder) == 0)
      assert(Files.readString(folder.resolve("smoke-target/smoke-source.txt")) == "JCommander smoke test")
    finally Files.walk(folder).sorted(Comparator.reverseOrder()).forEach(Files.deleteIfExists(_))

  test("--smoke-test selects the mode, everything else starts the window"):
    assert(SmokeTest.folderOf(Array("--smoke-test", "x")).contains(Paths.get("x")))
    assert(SmokeTest.folderOf(Array("--portable")).isEmpty)
    assert(SmokeTest.folderOf(Array.empty).isEmpty)

  test("the Linux menu entry names the window class that JavaFX takes from the application class"):
    val name = System.getProperty("jcommander.linuxWindowClass")
    assert(classOf[javafx.application.Application].isAssignableFrom(Class.forName(name)))
