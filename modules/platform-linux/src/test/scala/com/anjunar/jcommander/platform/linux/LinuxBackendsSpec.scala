package com.anjunar.jcommander.platform.linux

import java.awt.image.BufferedImage
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.time.LocalDateTime
import java.util.Comparator
import javax.imageio.ImageIO
import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.{VfsError, VfsException, VolumeKind}
import com.anjunar.jcommander.spi.{ElevatedOperation, TaskbarState}

final class LinuxBackendsSpec extends AnyFunSuite:

  private def withTempDir[A](body: Path => A): A =
    val dir = Files.createTempDirectory("jc-linux")
    try body(dir)
    finally Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(Files.deleteIfExists(_))

  test("the mount table is unescaped and reduced to the volumes a user browses"):
    val table =
      """sysfs /sys sysfs rw,nosuid 0 0
        |proc /proc proc rw 0 0
        |/dev/nvme0n1p2 / ext4 rw,relatime 0 0
        |/dev/nvme0n1p1 /boot/efi vfat rw 0 0
        |tmpfs /run tmpfs rw 0 0
        |/dev/sda1 /run/media/anna/USB\040Stick vfat rw 0 0
        |/dev/sr0 /media/cdrom iso9660 ro 0 0
        |/dev/sdb1 /data xfs rw 0 0
        |nas:/export /srv/nas nfs4 rw 0 0
        |/dev/loop3 /snap/core/123 squashfs ro 0 0
        |portal /run/user/1000/doc fuse.portal rw 0 0
        |""".stripMargin
    val mounts = MountTable.userVisible(MountTable.parse(table))
    assert(mounts.map(_.mountPoint) == Vector("/", "/run/media/anna/USB Stick", "/media/cdrom", "/data", "/srv/nas"))
    assert(mounts.map(MountTable.kindOf) ==
      Vector(VolumeKind.Fixed, VolumeKind.Removable, VolumeKind.Optical, VolumeKind.Fixed, VolumeKind.Network))
    assert(mounts.map(MountTable.labelOf) == Vector("", "USB Stick", "cdrom", "data", "nas"))
    assert(MountTable.unescape("a\\011b\\134c\\012") == "a\tb\\c\n")
    assert(MountTable.unescape("trailing\\04") == "trailing\\04")

  test("the freedesktop trash records the origin and never overwrites an earlier entry"):
    withTempDir { dir =>
      val home  = dir.resolve("home")
      val trash = home.resolve(".local/share/Trash")
      val docs  = Files.createDirectories(home.resolve("Dokumente"))
      val time  = LocalDateTime.of(2026, 12, 5, 14, 30, 7, 999)
      val service = new FreedesktopTrash(trash, () => None, () => time)

      val first = Files.writeString(docs.resolve("Bericht 1.pdf"), "eins")
      val firstTarget = service.trash(first)
      val second = Files.writeString(docs.resolve("Bericht 1.pdf"), "zwei")
      val secondTarget = service.trash(second)

      assert(!Files.exists(first))
      assert(firstTarget == trash.resolve("files/Bericht 1.pdf"))
      assert(secondTarget == trash.resolve("files/Bericht 1.2.pdf"))
      assert(Files.readString(secondTarget) == "zwei")
      val info = Files.readString(trash.resolve("info/Bericht 1.2.pdf.trashinfo"), UTF_8)
      val encoded = FreedesktopTrash.encodePath(docs.resolve("Bericht 1.pdf").toAbsolutePath.normalize().toString)
      assert(info == s"[Trash Info]\nPath=$encoded\nDeletionDate=2026-12-05T14:30:07\n")

      val folder = Files.createDirectories(docs.resolve("Ordner"))
      Files.writeString(folder.resolve("innen.txt"), "x")
      service.trash(folder)
      assert(Files.readString(trash.resolve("files/Ordner/innen.txt")) == "x")
      assert(intercept[VfsException](service.trash(folder)).error.isInstanceOf[VfsError.NotFound])
    }

  test("the freedesktop trash puts the newest entry of a place back, with its folder, and keeps what stands there"):
    withTempDir { dir =>
      val home  = dir.resolve("home")
      val trash = home.resolve(".local/share/Trash")
      val docs  = Files.createDirectories(home.resolve("Dokumente 100%"))
      var time  = LocalDateTime.of(2026, 12, 8, 9, 0, 0)
      val service = new FreedesktopTrash(trash, () => None, () => time)
      val place = docs.resolve("Größe.txt")

      Files.writeString(place, "alt")
      service.trash(place)
      time = time.plusMinutes(5)
      val undoPoint = time.plusNanos(700_000_000) // the trash records whole seconds
      Files.writeString(place, "neu")
      service.trash(place)
      Files.delete(docs)

      assert(!service.restore(place, undoPoint.plusSeconds(10)))
      assert(service.restore(place, undoPoint))
      assert(Files.readString(place) == "neu")
      assert(!Files.exists(trash.resolve("info/Größe.2.txt.trashinfo")))
      assert(!service.restore(place, undoPoint))
      val older = time.minusMinutes(6)
      assert(intercept[VfsException](service.restore(place, older)).error.isInstanceOf[VfsError.AlreadyExists])
      Files.delete(place)
      assert(service.restore(place, older))
      assert(Files.readString(place) == "alt")
      assert(FreedesktopTrash.decodePath(FreedesktopTrash.encodePath("/home/anna/Größe 100%.txt")) == "/home/anna/Größe 100%.txt")
      assert(FreedesktopTrash.decodePath("/a%2/b%zz") == "/a%2/b%zz")
    }

  test("trash names and paths follow the specification"):
    assert(FreedesktopTrash.candidate("a.tar", 3) == "a.3.tar")
    assert(FreedesktopTrash.candidate(".bashrc", 2) == ".bashrc.2")
    assert(FreedesktopTrash.candidate("README", 2) == "README.2")
    assert(FreedesktopTrash.encodePath("/home/anna/Größe 100%.txt") == "/home/anna/Gr%C3%B6%C3%9Fe%20100%25.txt")

  test("the GNOME clipboard format round-trips copy and cut"):
    val paths = Vector(Paths.get("/home/anna/a b.txt"), Paths.get("/tmp/ü"))
    val cut = GnomeFileClipboard.encode(paths, move = true)
    assert(cut.linesIterator.next() == "cut")
    assert(GnomeFileClipboard.decode(cut).map(_._2).contains(true))
    assert(GnomeFileClipboard.decode(GnomeFileClipboard.encode(paths, move = false)).map(_._2).contains(false))
    assert(GnomeFileClipboard.decode("hello world").isEmpty)
    assert(GnomeFileClipboard.decode("copy\n").isEmpty)

  test("elevated operations become plain coreutils calls with options before the paths"):
    val a = Paths.get("/srv/a")
    val dir = Paths.get("/srv/ziel")
    assert(PkexecCommands.of(ElevatedOperation.Copy(Vector(a), dir)) == Seq("cp", "-a", "-f", "-t", dir.toString, "--", a.toString))
    assert(PkexecCommands.of(ElevatedOperation.Delete(Vector(a))).take(5) == Seq("rm", "-r", "-f", "--one-file-system", "--"))
    assert(PkexecCommands.of(ElevatedOperation.Rename(a, "b")) == Seq("mv", "-f", "-T", "--", a.toString, a.resolveSibling("b").toString))
    assert(intercept[VfsException](PkexecCommands.of(ElevatedOperation.Rename(a, "x/y"))).error == VfsError.InvalidName("x/y"))
    assert(intercept[VfsException](PkexecCommands.check(126, "", ElevatedOperation.Delete(Vector(a)))).error.isInstanceOf[VfsError.AccessDenied])
    assert(intercept[VfsException](PkexecCommands.check(1, "rm: busy\n", ElevatedOperation.Delete(Vector(a)))).error == VfsError.IoFailure("rm: busy"))
    PkexecCommands.check(0, "", ElevatedOperation.Delete(Vector(a)))

  test("the embedded terminal starts the shell under script with the panel's size"):
    val command = LinuxTerminals.scriptCommand("/bin/my shell's", 120, 30)
    assert(command.head == "script" && command.last == "/dev/null")
    assert(command.contains("stty cols 120 rows 30 2>/dev/null; exec '/bin/my shell'\\''s' -i"))
    val dir = Paths.get("/home/anna")
    assert(LinuxTerminals.external(dir, Set("konsole")).contains(Seq("konsole", "--workdir", dir.toString)))
    assert(LinuxTerminals.external(dir, _ => false).isEmpty)

  test("launcher progress is sent as a Unity LauncherEntry signal"):
    val command = LauncherEntryIntegration.command("jcommander.desktop", TaskbarState.Normal, 25, 100)
    assert(command.contains("application://jcommander.desktop"))
    assert(command.last == "{'progress': <0.2500>, 'progress-visible': <true>, 'urgent': <false>}")
    assert(LauncherEntryIntegration.command("x.desktop", TaskbarState.None, 0, 0).last.contains("'progress-visible': <false>"))

  test("icon themes are searched along Inherits and fall back to hicolor"):
    withTempDir { dir =>
      def png(path: Path, size: Int): Unit =
        Files.createDirectories(path.getParent)
        ImageIO.write(new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB), "png", path.toFile)
      val icons = dir.resolve("icons")
      Files.createDirectories(icons.resolve("Mine"))
      Files.writeString(icons.resolve("Mine/index.theme"), "[Icon Theme]\nName=Mine\nInherits=Base\n")
      png(icons.resolve("Base/16x16/places/folder.png"), 16)
      png(icons.resolve("hicolor/32x32/mimetypes/text-x-generic.png"), 32)
      png(icons.resolve("Mine/16x16/mimetypes/application-pdf.png"), 16)

      val themes = new IconThemes(Seq(icons), "Mine")
      assert(themes.chain == Seq("Mine", "Base", "hicolor"))
      assert(themes.find(Seq("folder"), 16).contains(icons.resolve("Base/16x16/places/folder.png")))
      val pdf = IconThemes.namesFor(Some("application/pdf"), directory = false, executable = false)
      assert(themes.find(pdf, 16).contains(icons.resolve("Mine/16x16/mimetypes/application-pdf.png")))
      val text = IconThemes.namesFor(IconThemes.mimeByExtension("notes.txt"), directory = false, executable = false)
      val found = themes.find(text, 16).get
      assert(found == icons.resolve("hicolor/32x32/mimetypes/text-x-generic.png"))
      val image = IconThemeService.load(found, 16).get
      assert(image.width == 16 && image.argb.length == 256)
    }

  test("SVG icons of a theme are found after its PNGs and drawn at the asked size"):
    withTempDir { dir =>
      val icons = dir.resolve("icons")
      def svg(path: Path): Unit =
        Files.createDirectories(path.getParent)
        Files.writeString(path,
          """<svg xmlns="http://www.w3.org/2000/svg" width="64" height="64"><rect width="64" height="64" fill="#3366cc"/></svg>""")
      svg(icons.resolve("Modern/scalable/mimetypes/application-pdf.svg"))
      svg(icons.resolve("Modern/scalable/places/folder.svg"))
      Files.createDirectories(icons.resolve("Modern/16x16/places"))
      ImageIO.write(new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), "png", icons.resolve("Modern/16x16/places/folder.png").toFile)

      val themes = new IconThemes(Seq(icons), "Modern")
      assert(themes.find(Seq("folder"), 16).contains(icons.resolve("Modern/16x16/places/folder.png")))
      val pdf = themes.find(IconThemes.namesFor(Some("application/pdf"), directory = false, executable = false), 32).get
      assert(pdf == icons.resolve("Modern/scalable/mimetypes/application-pdf.svg"))
      val image = IconThemeService.load(pdf, 32).get
      assert(image.width == 32 && image.argb.length == 32 * 32)
      assert(image.argb(16 * 32 + 16) == 0xff3366cc)
    }
