package com.anjunar.jcommander.vfs.sftp

import scala.util.Using

import com.anjunar.jcommander.domain.{RootRef, VfsPath}
import com.anjunar.jcommander.spi.{HostKeyDecision, VfsProvider}
import com.anjunar.jcommander.spi.testkit.VfsProviderContractSuite

final class SftpVfsContractSpec extends VfsProviderContractSuite:
  override protected def withProviderSandbox(run: (VfsProvider, RootRef, VfsPath) => Unit): Unit =
    Using.resource(new SftpFixture) { f =>
      f.interaction.nextHostKey = HostKeyDecision.AcceptOnce
      f.secrets.values("sftp:contract") = "secret"
      val root = f.passwordProfile("contract")
      run(f.provider(), root, VfsPath.Root)
    }
