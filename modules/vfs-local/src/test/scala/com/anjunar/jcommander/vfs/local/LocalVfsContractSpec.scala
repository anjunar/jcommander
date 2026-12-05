package com.anjunar.jcommander.vfs.local

import java.nio.file.Files

import com.anjunar.jcommander.domain.{Location, RootRef, VfsPath}
import com.anjunar.jcommander.spi.VfsProvider
import com.anjunar.jcommander.spi.testkit.VfsProviderContractSuite

final class LocalVfsContractSpec extends VfsProviderContractSuite:
  override protected def withProviderSandbox(run: (VfsProvider, RootRef, VfsPath) => Unit): Unit =
    val tempRoot = Files.createTempDirectory("jcommander-localvfs-contract")
    try
      val loc = Location.fromLocalPath(tempRoot)
      run(new LocalVfsProvider, RootRef.Local, loc.path)
    finally
      Files.walk(tempRoot).sorted(java.util.Comparator.reverseOrder()).forEach(Files.deleteIfExists(_))
