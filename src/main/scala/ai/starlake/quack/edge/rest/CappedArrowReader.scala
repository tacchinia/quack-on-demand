package ai.starlake.quack.edge.rest

import ai.starlake.quack.edge.adapter.RetainedBatches
import org.apache.arrow.memory.BufferAllocator
import org.apache.arrow.vector.dictionary.Dictionary
import org.apache.arrow.vector.ipc.ArrowReader
import org.apache.arrow.vector.types.pojo.Schema
import org.apache.arrow.vector.{VectorLoader, VectorSchemaRoot, VectorUnloader}

import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters.*

/** At most `maxRows` rows of `inner`, as an [[ArrowReader]] whose batches are `inner`'s, the one
  * that crosses the cap sliced at the cap. This is how the streamed formats enforce the row cap:
  * the data statement fetches one row more than the cap, and the reader both stops at the cap and
  * records whether that extra row existed ([[more]]), without ever holding more than one batch.
  *
  * It also enforces the response byte cap, between batches: once the Arrow data it has handed out
  * (the body length of each batch, what an IPC stream carries apart from its framing) reaches
  * `maxBytes`, it hands out nothing more. When rows were left behind ([[cut]]) the next
  * `loadNextBatch` RAISES [[CappedArrowReader.ByteCapReached]] instead of ending the batches: a
  * streamed body that ended cleanly there would be indistinguishable from a complete page (its
  * paging trailers are easily lost), so the stream fails and the connection is aborted. The cap is
  * crossed by at most the batch that reached it; a page that merely ends there is not a cut.
  *
  * A single batch whose body alone exceeds `maxBytes` is never handed out: it raises
  * [[CappedArrowReader.ByteCapReached]] as well (and counts as a cut), so what a writer serialises
  * in one go, and the buffer it serialises into, never exceeds the cap. A body therefore stays
  * under twice the cap plus framing, the share the page budget holds for it.
  *
  * Shaped like the chained Quack reader: one STABLE root re-populated by every `loadNextBatch`
  * (zero-copy, `VectorLoader` shares the inner batch's buffers, so the root lives in the inner
  * vectors' allocator), and every public surface that would initialise the base class is
  * overridden, dictionary lookup included, so dictionary-encoded columns resolve against `inner`'s
  * current dictionaries.
  *
  * `close` releases this reader's root and gives back `inner`'s batches, kept since the view was
  * made ([[CappedArrowReader.apply]]), never `inner` itself. `inner` belongs to the query result,
  * whose single finalizer closes it. It is safe from any thread (DuckDB's release of an exported
  * stream calls it on its own): a read in progress keeps the root until it returns, then fails.
  * Once closed before its end, the reader fails every read rather than answer false, which would
  * read as the end of the page.
  */
