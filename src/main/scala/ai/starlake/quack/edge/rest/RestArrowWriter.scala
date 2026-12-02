package ai.starlake.quack.edge.rest

import org.apache.arrow.vector.ipc.{ArrowReader, ArrowStreamWriter}

import java.nio.ByteBuffer
import java.nio.channels.WritableByteChannel

/** Re-frames a query result as an Arrow IPC stream (`application/vnd.apache.arrow.stream`), one
  * batch at a time: the node's batches are copied by reference into a [[CappedArrowReader]], which
  * enforces the row cap by slicing, and each one is serialised into a buffer that holds only that
  * batch's bytes. Memory is bounded by one batch whatever the result's size.
  *
  * Dictionary-encoded columns (DuckDB ENUMs) keep their encoding: the writer reads the dictionaries
  * of the source reader and writes a replacement whenever one changes, as the stream format allows.
  *
  * `maxBytes` is the response byte cap, enforced between batches by the capped reader: once the
  * batches written reach it with rows left, [[next]] raises [[CappedArrowReader.ByteCapReached]]
  * instead of writing the end-of-stream marker, so the stream never ends as if it were complete.
  * The body can exceed the cap by at most the batch that crossed it plus the stream's framing, and
  * no batch is larger than the cap (a bigger one raises too), so neither the body nor the bytes a
  * batch is serialised into ever pass twice the cap: the sink keeps no buffer between batches and
  * hands its arrays out uncopied ([[RestArrowWriter.Sink]]). Dictionary batches and the messages'
  * framing count against the cap too, charged as they are written.
  *
  * Not thread-safe: one consumer pulls [[start]] once, then [[next]] until it answers None.
  */
final class RestArrowWriter(reader: ArrowReader, maxRows: Int, maxBytes: Long = Long.MaxValue):

  private val capped = CappedArrowReader(reader, maxRows, maxBytes)

  private val sink = new RestArrowWriter.Sink

  private var writer: ArrowStreamWriter = null
  private var ended                     = false
  // The batches' body bytes already accounted for by the capped reader, at the last drain.
  private var counted = 0L

  /** Rows written so far. */
  def rows: Long = capped.rows

  /** Whether rows existed past what was written: past the row cap, or cut by `maxBytes`. Final once
    * [[next]] answered None.
    */
  def more: Boolean = capped.more || capped.cut

  /** Whether `maxBytes` ended the stream while rows were left. Final once [[next]] answered None.
    */
  def cut: Boolean = capped.cut

  /** The most bytes the sink held at once, the bytes it handed out excepted (for specs). */
  private[rest] def peakHeld: Long = sink.peak

  /** The schema message and the first batch, if any. Pulled before the answer is committed, so a
    * node failure on the first batch is still an ordinary error response.
    */
  def start(): Vector[Array[Byte]] =
    val first = capped.loadNextBatch()
    // Built after the first batch: the writer reads the dictionaries the batch brought.
    writer = new ArrowStreamWriter(capped.getVectorSchemaRoot, capped, sink)
    writer.start()
    if first then writer.writeBatch()
    else finish()
    drain()

  /** The next batch's bytes, then the end-of-stream marker, then None; raises at the byte cap with
    * rows left.
    */
  def next(): Option[Vector[Array[Byte]]] =
    if ended then None
    else
      if capped.loadNextBatch() then writer.writeBatch() else finish()
      Some(drain())

  private def finish(): Unit =
    if !ended then
      ended = true
      // `more` and `cut` are settled already: the read that answered false took the one look at
      // what is left. The source is not read again, as a chained Quack reader that ended through
      // a FETCH has closed its last child.
      writer.end()

  /** What the sink holds, handed out. Whatever it holds beyond the batches' bodies (dictionary
    * batches, which a column's dictionary changing brings, and the messages' framing) is charged to
    * the byte cap too, so a body of large dictionaries stops at the cap like one of large batches.
    */
  private def drain(): Vector[Array[Byte]] =
    val out   = sink.drain()
    val total = out.foldLeft(0L)(_ + _.length)
    val body  = capped.bytes - counted
    counted = capped.bytes
    capped.charge((total - body).max(0L))
    out

  /** Releases the writer and the capped root; the source reader stays with its owner. */
  def close(): Unit =
    try if writer != null then writer.close()
    finally capped.close()

object RestArrowWriter:

  /** Writes up to this size are gathered into one array; a larger one gets an array of its own. */
  private val StageBytes = 8 * 1024

  /** The bytes of the batch being written, each copied ONCE out of the writer's (off-heap) buffers
    * into an array of exactly its size, and handed out as they are: no buffer kept between batches,
    * none grown ahead of need, no second copy at hand-out. What the sink holds is therefore the
    * bytes of the one batch being written, which is what the page budget's twice the byte cap
    * allows beside the batch handed out before it. Small writes (the messages' framing, small
    * buffers) are gathered into one array of [[StageBytes]] so a batch is a handful of arrays.
    */
  private final class Sink extends WritableByteChannel:
    @volatile private var open = true
    private val pieces         = scala.collection.mutable.ArrayBuffer.empty[Array[Byte]]
    private var stage          = null: Array[Byte]
    private var staged         = 0
    private var held           = 0L
    @volatile var peak         = 0L

    def write(src: ByteBuffer): Int =
      val n = src.remaining()
      if n >= StageBytes then
        flush()
        val bytes = new Array[Byte](n)
        src.get(bytes)
        pieces += bytes
        held += n
      else
        if stage != null && staged + n > StageBytes then flush()
        if stage == null then
          stage = new Array[Byte](StageBytes)
          held += StageBytes
        src.get(stage, staged, n)
        staged += n
      peak = math.max(peak, held)
      n

    /** The staged bytes as an array of their own; the stage goes. */
    private def flush(): Unit =
      if stage != null then
        if staged > 0 then pieces += java.util.Arrays.copyOf(stage, staged)
        held += staged - stage.length
        stage = null
        staged = 0

    def isOpen: Boolean = open
    def close(): Unit   = open = false

    /** What was written since the last drain; the sink then holds nothing. */
    def drain(): Vector[Array[Byte]] =
      flush()
      val out = pieces.toVector
      pieces.clear()
      held = 0L
      out
