package ai.starlake.quack.edge.rest

import org.apache.arrow.vector.ipc.ArrowStreamReader
import org.apache.arrow.vector.{IntVector, VarCharVector}
import org.apache.arrow.vector.dictionary.DictionaryEncoder
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import scala.collection.mutable.ListBuffer
import scala.util.Random

/** Arrow IPC re-framing of a query result: what a client reads back is the source's rows up to the
  * cap, in order, with their types and dictionaries, and the writer reports what it cut. The source
  * readers are plain Arrow IPC streams ([[PureArrow]]), 1024 rows per batch.
  */
class RestArrowWriterSpec extends AnyFlatSpec with Matchers:

  /** Everything the writer produces, start to end. */
  private def written(w: RestArrowWriter): Array[Byte] =
    val out = new ByteArrayOutputStream()
    w.start().foreach(out.write)
    var next = w.next()
    while next.isDefined do
      next.get.foreach(out.write)
      next = w.next()
    out.toByteArray

  private def write(rows: Int, maxRows: Int, maxBytes: Long = Long.MaxValue) =
    val source = PureArrow.reader(rows)
    val w      = new RestArrowWriter(source, maxRows, maxBytes)
    try (written(w), w.rows, w.more)
    finally
      w.close()
      source.close()

  private lazy val batch = PureArrow.batchBytes()

  "the writer" should "stream every row of a result under the cap, batch by batch" in {
    val (bytes, rows, more) = write(2500, maxRows = 10000)
    val (got, batches)      = PureArrow.ids(bytes)
    got shouldBe (0 until 2500).toVector
    batches shouldBe 3
    (rows, more) shouldBe (2500L, false)
  }

  it should "slice the batch that crosses the cap and report the cut" in {
    val (bytes, rows, more) = write(2500, maxRows = 1500)
    PureArrow.ids(bytes)._1 shouldBe (0 until 1500).toVector
    (rows, more) shouldBe (1500L, true)
  }

  it should "report the cut when the cap falls exactly on a batch boundary" in {
    write(2049, maxRows = 2048) match
      case (bytes, rows, more) =>
        PureArrow.ids(bytes)._1.size shouldBe 2048
        (rows, more) shouldBe (2048L, true)
    write(2048, maxRows = 2048) match
      case (_, rows, more) => (rows, more) shouldBe (2048L, false)
  }

  /** A source that, like a chained Quack reader whose FETCH loop closed its last child, cannot be
    * read again once it has answered its end.
    */
  private final class EndsOnce(inner: org.apache.arrow.vector.ipc.ArrowReader)
      extends org.apache.arrow.vector.ipc.ArrowReader(PureArrow.allocator):
    private var over                      = false
    override def loadNextBatch(): Boolean =
      if over then throw new IllegalStateException("read after the end")
      val more = inner.loadNextBatch()
      if !more then over = true
      more
    override def getVectorSchemaRoot()             = inner.getVectorSchemaRoot
    override def getDictionaryVectors()            = inner.getDictionaryVectors
    override def bytesRead(): Long                 = inner.bytesRead()
    override protected def closeReadSource(): Unit = inner.close()
    override protected def readSchema(): org.apache.arrow.vector.types.pojo.Schema =
      inner.getVectorSchemaRoot.getSchema

  it should "never read a source again once it has answered its end" in {
    // Under the row cap, exactly at it, and an empty result: each ends by the source's own end.
    for (size, cap) <- List((2500, 10000), (2048, 2048), (0, 10)) do
      val source = new EndsOnce(PureArrow.reader(size))
      val w      = new RestArrowWriter(source, cap, Long.MaxValue)
      try
        PureArrow.ids(written(w))._1 shouldBe (0 until size).toVector
        (w.rows, w.more) shouldBe (size.toLong, false)
      finally
        w.close()
        source.close()
  }

  it should "write a valid stream with the schema and no batch for an empty result" in {
    val (bytes, rows, more) = write(0, maxRows = 10)
    PureArrow.ids(bytes) shouldBe (Vector.empty, 0)
    (rows, more) shouldBe (0L, false)
  }

  it should "raise past maxBytes with rows left, never writing the end-of-stream marker" in {
    val source = PureArrow.reader(5000)
    val w      = new RestArrowWriter(source, 10000, batch)
    try
      // The first batch reaches the cap; the cap stops what follows it, by failing.
      val first = w.start()
      first.map(_.length).sum should be > 0
      a[CappedArrowReader.ByteCapReached] should be thrownBy w.next()
      (w.rows, w.more, w.cut) shouldBe (1024L, true, true)
    finally
      w.close()
      source.close()
  }

  it should "raise from start when the first batch alone is bigger than maxBytes" in {
    val source = PureArrow.reader(5000)
    val w      = new RestArrowWriter(source, 10000, batch - 1)
    try
      a[CappedArrowReader.ByteCapReached] should be thrownBy w.start()
      (w.rows, w.cut) shouldBe (0L, true)
    finally
      w.close()
      source.close()
  }

  it should "end cleanly when the byte cap is reached by the last batch" in {
    val source = PureArrow.reader(1024)
    val w      = new RestArrowWriter(source, 10000, batch)
    try
      PureArrow.ids(written(w))._1 shouldBe (0 until 1024).toVector
      (w.rows, w.more, w.cut) shouldBe (1024L, false, false)
    finally
      w.close()
      source.close()
  }

  it should "keep a dictionary-encoded column readable, its dictionary written" in {
    val source = PureArrow.reader(2100, dictionary = true)
    val w      = new RestArrowWriter(source, 3000)
    val bytes  =
      try
        val b = written(w)
        w.rows shouldBe 2100L
        b
      finally
        w.close()
        source.close()
    val r = new ArrowStreamReader(new ByteArrayInputStream(bytes), PureArrow.allocator)
    try
      val seen = Vector.newBuilder[(Int, String)]
      while r.loadNextBatch() do
        val root    = r.getVectorSchemaRoot
        val encoded = root.getVector("colour")
        val dict    = r.lookup(encoded.getField.getDictionary.getId)
        val decoded = DictionaryEncoder.decode(encoded, dict).asInstanceOf[VarCharVector]
        try
          val n = root.getVector("id").asInstanceOf[IntVector]
          (0 until root.getRowCount).foreach(i =>
            seen += ((n.get(i), decoded.getObject(i).toString))
          )
        finally decoded.close()
      val all = seen.result()
      all.size shouldBe 2100
      all.foreach((n, c) => c shouldBe PureArrow.Colours(n % 3))
    finally r.close()
  }

  "random sizes and caps" should "always yield min(size, cap) rows in order and a correct cut" in {
    val seed = System.nanoTime()
    info(s"seed=$seed")
    val rnd = new Random(seed)
    (1 to 25).foreach { _ =>
      val size                = rnd.nextInt(4000)
      val cap                 = 1 + rnd.nextInt(4000)
      val (bytes, rows, more) = write(size, cap)
      withClue(s"seed=$seed size=$size cap=$cap: ") {
        PureArrow.ids(bytes)._1 shouldBe (0 until math.min(size, cap)).toVector
        rows shouldBe math.min(size, cap).toLong
        more shouldBe (size > cap)
      }
    }
  }

  "the sink" should "hold one batch's bytes at most, never a buffer grown ahead of need or a copy" in {
    // Large batches: the 8 KiB staging array is noise beside them.
    val big   = PureArrow.batchBytes(20000)
    val cap   = big
    val src   = PureArrow.reader(100000, batchRows = 20000)
    val w     = new RestArrowWriter(src, 1000000, cap)
    val sizes = ListBuffer.empty[Long]
    try
      sizes += w.start().map(_.length.toLong).sum
      a[CappedArrowReader.ByteCapReached] should be thrownBy {
        var next = w.next()
        while next.isDefined do
          sizes += next.get.map(_.length.toLong).sum
          next = w.next()
      }
      // What a step hands out is one batch and its framing, and the sink, which keeps nothing
      // between steps, never held more than that: with the step before it still being written to
      // the socket, the page stays within twice the cap.
      sizes.foreach(_ should be <= cap + 4096)
      w.peakHeld should be <= cap + 16 * 1024
      (w.peakHeld + sizes.max) should be <= 2 * cap + 32 * 1024
    finally
      w.close()
      src.close()
  }

  it should "count dictionary batches and framing against the byte cap" in {
    // The bodies of the source's batches (they grow: later ids have longer names).
    val bodies =
      val r = PureArrow.reader(5000, dictionary = true)
      try
        Iterator
          .continually(r.loadNextBatch())
          .takeWhile(identity)
          .map { _ =>
            val b = new org.apache.arrow.vector.VectorUnloader(r.getVectorSchemaRoot).getRecordBatch
            try b.computeBodyLength()
            finally b.close()
          }
          .toList
      finally r.close()
    // A cap one byte past the first two batches' bodies: only the schema, the dictionary batch and
    // the framing written with them reach it, so the stream stops after two batches, not three.
    val src = PureArrow.reader(5000, dictionary = true)
    val w   = new RestArrowWriter(src, 10000, bodies(0) + bodies(1) + 1)
    try
      w.start()
      w.next() should not be empty
      a[CappedArrowReader.ByteCapReached] should be thrownBy w.next()
      w.rows shouldBe 2048L
    finally
      w.close()
      src.close()
  }