final class CappedArrowReader private (
    inner: ArrowReader,
    maxRows: Int,
    maxBytes: Long,
    alloc: BufferAllocator
) extends ArrowReader(alloc):

  private val out: VectorSchemaRoot =
    VectorSchemaRoot.create(inner.getVectorSchemaRoot.getSchema, alloc)
  private val loader = new VectorLoader(out)
  // Read from other threads (the trailers, a teardown) once the reads are over.
  @volatile private var served = 0L
  @volatile private var sent   = 0L
  @volatile private var extra  = false
  @volatile private var budget = false
  // Bytes a writer reports beyond the batches' bodies ([[charge]]).
  @volatile private var overhead = 0L

  // `close` may come from another thread than the reads: DuckDB's release of the exported stream,
  // a teardown. It must not release `out` under a read still loading into it, so it marks the
  // reader closed and the reading thread releases `out` once its read returns, as the chained
  // Quack reader does. `reading` is guarded by `readLock`.
  private val readLock = new Object
  private var reading  = false
  private val closed   = new AtomicBoolean(false)
  private val released = new AtomicBoolean(false)

  // Set once a read answered false: the batches are over. A reader closed before that fails every
  // later read: a consumer reads false as the end of the data, so a page cut short would pass for
  // a whole one.
  @volatile private var ended = false

  /** Rows handed out so far. */
  def rows: Long = served

  /** Arrow data handed out so far, in bytes (the batches' body lengths). */
  def bytes: Long = sent

  /** Counts `n` more bytes against the byte cap: what a writer put in the body beside the batches'
    * own bodies (dictionary batches, the messages' framing). Checked at the next batch boundary,
    * like the batches; from the thread that reads.
    */
  private[rest] def charge(n: Long): Unit = overhead += n

  /** Whether `inner` held a row past the cap. Final once [[loadNextBatch]] returned false. */
  def more: Boolean = extra

  /** Whether the byte cap ended the batches while `inner` still held a row below the row cap. Final
    * once [[loadNextBatch]] returned false or raised.
    */
  def cut: Boolean = budget

  @volatile private var pending = false

  /** Loads the first batch NOW, so a source that fails on it fails here, and hands that same batch
    * out on the next [[loadNextBatch]] (for a consumer, such as a native scan, that pulls on its
    * own schedule). True when there was a batch.
    */
  def prefetch(): Boolean =
    pending = loadNextBatch()
    pending

  /** The next batch, false at the end; raises at the byte cap with rows left, and once closed
    * before the end (a prefetched batch included: its root is gone).
    */
  override def loadNextBatch(): Boolean =
    // The end is final: `more` and `cut` were settled by the read that found it, and the source
    // is never read past its own end.
    if ended then return false
    val entered = readLock.synchronized {
      val open = !closed.get
      if open then reading = true
      open
    }
    if !entered then throw new IllegalStateException("result closed before its end")
    val loaded =
      try
        val more = step()
        if !more then ended = true
        more
      finally
        val closedMeanwhile = readLock.synchronized {
          reading = false
          closed.get
        }
        if closedMeanwhile then release()
    // A batch loaded into a root released since is no batch.
    if loaded && closed.get then throw new IllegalStateException("result closed while reading")
    loaded

  private def step(): Boolean =
    if pending then
      pending = false
      true
    // Cut already: every later read raises too, never a clean end.
    else if budget then throw new CappedArrowReader.ByteCapReached
    else if served >= maxRows then
      // At the cap: one look at what is left, then the stream is over.
      if !extra then extra = hasAnotherRow
      false
    else if sent + overhead >= maxBytes then
      // At the byte cap: the same one look, so a page that merely ends here is not a cut.
      budget = hasAnotherRow
      if budget then throw new CappedArrowReader.ByteCapReached
      false
    else
      var loaded = false
      while !loaded && inner.loadNextBatch() do
        val src   = inner.getVectorSchemaRoot
        val count = src.getRowCount
        if count > 0 then
          val take = math.min(count.toLong, maxRows - served).toInt
          if take < count then
            extra = true
            val slice = src.slice(0, take)
            try load(slice)
            finally slice.close()
          else load(src)
          served += take
          loaded = true
      loaded

  private def load(src: VectorSchemaRoot): Unit =
    val batch = new VectorUnloader(src).getRecordBatch
    try
      val size = batch.computeBodyLength()
      if size > maxBytes then
        budget = true
        throw new CappedArrowReader.ByteCapReached
      loader.load(batch)
      sent += size
    finally batch.close()

  private def hasAnotherRow: Boolean =
    var found = false
    while !found && inner.loadNextBatch() do found = inner.getVectorSchemaRoot.getRowCount > 0
    found

  override def getVectorSchemaRoot(): VectorSchemaRoot = out

  override def getDictionaryVectors(): java.util.Map[java.lang.Long, Dictionary] =
    inner.getDictionaryVectors

  override def lookup(id: Long): Dictionary = inner.getDictionaryVectors.get(id)

  override def getDictionaryIds(): java.util.Set[java.lang.Long] =
    inner.getDictionaryVectors.keySet

  override def bytesRead(): Long = inner.bytesRead()

  override def close(closeReadSource: Boolean): Unit =
    if closed.compareAndSet(false, true) then
      // A read in progress releases the root itself when it returns.
      if readLock.synchronized(!reading) then release()

  /** Once, with no read in progress. The source's batches, kept since [[CappedArrowReader.apply]],
    * go back with the root: nothing here reads them any more.
    */
  private def release(): Unit =
    if released.compareAndSet(false, true) then
      try out.close()
      finally CappedArrowReader.giveBack(inner)

  /** Never called: `getVectorSchemaRoot` is overridden, so the base class never initialises. */
  override protected def readSchema(): Schema = out.getSchema

  /** `inner` is closed by its owner, never here. */
  override protected def closeReadSource(): Unit = ()

object CappedArrowReader:

  /** The response byte cap was reached with rows left: the stream must fail, not end. */
  final class ByteCapReached
      extends RuntimeException("the response byte cap was reached with rows left; lower limit")

  /** A capped view of `inner`. Its root is allocated where `inner`'s vectors live, the one place
    * the shared buffers can be accounted to; a result without a column cannot be streamed.
    */
  def apply(inner: ArrowReader, maxRows: Int, maxBytes: Long = Long.MaxValue): CappedArrowReader =
    // The view slices `inner`'s root after each read, and its consumer reads `inner`'s
    // dictionaries while it writes a batch: both outside `inner`'s own reads, so a close of
    // `inner` from another thread (a forced read, a cancelled request) must not free them until
    // the view itself is closed. That close still ends the reads at once.
    inner match
      case r: RetainedBatches => r.retainBatches()
      case _                  => ()
    try
      val alloc = inner.getVectorSchemaRoot.getFieldVectors.asScala.headOption
        .map(_.getAllocator)
        .getOrElse(throw new IllegalStateException("a result without columns cannot be streamed"))
      new CappedArrowReader(inner, maxRows, maxBytes, alloc)
    catch
      case t: Throwable =>
        giveBack(inner)
        throw t

  private def giveBack(inner: ArrowReader): Unit = inner match
    case r: RetainedBatches => r.releaseBatchesRetained()
    case _                  => ()
