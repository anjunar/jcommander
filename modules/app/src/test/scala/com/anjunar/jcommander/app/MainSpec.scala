package com.anjunar.jcommander.app

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.spi.Os

final class MainSpec extends AnyFunSuite:
  test("the own window frame is only turned on where the system still draws around it"):
    assert(Main.ownWindowFrame(null, Os.Windows))
    assert(Main.ownWindowFrame(null, Os.MacOs))
    assert(!Main.ownWindowFrame(null, Os.Linux), "Linux keeps the window manager's decoration")
    assert(!Main.ownWindowFrame(null, Os.Any))
    assert(!Main.ownWindowFrame("false", Os.Windows))
    assert(!Main.ownWindowFrame("true", Os.Linux), "an explicit choice is left as it is")
