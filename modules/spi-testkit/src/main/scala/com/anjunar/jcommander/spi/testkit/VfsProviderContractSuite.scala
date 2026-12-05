package com.anjunar.jcommander.spi.testkit

import java.nio.charset.StandardCharsets.UTF_8
import scala.util.Using

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*

/** Reusable contract test suite that every writable `VfsProvider` implementation must pass (§14). */
abstract class VfsProviderContractSuite extends AnyFunSuite:

  protected def withProviderSandbox(run: (VfsProvider, RootRef, VfsPath) => Unit): Unit

  test("Contract: createDirectory, write, stat, list in batches, rename, delete, and error mapping"):
    withProviderSandbox { (provider, rootRef, baseDir) =>
      given Cancel = Cancel.Uncancelled
      Using.resource(provider.open(rootRef)) { session =>
        val subDir = baseDir / "alpha"
        session.createDirectory(subDir)

        val fileA = subDir / "hello.txt"
        Using.resource(session.write(fileA, WriteMode.CreateNew)) { ch =>
          ch.writeAll("Hallo Welt".getBytes(UTF_8))
        }

        val dupErr = intercept[VfsException] {
          Using.resource(session.write(fileA, WriteMode.CreateNew)) { ch =>
            ch.writeAll("x".getBytes(UTF_8))
          }
        }
        assert(dupErr.error.isInstanceOf[VfsError.AlreadyExists])

        val info = session.stat(fileA)
        assert(info.name == "hello.txt")
        assert(info.kind == EntryKind.File)
        assert(info.size.contains("Hallo Welt".getBytes(UTF_8).length.toLong))

        val readBack = Using.resource(session.read(fileA)) { ch =>
          new String(ch.readAllBytes(1024), UTF_8)
        }
        assert(readBack == "Hallo Welt")

        val fileB = subDir / "renamed.txt"
        session.rename(fileA, fileB)

        val listed = session.list(subDir).flatten.toVector
        assert(listed.map(_.name) == Vector("renamed.txt"))

        val nonEmptyErr = intercept[VfsException] {
          session.delete(subDir)
        }
        assert(nonEmptyErr.error.isInstanceOf[VfsError.DirectoryNotEmpty])

        session.delete(fileB)
        session.delete(subDir)

        val missingErr = intercept[VfsException] {
          session.stat(subDir)
        }
        assert(missingErr.error.isInstanceOf[VfsError.NotFound])
      }
    }

  test("Contract: operations honor pre-cancelled CancelToken"):
    withProviderSandbox { (provider, rootRef, baseDir) =>
      val token = new CancelToken
      token.cancel()
      given Cancel = token
      val cancelled = intercept[VfsException] {
        Using.resource(provider.open(rootRef)) { session =>
          session.list(baseDir).toVector
        }
      }
      assert(cancelled.error == VfsError.Cancelled)
    }
