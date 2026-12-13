package com.anjunar.jcommander.vfs.archive

import java.nio.file.Files

import com.anjunar.jcommander.domain.{RootRef, VfsPath}
import com.anjunar.jcommander.spi.VfsProvider
import com.anjunar.jcommander.spi.testkit.VfsProviderContractSuite

/** The writable ZIP session against the shared provider contract (§14). */
final class ArchiveZipContractSpec extends VfsProviderContractSuite:
  override protected def withProviderSandbox(run: (VfsProvider, RootRef, VfsPath) => Unit): Unit =
    ArchiveTestSupport.withTempDir { dir =>
      val f    = ArchiveTestSupport.fixture(dir)
      val file = Files.write(dir.resolve("contract.zip"), Array[Byte]('P', 'K', 5, 6) ++ Array.fill[Byte](18)(0))
      run(f.provider, f.root(file), VfsPath.Root)
    }
