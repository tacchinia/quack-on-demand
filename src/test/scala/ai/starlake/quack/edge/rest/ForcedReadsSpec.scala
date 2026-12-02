package ai.starlake.quack.edge.rest

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import java.util.concurrent.{CountDownLatch, TimeUnit, TimeoutException}
import scala.concurrent.duration.*

/** The forcible reads of a streamed body: a read's value comes back as usual; a cancelled or timed
  * out wait ends at once, runs `unblock` once and interrupts the read, and `settled` waits for the
  * read to have returned, however it ends.
  */
class ForcedReadsSpec extends AnyFlatSpec with Matchers:

  private def millisSince(t0: Long): Long = (System.nanoTime() - t0) / 1000000

  "a forced read" should "return what the read returns" in {
    val reads = new ForcedReads(IO.unit)
    IO.uncancelable(poll => reads(poll)(41 + 1)).unsafeRunSync() shouldBe 42
    reads.settled.unsafeRunSync()
  }

  it should "raise what the read raises, and run unblock" in {
    val unblocked = new AtomicInteger()
    val reads     = new ForcedReads(IO(unblocked.incrementAndGet()).void)
    val out       = IO
      .uncancelable(poll => reads(poll)(throw new java.io.IOException("node went away")))
      .attempt
      .unsafeRunSync()
    out.left.toOption.get shouldBe a[java.io.IOException]
    unblocked.get shouldBe 1
  }

  it should "end a wait past its deadline at once, forcing the read to return" in {
    // A read deaf to everything but `unblock`, like a socket read on a closed connection.
    val release   = new CountDownLatch(1)
    val returned  = new AtomicBoolean(false)
    val unblocked = new AtomicInteger()
    val reads     = new ForcedReads(IO { unblocked.incrementAndGet(); release.countDown() })
    val t0        = System.nanoTime()
    val out       = IO.monotonic
      .flatMap { now =>
        IO.uncancelable { poll =>
          reads(ForcedReads.within(poll, now + 200.millis)) {
            var done = false
            while !done do
              try done = release.await(10, TimeUnit.SECONDS)
              catch case _: InterruptedException => ()
            returned.set(true)
            "late"
          }
        }
      }
      .attempt
      .unsafeRunSync()
    out.left.toOption.get shouldBe a[TimeoutException]
    millisSince(t0) should be < 2000L
    reads.settled.unsafeRunSync()
    returned.get shouldBe true
    // A second abort runs nothing more.
    reads.abort.unsafeRunSync()
    unblocked.get shouldBe 1
  }

  it should "interrupt a read that an interrupt ends" in {
    val reads       = new ForcedReads(IO.unit)
    val interrupted = new AtomicBoolean(false)
    val started     = new CountDownLatch(1)
    val fiber       = IO
      .uncancelable { poll =>
        reads(poll) {
          started.countDown()
          try Thread.sleep(10000)
          catch case _: InterruptedException => interrupted.set(true)
        }
      }
      .start
      .unsafeRunSync()
    started.await(5, TimeUnit.SECONDS) shouldBe true
    val t0 = System.nanoTime()
    fiber.cancel.unsafeRunSync()
    millisSince(t0) should be < 2000L
    reads.settled.unsafeRunSync()
    interrupted.get shouldBe true
  }

  it should "interrupt the read and end the wait while unblock itself blocks" in {
    // Closing a node result sends a DISCONNECT that a node accepting TCP may never answer.
    val hang        = new CountDownLatch(1)
    val unblocking  = new CountDownLatch(1)
    val reads       = new ForcedReads(IO.blocking { unblocking.countDown(); hang.await() }.void)
    val interrupted = new AtomicBoolean(false)
    val started     = new CountDownLatch(1)
    try
      val t0  = System.nanoTime()
      val out = IO.monotonic
        .flatMap { now =>
          IO.uncancelable { poll =>
            reads(ForcedReads.within(poll, now + 200.millis)) {
              started.countDown()
              try Thread.sleep(10000)
              catch case _: InterruptedException => interrupted.set(true)
            }
          }
        }
        .attempt
        .unsafeToFuture()
      val result = scala.concurrent.Await.result(out, 5.seconds)
      result.left.toOption.get shouldBe a[TimeoutException]
      millisSince(t0) should be < 2000L
      scala.concurrent.Await.result(reads.settled.unsafeToFuture(), 5.seconds)
      interrupted.get shouldBe true
      unblocking.await(5, TimeUnit.SECONDS) shouldBe true
    finally hang.countDown()
  }

  "within" should "let a wait that ends in time through" in {
    val out = IO.monotonic.flatMap { now =>
      IO.uncancelable(poll => ForcedReads.within(poll, now + 5.seconds)(IO.pure("ok")))
    }
    out.unsafeRunSync() shouldBe "ok"
  }

  it should "fail at once a wait whose deadline has passed" in {
    val out = IO.monotonic.flatMap { now =>
      IO.uncancelable(poll => ForcedReads.within(poll, now - 1.second)(IO.never[Unit]))
    }
    out.attempt.unsafeRunSync().left.toOption.get shouldBe a[TimeoutException]
  }
