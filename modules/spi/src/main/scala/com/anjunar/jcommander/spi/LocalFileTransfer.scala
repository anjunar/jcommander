package com.anjunar.jcommander.spi

import java.nio.file.Path

import com.anjunar.jcommander.domain.{VfsError, VfsException}
import com.anjunar.scalaee.reflection.annotation.reflect

/** Optional local transfer primitives. The common engine owns traversal, conflicts and publication. */
@reflect
trait LocalFileTransfer extends PlatformBackend:
  def accelerated: Boolean

  /** Copies a regular file into an unused path inside a private staging directory. */
  def copyToNew(source: Path, staged: Path, reportBytes: Long => Unit, control: OperationControl): Long =
    throw VfsException(VfsError.Unsupported("native copy"))

  /** Moves without replacing an existing entry. Returns false if the devices differ. */
  def moveOnDevice(source: Path, target: Path): Boolean =
    throw VfsException(VfsError.Unsupported("native move"))

  /** Removes the staged file, if present, after the copy has stopped. */
  def discardCopy(staged: Path): Unit =
    throw VfsException(VfsError.Unsupported("native copy cleanup"))
