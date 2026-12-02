package ai.starlake.quack.edge.rest

import org.apache.arrow.memory.{BufferAllocator, RootAllocator}
import org.apache.arrow.vector.dictionary.{Dictionary, DictionaryProvider}
import org.apache.arrow.vector.ipc.{ArrowReader, ArrowStreamReader, ArrowStreamWriter}
import org.apache.arrow.vector.types.pojo.{ArrowType, DictionaryEncoding, Field, FieldType, Schema}
import org.apache.arrow.vector.{IntVector, VarCharVector, VectorSchemaRoot, VectorUnloader}

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.charset.StandardCharsets.UTF_8
import scala.jdk.CollectionConverters.*

/** Arrow readers built with the plain Arrow Java writer and reader, no DuckDB and no native: an
  * Arrow IPC stream written batch by batch, read back through an `ArrowStreamReader`, which is what
  * the edge's streamed formats see of a node result (a stable root re-loaded per batch, its
  * dictionaries alongside).
  *
  * Columns: `id` INT (0, 1, 2, ... in order), `name` VARCHAR (`n<id>`) and, when asked for,
  * `colour`, dictionary-encoded over `red`, `green`, `blue` (`id % 3`), the shape a DuckDB ENUM
  * arrives in.
  */
object PureArrow:

  /** One allocator for the specs that use this fixture. */
  val allocator: BufferAllocator = new RootAllocator()

  val Colours: Vector[String] = Vector("red", "green", "blue")

  private val ColourEncoding = new DictionaryEncoding(1L, false, new ArrowType.Int(32, true))

  private def schema(dictionary: Boolean): Schema =
    val base = List(
      Field.nullable("id", new ArrowType.Int(32, true)),
      Field.nullable("name", ArrowType.Utf8.INSTANCE)
    )
    val colour = Option.when(dictionary)(
      new Field("colour", new FieldType(true, new ArrowType.Int(32, true), ColourEncoding), null)
    )
    new Schema((base ++ colour).asJava)

  /** The IPC stream of `rows` rows in batches of at most `batchRows` (an empty stream holds the
    * schema and no batch).
    */
  def ipc(rows: Int, batchRows: Int = 1024, dictionary: Boolean = false): Array[Byte] =
    val dictVector = new VarCharVector("colour-dictionary", allocator)
    val provider   = new DictionaryProvider.MapDictionaryProvider()
    try
      if dictionary then
        dictVector.allocateNew()
        Colours.zipWithIndex.foreach((c, i) => dictVector.setSafe(i, c.getBytes(UTF_8)))
        dictVector.setValueCount(Colours.size)
        provider.put(new Dictionary(dictVector, ColourEncoding))
      val root = VectorSchemaRoot.create(schema(dictionary), allocator)
      val out  = new ByteArrayOutputStream()
      try
        val writer = new ArrowStreamWriter(root, provider, out)
        try
          writer.start()
          var from = 0
          while from < rows do
            val n = math.min(batchRows, rows - from)
            root.allocateNew()
            val id   = root.getVector("id").asInstanceOf[IntVector]
            val name = root.getVector("name").asInstanceOf[VarCharVector]
            (0 until n).foreach { i =>
              id.setSafe(i, from + i)
              name.setSafe(i, s"n${from + i}".getBytes(UTF_8))
              if dictionary then
                root.getVector("colour").asInstanceOf[IntVector].setSafe(i, (from + i) % 3)
            }
            root.setRowCount(n)
            writer.writeBatch()
            from += n
          writer.end()
        finally writer.close()
      finally root.close()
      out.toByteArray
    finally dictVector.close()

  /** A reader over [[ipc]]; the caller closes it. */
  def reader(rows: Int, batchRows: Int = 1024, dictionary: Boolean = false): ArrowReader =
    new ArrowStreamReader(new ByteArrayInputStream(ipc(rows, batchRows, dictionary)), allocator)

  /** The Arrow body length of one full batch of `batchRows` rows (ids from 0), what
    * [[CappedArrowReader]] counts against its byte cap.
    */
  def batchBytes(batchRows: Int = 1024, dictionary: Boolean = false): Long =
    val r = reader(batchRows, batchRows, dictionary)
    try
      r.loadNextBatch()
      val batch = new VectorUnloader(r.getVectorSchemaRoot).getRecordBatch
      try batch.computeBodyLength()
      finally batch.close()
    finally r.close()

  /** The `id` column of an IPC stream, and its batch count. */
  def ids(bytes: Array[Byte]): (Vector[Int], Int) =
    val r = new ArrowStreamReader(new ByteArrayInputStream(bytes), allocator)
    try
      val out     = Vector.newBuilder[Int]
      var batches = 0
      while r.loadNextBatch() do
        batches += 1
        val v = r.getVectorSchemaRoot.getVector("id").asInstanceOf[IntVector]
        (0 until r.getVectorSchemaRoot.getRowCount).foreach(i => out += v.get(i))
      (out.result(), batches)
    finally r.close()
