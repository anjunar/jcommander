package com.anjunar.jcommander.spi.testkit

import com.anjunar.jcommander.domain.{RootRef, VfsPath}
import com.anjunar.jcommander.spi.VfsProvider

final class MemoryVfsContractSpec extends VfsProviderContractSuite:
  override protected def withProviderSandbox(run: (VfsProvider, RootRef, VfsPath) => Unit): Unit =
    val mem  = new MemoryVfsProvider(scheme = "file", batchSize = 2)
    val base = VfsPath(Seq("sandbox"))
    mem.putDirectory(base)
    run(mem, RootRef.Local, base)
