package ai.starlake.quack.edge.adapter

import org.apache.arrow.vector.VectorUnloader
import org.apache.arrow.vector.ipc.ArrowReader
import org.apache.arrow.vector.types.pojo.Schema
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import java.util.concurrent.{CountDownLatch, TimeUnit}

/** A close from another thread while a batch is being read (how the REST data edge forces a stalled
  * read to return) must not release what that read still uses. No FETCH runs here, so no native.
  */
class ChainedQuackArrowReaderCloseSpec extends AnyFlatSpec with Matchers:

  /** A child whose read blocks on `gate`, counting its closes. */
  private class GatedChild(inner: ArrowReader, reading: CountDownLatch, gate: CountDownLatch)
      extends ArrowReader(TestArrow.sharedAllocator):
    val closes                            = new AtomicInteger()
    override def loadNextBatch(): Boolean =
      reading.countDown()
      gate.await(10, TimeUnit.SECONDS)
      val more = inner.loadNextBatch()
      if more then
        val batch = new VectorUnloader(inner.getVectorSchemaRoot).getRecordBatch
        try loadRecordBatch(batch)
        finally batch.close()
      more
    override def close(closeReadSource: Boolean): Unit =
      closes.incrementAndGet()
      super.close(closeReadSource)
    override def bytesRead(): Long                 = inner.bytesRead()
    override protected def closeReadSource(): Unit = inner.close()
    override protected def readSchema(): Schema    = inner.getVectorSchemaRoot.getSchema

  "a chained Quack reader" should "leave its batches to a read in progress when closed from another thread" in {
    val reading = new CountDownLatch(1)
    val gate    = new CountDownLatch(1)
    val child   = new GatedChild(
      TestArrow.readerFor("SELECT range::INTEGER AS c_id FROM range(3)"),
      reading,
      gate
    )
    val disconnects = new AtomicInteger()
    val chained     = new ChainedQuackArrowReader(
      TestArrow.sharedAllocator,
      child,
      () => fail("no FETCH expected"),
      () => disconnects.incrementAndGet(): Unit,
      false
    )
    val outcome = new AtomicReference[Either[Throwable, Boolean]]()
    val reader  = new Thread(() =>
      outcome.set(
        try Right(chained.loadNextBatch())
        catch case t: Throwable => Left(t)
      )
    )
    reader.start()
    reading.await(5, TimeUnit.SECONDS) shouldBe true
    chained.close()
    // The disconnect, which is what unblocks a node read, is not held back...
    disconnects.get shouldBe 1
    // ...but nothing the read uses is released under it.
    child.closes.get shouldBe 0
    gate.countDown()
    reader.join(5000)
    // The read fails rather than hand out a batch whose root is gone, and releases on its way out.
    outcome.get.left.map(_.getClass) shouldBe Left(classOf[IllegalStateException])
    child.closes.get shouldBe 1
    // Closed before its end: every later read fails too, never a clean end.
    an[IllegalStateException] should be thrownBy chained.loadNextBatch()
    chained.close()
    child.closes.get shouldBe 1
    disconnects.get shouldBe 1
  }

  it should "release at once when closed with no read in progress" in {
    val gate    = new CountDownLatch(0)
    val child   = new GatedChild(TestArrow.readerFor("SELECT 1 AS x"), new CountDownLatch(1), gate)
    val chained =
      new ChainedQuackArrowReader(TestArrow.sharedAllocator, child, () => fail(), () => (), false)
    chained.loadNextBatch() shouldBe true
    chained.getVectorSchemaRoot.getRowCount shouldBe 1
    chained.close()
    child.closes.get shouldBe 1
  }

  it should "keep its batches for a consumer that retained them, past a close from another thread" in {
    // The REST data edge's capped view slices the root and serialises the dictionaries outside
    // any read: a forced close, or a cancelled request's, must not free them under it.
    val child = new GatedChild(
      TestArrow.readerFor("SELECT range::INTEGER AS c_id FROM range(3)"),
      new CountDownLatch(1),
      new CountDownLatch(0)
    )
    val disconnects = new AtomicInteger()
    val chained     = new ChainedQuackArrowReader(
      TestArrow.sharedAllocator,
      child,
      () => fail("no FETCH expected"),
      () => disconnects.incrementAndGet(): Unit,
      false
    )
    val capped = ai.starlake.quack.edge.rest.CappedArrowReader(chained, 10)
    capped.loadNextBatch() shouldBe true
    val closer = new Thread(() => chained.close())
    closer.start()
    closer.join(5000)
    // The close ended the reads and disconnected...
    disconnects.get shouldBe 1
    an[IllegalStateException] should be thrownBy capped.loadNextBatch()
    // ...and the root the view reads is still there.
    child.closes.get shouldBe 0
    chained.getVectorSchemaRoot.getRowCount shouldBe 3
    capped.getVectorSchemaRoot.getRowCount shouldBe 3
    // The view's own close gives them back.
    capped.close()
    child.closes.get shouldBe 1
    capped.close()
    chained.close()
    child.closes.get shouldBe 1
    disconnects.get shouldBe 1
  }

  it should "refuse to be retained once its batches are gone" in {
    val child = new GatedChild(
      TestArrow.readerFor("SELECT 1 AS x"),
      new CountDownLatch(1),
      new CountDownLatch(0)
    )
    val chained =
      new ChainedQuackArrowReader(TestArrow.sharedAllocator, child, () => fail(), () => (), false)
    chained.close()
    an[IllegalStateException] should be thrownBy chained.retainBatches()
    an[IllegalStateException] should be thrownBy
      ai.starlake.quack.edge.rest.CappedArrowReader(chained, 10)
    child.closes.get shouldBe 1
  }

  it should "release with a retained reader's last give-back when a read was in progress at the close" in {
    val reading = new CountDownLatch(1)
    val gate    = new CountDownLatch(1)
    val child   = new GatedChild(TestArrow.readerFor("SELECT 1 AS x"), reading, gate)
    val chained =
      new ChainedQuackArrowReader(TestArrow.sharedAllocator, child, () => fail(), () => (), false)
    chained.retainBatches()
    val reader = new Thread(() =>
      try chained.loadNextBatch(): Unit
      catch case _: Throwable => ()
    )
    reader.start()
    reading.await(5, TimeUnit.SECONDS) shouldBe true
    chained.close()
    gate.countDown()
    reader.join(5000)
    // The read returned, and the batches are still retained.
    child.closes.get shouldBe 0
    chained.releaseBatchesRetained()
    child.closes.get shouldBe 1
    chained.releaseBatchesRetained()
    child.closes.get shouldBe 1
  }

  it should "fail, not end cleanly, when read after a close that came before its end" in {
    // An admin kill (or a PAT revocation) between two batches: a clean end would pass for a whole
    // result, so a streamed body that trusts it would end as if complete.
    val child = new GatedChild(
      TestArrow.readerFor("SELECT 1 AS x"),
      new CountDownLatch(1),
      new CountDownLatch(0)
    )
    val chained = new ChainedQuackArrowReader(
      TestArrow.sharedAllocator,
      child,
      () => fail("no FETCH expected after the close"),
      () => (),
      true
    )
    chained.loadNextBatch() shouldBe true
    chained.close()
    val e = the[IllegalStateException] thrownBy chained.loadNextBatch()
    e.getMessage should include("closed")
  }

  it should "answer its end again without reading its child again" in {
    // The FETCH loop closes its last child before it answers the end, and a closed child raises
    // when read: a consumer asking once more must be answered from the reader itself.
    val reads = new AtomicInteger()
    val child = new GatedChild(
      TestArrow.readerFor("SELECT 1 AS x"),
      new CountDownLatch(1),
      new CountDownLatch(0)
    ):
      override def loadNextBatch(): Boolean =
        reads.incrementAndGet()
        super.loadNextBatch()
    val chained =
      new ChainedQuackArrowReader(TestArrow.sharedAllocator, child, () => fail(), () => (), false)
    chained.loadNextBatch() shouldBe true
    chained.loadNextBatch() shouldBe false
    val before = reads.get
    chained.loadNextBatch() shouldBe false
    reads.get shouldBe before
    chained.close()
  }

  it should "still end cleanly when read after a close that came after its end" in {
    val child = new GatedChild(
      TestArrow.readerFor("SELECT 1 AS x"),
      new CountDownLatch(1),
      new CountDownLatch(0)
    )
    val chained =
      new ChainedQuackArrowReader(TestArrow.sharedAllocator, child, () => fail(), () => (), false)
    chained.loadNextBatch() shouldBe true
    chained.loadNextBatch() shouldBe false
    chained.close()
    chained.loadNextBatch() shouldBe false
  }
