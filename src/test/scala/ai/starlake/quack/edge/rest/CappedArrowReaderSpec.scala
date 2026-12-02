package ai.starlake.quack.edge.rest

import org.apache.arrow.vector.IntVector
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The row and byte caps of the streamed formats: one stable root, the source's batches up to the
  * row cap (the crossing batch sliced) and up to the first batch boundary at or past the byte cap,
  * no batch larger than the byte cap, and the source left to its owner. The sources are plain Arrow
  * IPC streams ([[PureArrow]]), 1024 rows per batch.
  */
class CappedArrowReaderSpec extends AnyFlatSpec with Matchers:

  private def batches(r: CappedArrowReader): List[List[Int]] =
    Iterator
      .continually(r.loadNextBatch())
      .takeWhile(identity)
      .map { _ =>
        val v = r.getVectorSchemaRoot.getVector("id").asInstanceOf[IntVector]
        (0 until r.getVectorSchemaRoot.getRowCount).map(v.get(_)).toList
      }
      .toList

  /** The body length of the first (full) batch of a source. */
  private lazy val batch = PureArrow.batchBytes()

  "a capped reader" should "hand out the source's batches up to the cap, slicing the last one" in {
    val source = PureArrow.reader(3000)
    val capped = CappedArrowReader(source, 1030)
    try
      val got = batches(capped)
      got.map(_.size) shouldBe List(1024, 6)
      got.flatten shouldBe (0 until 1030).toList
      (capped.rows, capped.more) shouldBe (1030L, true)
      // The same root object every time, as the ArrowReader contract says.
      capped.getVectorSchemaRoot shouldBe theSameInstanceAs(capped.getVectorSchemaRoot)
    finally
      capped.close()
      source.close()
  }

  it should "not report a cut when the source ends at or under the cap" in {
    val source = PureArrow.reader(10)
    val capped = CappedArrowReader(source, 10)
    try
      batches(capped).flatten.size shouldBe 10
      capped.loadNextBatch() shouldBe false
      (capped.rows, capped.more) shouldBe (10L, false)
    finally
      capped.close()
      source.close()
  }

  it should "skip empty batches rather than end on them" in {
    val source = PureArrow.reader(0)
    val capped = CappedArrowReader(source, 10)
    try
      capped.loadNextBatch() shouldBe false
      (capped.rows, capped.more, capped.cut) shouldBe (0L, false, false)
    finally
      capped.close()
      source.close()
  }

  it should "raise at the first batch boundary at or past the byte cap with rows left" in {
    val source = PureArrow.reader(3000)
    // The first batch alone fits the cap and reaches it.
    val capped = CappedArrowReader(source, 10000, maxBytes = batch)
    try
      capped.loadNextBatch() shouldBe true
      capped.getVectorSchemaRoot.getRowCount shouldBe 1024
      // Never a clean end: a stream that stopped here would pass for a complete page.
      a[CappedArrowReader.ByteCapReached] should be thrownBy capped.loadNextBatch()
      a[CappedArrowReader.ByteCapReached] should be thrownBy capped.loadNextBatch()
      (capped.rows, capped.more, capped.cut) shouldBe (1024L, false, true)
      capped.bytes shouldBe batch
    finally
      capped.close()
      source.close()
  }

  it should "raise on one batch bigger than the byte cap, never handing it out" in {
    val source = PureArrow.reader(3000)
    val capped = CappedArrowReader(source, 10000, maxBytes = batch - 1)
    try
      a[CappedArrowReader.ByteCapReached] should be thrownBy capped.loadNextBatch()
      // Sticky: the reader never ends cleanly after a cut.
      a[CappedArrowReader.ByteCapReached] should be thrownBy capped.loadNextBatch()
      (capped.rows, capped.bytes, capped.cut) shouldBe (0L, 0L, true)
    finally
      capped.close()
      source.close()
  }

  it should "raise on an oversized LAST batch too: the page does not fit" in {
    val source = PureArrow.reader(1024)
    val capped = CappedArrowReader(source, 10000, maxBytes = batch - 1)
    try a[CappedArrowReader.ByteCapReached] should be thrownBy capped.loadNextBatch()
    finally
      capped.close()
      source.close()
  }

  it should "not report a byte cut when nothing was left behind the cap" in {
    val source = PureArrow.reader(1024)
    val capped = CappedArrowReader(source, 10000, maxBytes = batch)
    try
      batches(capped).flatten.size shouldBe 1024
      capped.loadNextBatch() shouldBe false
      (capped.rows, capped.more, capped.cut) shouldBe (1024L, false, false)
    finally
      capped.close()
      source.close()
  }

  it should "leave a page cut by the row cap to `more`, not to the byte cap" in {
    val source = PureArrow.reader(3000)
    val capped = CappedArrowReader(source, 1024, maxBytes = batch)
    try
      batches(capped).flatten.size shouldBe 1024
      (capped.rows, capped.more, capped.cut) shouldBe (1024L, true, false)
    finally
      capped.close()
      source.close()
  }

  it should "hand out the prefetched batch first, once" in {
    val source = PureArrow.reader(1500)
    val capped = CappedArrowReader(source, 10000)
    try
      capped.prefetch() shouldBe true
      capped.rows shouldBe 1024L
      batches(capped).map(_.size) shouldBe List(1024, 476)
    finally
      capped.close()
      source.close()
  }

  it should "resolve dictionaries against the source's" in {
    val source = PureArrow.reader(10, dictionary = true)
    val capped = CappedArrowReader(source, 5)
    try
      capped.loadNextBatch() shouldBe true
      val id = capped.getVectorSchemaRoot.getVector("colour").getField.getDictionary.getId
      capped.lookup(id) should not be null
      capped.getDictionaryIds.contains(id) shouldBe true
    finally
      capped.close()
      source.close()
  }

  it should "leave the source open when closed" in {
    val source = PureArrow.reader(2000)
    val capped = CappedArrowReader(source, 5)
    batches(capped)
    capped.close()
    // The source still reads: the cap's close released only its own root.
    source.loadNextBatch() shouldBe true
    source.close()
  }

  it should "fail, never end cleanly or hand out a prefetched batch, once closed before its end" in {
    val source = PureArrow.reader(3000)
    val capped = CappedArrowReader(source, 10000)
    try
      capped.prefetch() shouldBe true
      capped.close()
      // The prefetched batch's root is gone, and the rows left must not read as the end.
      an[IllegalStateException] should be thrownBy capped.loadNextBatch()
      an[IllegalStateException] should be thrownBy capped.loadNextBatch()
    finally source.close()
  }

  it should "still end cleanly when closed after its end" in {
    val source = PureArrow.reader(10)
    val capped = CappedArrowReader(source, 100)
    try
      capped.loadNextBatch() shouldBe true
      capped.loadNextBatch() shouldBe false
      capped.close()
      capped.loadNextBatch() shouldBe false
    finally source.close()
  }

  it should "leave its root to a read in progress when closed from another thread" in {
    val gate    = new java.util.concurrent.CountDownLatch(1)
    val reading = new java.util.concurrent.CountDownLatch(1)
    val base    = PureArrow.reader(10)
    // A source whose read blocks until the close has happened.
    val source = new org.apache.arrow.vector.ipc.ArrowReader(PureArrow.allocator):
      override def loadNextBatch(): Boolean =
        reading.countDown()
        gate.await(10, java.util.concurrent.TimeUnit.SECONDS)
        base.loadNextBatch()
      override def getVectorSchemaRoot()             = base.getVectorSchemaRoot
      override def bytesRead(): Long                 = 0L
      override protected def closeReadSource(): Unit = base.close()
      override protected def readSchema()            = base.getVectorSchemaRoot.getSchema
    val capped  = CappedArrowReader(source, 100)
    val outcome = new java.util.concurrent.atomic.AtomicReference[Either[Throwable, Boolean]]()
    val t       = new Thread(() =>
      outcome.set(
        try Right(capped.loadNextBatch())
        catch case e: Throwable => Left(e)
      )
    )
    t.start()
    try
      reading.await(5, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
      capped.close()
      gate.countDown()
      t.join(5000)
      // The read loaded into a root nobody released under it, then failed instead of handing it out.
      outcome.get.left.map(_.getClass) shouldBe Left(classOf[IllegalStateException])
      capped.getVectorSchemaRoot.getFieldVectors.get(0).getValueCount shouldBe 0
    finally base.close()
  }
