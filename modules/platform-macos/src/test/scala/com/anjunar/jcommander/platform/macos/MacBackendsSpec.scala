package com.anjunar.jcommander.platform.macos

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.util.Comparator

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.{VfsError, VfsException, VolumeKind}
import com.anjunar.jcommander.spi.{ElevatedOperation, TaskbarState}

final class MacBackendsSpec extends AnyFunSuite:

  test("volume kinds come from the file system type"):
    assert(MacVolumes.kindOf("apfs", isRoot = true) == VolumeKind.Fixed)
    assert(MacVolumes.kindOf("apfs", isRoot = false) == VolumeKind.Removable)
    assert(MacVolumes.kindOf("smbfs", isRoot = false) == VolumeKind.Network)
    assert(MacVolumes.kindOf("cd9660", isRoot = false) == VolumeKind.Optical)

  test("/Volumes lists mounted volumes; the boot volume's link only names /"):
    val dir = Files.createTempDirectory("jc-volumes")
    try
      Files.createDirectory(dir.resolve("Backup"))
      Files.createDirectory(dir.resolve("USB Stick"))
      val scanned = MacVolumes.scan(dir)
      assert(scanned.head._1 == Paths.get("/"))
      assert(scanned.tail.map(_._2) == Vector("Backup", "USB Stick"))
      assert(MacVolumes.scan(dir.resolve("missing")) == Vector(Paths.get("/") -> ""))
    finally Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(Files.deleteIfExists(_))

  test("administrator commands are quoted for the shell and for AppleScript"):
    val source = Paths.get("/Users/anna/it's here")
    val command = MacElevation.command(ElevatedOperation.Delete(Vector(source)))
    assert(command == Seq("/bin/rm", "-R", "-f", "-x", "--", source.toString))
    val script = MacScripts.administrator(Seq("/bin/rm", "--", "/Users/anna/it's \"here\""))
    assert(script == "do shell script \"'/bin/rm' '--' '/Users/anna/it'\\\\''s \\\"here\\\"'\" with administrator privileges")
    assert(MacElevation.command(ElevatedOperation.Copy(Vector(source), Paths.get("/Ziel"))).last == Paths.get("/Ziel").toString)
    assert(intercept[VfsException](MacElevation.command(ElevatedOperation.Rename(source, "a/b"))).error == VfsError.InvalidName("a/b"))
    assert(intercept[VfsException](MacElevation.check(1, "execution error: User canceled. (-128)", ElevatedOperation.Delete(Vector(source))))
      .error.isInstanceOf[VfsError.AccessDenied])
    MacElevation.check(0, "", ElevatedOperation.Delete(Vector(source)))

  test("the keychain line carries the secret as hex only"):
    val line = new String(Keychain.addCommand("sftp:nas", "pä\"ss".toCharArray), UTF_8)
    assert(line == "add-generic-password -U -a \"sftp:nas\" -s \"JCommander\" -X 70c3a4227373\n")
    assert(intercept[VfsException](Keychain.addCommand("bad\"key", Array('x'))).error.isInstanceOf[VfsError.InvalidName])

  test("the embedded terminal runs the shell under BSD script"):
    val command = MacTerminal.scriptCommand("/bin/zsh", 100, 40)
    assert(command.take(3) == Seq("/usr/bin/script", "-q", "/dev/null"))
    assert(command.last == "stty cols 100 rows 40 2>/dev/null; exec '/bin/zsh' -i")

  test("Dock progress in percent, hidden without jobs"):
    assert(Dock.percent(TaskbarState.None, 0, 0) == -1)
    assert(Dock.percent(TaskbarState.Normal, 1, 4) == 25)
    assert(Dock.percent(TaskbarState.Normal, 9, 0) == 0)
    assert(Dock.percent(TaskbarState.Error, 200, 100) == 100)

  test("an icon is drawn into its square in proportion; extensions are read case-insensitively"):
    val wide = new javax.swing.ImageIcon({
      val image = new java.awt.image.BufferedImage(64, 32, java.awt.image.BufferedImage.TYPE_INT_ARGB)
      val g = image.createGraphics()
      g.setColor(java.awt.Color.RED)
      g.fillRect(0, 0, 64, 32)
      g.dispose()
      image
    })
    val drawn = MacIconService.render(Some(wide), 16).get
    assert(drawn.width == 16 && drawn.argb.length == 256)
    assert(drawn.argb(8 * 16 + 8) == 0xffff0000)   // centre: the icon
    assert((drawn.argb(0) >>> 24) == 0)              // top left: transparent margin
    assert(MacIconService.render(None, 16).isEmpty)
    assert(MacIconService.extension("Preview.APP") == "app")
    assert(MacIconService.extension(".hidden") == "")

  test("the Finder's icons come for files by name, folders and bundles (macOS only)"):
    assume(System.getProperty("os.name", "").startsWith("Mac"), "The Finder's icons are macOS only")
    val icons = new MacIconService
    assume(icons.probe().isAvailable, "No Aqua look and feel in this JVM")
    def visible(icon: Option[com.anjunar.jcommander.spi.IconImage]) =
      icon.exists(image => image.argb.exists(pixel => (pixel >>> 24) != 0))
    assert(visible(icons.iconFor(None, "notes.txt", directory = false, 32)))
    assert(visible(icons.iconFor(None, "Documents", directory = true, 32)))
    val bundle = Paths.get("/System/Applications/Calculator.app")
    if Files.isDirectory(bundle) then assert(visible(icons.iconFor(Some(bundle), "Calculator.app", directory = true, 32)))
