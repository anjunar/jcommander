package com.anjunar.jcommander.platform.portable

import java.nio.file.StandardWatchEventKinds.{ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY, OVERFLOW}
import java.nio.file.{Path, WatchKey}
import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters.*
import scala.util.Using

import com.anjunar.jcommander.domain.{Cancel, Location}
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped

@Candidate
@Backend(id = "portable", os = Os.Any, priority = 100, native = false)
@ApplicationScoped
class NioDirectoryWatcher extends DirectoryWatcher:
  override def watch(directory: Location)(onChange: () => Unit)(using cancel: Cancel): Unit =
    Location.toLocalPath(directory).foreach { path =>
      cancel.check()
      Using.resource(path.getFileSystem.newWatchService()) { watchService =>
        val registration = path.register(watchService, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY)
        var firstChange = 0L
        while registration.isValid && !cancel.isCancelled do
          val key = watchService.poll(if firstChange != 0L then 80 else 250, TimeUnit.MILLISECONDS)
          val now = System.nanoTime()
          if key != null then
            if collectChanges(key) && firstChange == 0L then firstChange = now
            key.reset()
          if firstChange != 0L && (key == null || now - firstChange >= 300_000_000L) then
            onChange()
            firstChange = 0L
        if firstChange != 0L && !cancel.isCancelled then onChange()
      }
    }

  private def collectChanges(key: WatchKey): Boolean =
    key.pollEvents().asScala.exists { event =>
      if event.kind() == OVERFLOW then true
      else
        val name = event.context().asInstanceOf[Path].getFileName.toString
        !(name.startsWith(".jcommander-") && name.endsWith(".part"))
    }
