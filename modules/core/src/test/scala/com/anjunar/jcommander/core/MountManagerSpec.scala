package com.anjunar.jcommander.core

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}

import org.scalatest.funsuite.AnyFunSuite

import com.anjunar.jcommander.domain.*
import com.anjunar.jcommander.spi.*
import com.anjunar.scalaee.cdi.context.ApplicationScoped
import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.reflection.Reflection

/** Sessions whose opening takes until `release`, as when the user is asked for a password. */
@ApplicationScoped
class SlowOpeningProvider extends VfsProvider:
  override val scheme: String = "slow-open"
  override def open(root: RootRef)(using Cancel): VfsSession =
    root match
      case RootRef.Remote(_, "waits" | "fails") =>
        MountFixture.opened.incrementAndGet()
        MountFixture.entered.countDown()
        require(MountFixture.release.await(5, TimeUnit.SECONDS))
        if root == MountFixture.root("fails") then throw VfsException(VfsError.Cancelled)
      case _ => ()
    new VfsSession:
      private def unsupported: Nothing = throw VfsException(VfsError.Unsupported("slow-open"))
      override def capabilities: Set[VfsCapability]                                  = Set.empty
      override def list(dir: VfsPath)(using Cancel): Iterator[Seq[Entry]]            = Iterator.empty
      override def stat(path: VfsPath)(using Cancel): Entry                          = unsupported
      override def read(path: VfsPath)(using Cancel): ReadChannel                    = unsupported
      override def write(path: VfsPath, mode: WriteMode)(using Cancel): WriteChannel = unsupported
      override def createDirectory(path: VfsPath)(using Cancel): Unit                = unsupported
      override def rename(from: VfsPath, to: VfsPath)(using Cancel): Unit            = unsupported
      override def delete(path: VfsPath)(using Cancel): Unit                         = unsupported
      override def localPath(path: VfsPath): Option[java.nio.file.Path]              = None
      override def close(): Unit                                                     = ()

object MountFixture:
  val opened                  = new AtomicInteger
  var entered: CountDownLatch = new CountDownLatch(1)
  var release: CountDownLatch = new CountDownLatch(1)

  def root(id: String): RootRef = RootRef.Remote("slow-open", id)

  def reset(): Unit =
    opened.set(0)
    entered = new CountDownLatch(1)
    release = new CountDownLatch(1)

final class MountManagerSpec extends AnyFunSuite:
  given Cancel           = Cancel.Uncancelled
  given ExecutionContext = ExecutionContext.global

  private def withMounts(body: MountManager => Unit): Unit =
    MountFixture.reset()
    CdiTestKit.of(Reflection.of[DefaultMountManager], Reflection.of[SlowOpeningProvider]).run { container =>
      val mounts = container.select[MountManager].get
      try body(mounts)
      finally
        MountFixture.release.countDown()
        mounts.close()
    }

  private def start[A](body: => A): Future[A] = Future(scala.concurrent.blocking(body))

  test("while one root is opened, others can be used, and those who want the same one share it"):
    withMounts { mounts =>
      val first = start(mounts.withSession(MountFixture.root("waits"))(identity))
      assert(MountFixture.entered.await(5, TimeUnit.SECONDS))
      val second = start(mounts.withSession(MountFixture.root("waits"))(identity))
      Await.result(start(mounts.withSession(MountFixture.root("other"))(_ => ())), 5.seconds)
      assert(!first.isCompleted && !second.isCompleted)
      MountFixture.release.countDown()
      assert(Await.result(first, 5.seconds) eq Await.result(second, 5.seconds))
      assert(MountFixture.opened.get == 1)
    }

  test("a failure to open reaches everyone who waits, and the next one tries again"):
    withMounts { mounts =>
      def open() = start(mounts.withSession(MountFixture.root("fails"))(_ => ()))
      val first = open()
      assert(MountFixture.entered.await(5, TimeUnit.SECONDS))
      val second = open()
      Thread.sleep(300)
      MountFixture.release.countDown()
      Seq(first, second).foreach { f =>
        assert(intercept[VfsException](Await.result(f, 5.seconds)).error == VfsError.Cancelled)
      }
      assert(MountFixture.opened.get == 1)
      intercept[VfsException](Await.result(open(), 5.seconds))
      assert(MountFixture.opened.get == 2)
    }

  test("someone who waits can stop waiting"):
    withMounts { mounts =>
      val first = start(mounts.withSession(MountFixture.root("waits"))(_ => ()))
      assert(MountFixture.entered.await(5, TimeUnit.SECONDS))
      val token  = new CancelToken
      val second = start(mounts.withSession(MountFixture.root("waits"))(_ => ())(using token))
      token.cancel()
      assert(intercept[VfsException](Await.result(second, 5.seconds)).error == VfsError.Cancelled)
      assert(!first.isCompleted)
    }
