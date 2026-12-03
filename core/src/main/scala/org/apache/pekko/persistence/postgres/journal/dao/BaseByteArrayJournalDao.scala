package org.apache.pekko.persistence.postgres
package journal.dao

import org.apache.pekko.{Done, NotUsed}
import org.apache.pekko.actor.Scheduler
import org.apache.pekko.persistence.{AtomicWrite, PersistentRepr}
import org.apache.pekko.persistence.postgres.config.JournalConfig
import org.apache.pekko.persistence.postgres.db.PostgresDatabase
import org.apache.pekko.persistence.postgres.serialization.FlowPersistentReprSerializer
import org.apache.pekko.persistence.postgres.tag.TagIdResolver
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.slf4j.{Logger, LoggerFactory}

import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import scala.collection.immutable.*
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.concurrent.duration.FiniteDuration
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal

/** The DefaultJournalDao contains all the knowledge to persist and load serialized journal entries.
  *
  * Writes go through the database's writer lanes (see [[writeJournalRows]]); every other statement runs on the
  * database's reader threads, synchronously, one round trip each (see [[JournalStatements]]). A replay reads its events
  * and calls the recovery callback on the reader thread, batch after batch, without Pekko Streams.
  */
trait BaseByteArrayJournalDao
    extends JournalDaoWithUpdates
    with JournalDaoWithReplay
    with BaseJournalDaoWithReadMessages {

  /** The database the journal runs on: its writer lanes and reader threads. */
  val database: PostgresDatabase
  val journalConfig: JournalConfig
  val serializer: FlowPersistentReprSerializer[JournalRow]
  val eventTagConverter: TagIdResolver
  implicit val ec: ExecutionContext
  implicit val mat: Materializer

  import journalConfig.daoConfig.{logicalDelete, replayBatchSize}

  val logger: Logger = LoggerFactory.getLogger(this.getClass)

  /** Whether reading events bounds `ordering` with the persistence id's `min_ordering` from the journal metadata table
    * (see [[JournalStatements]]): only useful to the partitioned layout.
    */
  protected def minOrderingFromMetadata: Boolean = false

  /** The journal's statements other than its INSERT. */
  lazy val statements: JournalStatements = new JournalStatements(
    journalConfig.journalTableConfiguration,
    journalConfig.journalMetadataTableConfiguration,
    journalConfig.useJournalMetadata,
    minOrderingFromMetadata
  )

  // This logging may block since we don't control how the user will configure logback
  // We can't use a Pekko logging neither because we don't have an ActorSystem in scope and
  // we should not introduce another dependency here.
  // Therefore, we make sure we only log a warning for logical deletes once
  lazy val logWarnAboutLogicalDeletionDeprecation: Unit = {
    logger.warn(
      "Logical deletion of events is deprecated and will be removed. " +
        "To disable it in this current version you must set the property 'pekko-persistence-postgres.logicalDeletion.enable' to false."
    )
  }

  /** Writes serialized rows. Completes with `result` once they are written.
    *
    * @param rows
    *   the rows of one [[asyncWriteMessages]] call, in the order of the writes; never empty
    */
  protected def writeJournalRows(rows: Seq[JournalRow], result: Seq[Try[Unit]]): Future[Seq[Try[Unit]]]

  // Persistence ids whose last write is still serializing on the slow path (a tag id to look up or insert): the next
  // writes of such a persistence id wait for it, so that the writes of one persistence id reach the database in order.
  private val serializingAsynchronously = new ConcurrentHashMap[String, Future[Unit]]()

  /** @see
    *   [[org.apache.pekko.persistence.journal.AsyncWriteJournal.asyncWriteMessages(messages)]]
    */
  def asyncWriteMessages(messages: Seq[AtomicWrite]): Future[Seq[Try[Unit]]] =
    if (messages.isEmpty) Future.successful(Nil)
    else {
      val persistenceId = messages.head.persistenceId
      val previous = if (serializingAsynchronously.isEmpty) null else serializingAsynchronously.get(persistenceId)
      if (previous eq null) {
        // Fast path: serialized on the calling thread when every tag id is cached
        serializer.serializeSynchronously(messages) match {
          case Some(serialized) => writeSerialized(serialized)
          case None             => serializeAsynchronously(persistenceId, Future.unit, messages)
        }
      } else serializeAsynchronously(persistenceId, previous, messages)
    }

  private def serializeAsynchronously(
      persistenceId: String,
      previous: Future[Unit],
      messages: Seq[AtomicWrite]
  ): Future[Seq[Try[Unit]]] = {
    val serialized: Future[Seq[Try[Seq[JournalRow]]]] = previous.flatMap { _ =>
      Future.sequence {
        serializer
          .serialize(messages)
          // If serialization fails for some AtomicWrites, the other AtomicWrites may still be written
          .map(_.map(Success(_)).recover { case ex => Failure(ex) })
      }
    }
    val written = Promise[Seq[Try[Unit]]]()
    val submitted = Promise[Unit]()
    serialized.onComplete {
      case Success(serializedTries) =>
        // Submitting the rows before completing `submitted` keeps them ahead of the next write of the persistence id
        written.completeWith(writeSerialized(serializedTries))
        submitted.success(())
      case Failure(ex) =>
        written.failure(ex)
        submitted.success(())
    }(ExecutionContext.parasitic)
    val submittedFuture = submitted.future
    serializingAsynchronously.put(persistenceId, submittedFuture)
    submittedFuture.onComplete(_ => serializingAsynchronously.remove(persistenceId, submittedFuture))(
      ExecutionContext.parasitic
    )
    written.future
  }

  private def writeSerialized(serializedTries: Seq[Try[Seq[JournalRow]]]): Future[Seq[Try[Unit]]] = {
    val result = if (serializedTries.forall(_.isSuccess)) Nil else serializedTries.map(_.map(_ => ()))
    val rowsToWrite = serializedTries.flatMap(_.getOrElse(Seq.empty))
    if (rowsToWrite.isEmpty) Future.successful(result)
    else
      try writeJournalRows(rowsToWrite, result)
      catch { case NonFatal(e) => Future.failed(e) }
  }

  override def delete(persistenceId: String, maxSequenceNr: Long): Future[Unit] =
    if (logicalDelete) {
      // We only log a warning when user effectively deletes an event.
      // The rationale here is that this feature is not so broadly used and the default
      // is to have logical delete enabled.
      // We don't want to log warnings for users that are not using this,
      // so we make it happen only when effectively used.
      logWarnAboutLogicalDeletionDeprecation
      database.readers.run(connection => statements.markAsDeleted(connection, persistenceId, maxSequenceNr))
    } else {
      // We should keep journal record with highest sequence number in order to be compliant
      // with @see [[org.apache.pekko.persistence.journal.JournalSpec]]
      database.readers.run(connection => statements.hardDelete(connection, persistenceId, maxSequenceNr))
    }

  def update(persistenceId: String, sequenceNr: Long, payload: AnyRef): Future[Done] = {
    val write = PersistentRepr(payload, sequenceNr, persistenceId)
    serializer
      .serialize(write)
      .transformWith {
        case Success(row) =>
          database.readers.run { connection =>
            statements.update(connection, persistenceId, sequenceNr, row.message, row.metadata)
            Done
          }
        case Failure(_) =>
          Future.failed(
            new IllegalArgumentException(
              s"Failed to serialize ${write.getClass} for update of [$persistenceId] @ [$sequenceNr]"
            )
          )
      }(ExecutionContext.parasitic)
  }

  override def highestSequenceNr(persistenceId: String, fromSequenceNr: Long): Future[Long] =
    database.readers.run(connection => statements.highestSequenceNr(connection, persistenceId))

  // The first batch of the replay expected after a highestSequenceNrBeforeReplay, by persistence id, and the bytes
  // of the payloads they hold
  private val prefetched = new ConcurrentHashMap[String, PrefetchedBatch]()
  private val prefetchedBytes = new AtomicLong(0L)
  private val prefetchIds = new AtomicLong(0L)

  /** Reads the highest sequence number and, in the same round trip, the first batch of the replay that follows in a
    * recovery (the events from `fromSequenceNr + 1`, at most `replayBatchSize` and at most `maxPrefetch`), which
    * [[replayMessages]] then starts from: a recovery takes one round trip fewer.
    *
    * The batch is kept for the next replay of the persistence id, which uses it only if it starts from the same
    * sequence number; any other lookup of the persistence id replaces it. With `maxPrefetch` 0 (the journal knows that
    * the recovery replays nothing, `Recovery.none` say), only the highest sequence number is read. A recovery that
    * replays less than the batch leaves it unused: it is dropped after [[BaseByteArrayJournalDao.PrefetchTtl]], and no
    * batch is kept while those kept hold more than [[BaseByteArrayJournalDao.MaxPrefetchedBytes]] of payloads.
    */
  override def highestSequenceNrBeforeReplay(
      persistenceId: String,
      fromSequenceNr: Long,
      maxPrefetch: Long
  ): Future[Long] = {
    takePrefetched(persistenceId)
    val limit = math.min(replayBatchSize.toLong, maxPrefetch)
    if (
      limit <= 0L || fromSequenceNr >= Long.MaxValue - 1 ||
      prefetchedBytes.get() >= BaseByteArrayJournalDao.MaxPrefetchedBytes
    ) highestSequenceNr(persistenceId, fromSequenceNr)
    else {
      val from = math.max(1L, fromSequenceNr + 1)
      database.readers.run { connection =>
        val batch = new PrefetchedBatch(from, limit.toInt)
        val highest = statements.highestSequenceNrAndReplayed(connection, persistenceId, from, limit)(batch.add)
        keepPrefetched(persistenceId, batch)
        highest
      }
    }
  }

  /** The number of first batches kept for their replays. */
  private[dao] def prefetchedBatches: Int = prefetched.size

  private def keepPrefetched(persistenceId: String, batch: PrefetchedBatch): Unit =
    if (batch.count == 0) {
      // Even an empty batch replaces the one kept: a replay must never start from an older one
      takePrefetched(persistenceId)
      ()
    } else {
      val id = prefetchIds.incrementAndGet()
      batch.id = id
      prefetchedBytes.addAndGet(batch.bytes)
      val previous = prefetched.put(persistenceId, batch)
      if (previous ne null) prefetchedBytes.addAndGet(-previous.bytes)
      // The task holds the id, not the batch: a batch taken by its replay is not kept alive until the task runs
      mat.scheduleOnce(
        BaseByteArrayJournalDao.PrefetchTtl,
        () => {
          prefetched.computeIfPresent(
            persistenceId,
            (_, kept) =>
              if (kept.id != id) kept
              else {
                prefetchedBytes.addAndGet(-kept.bytes)
                null
              }
          )
          ()
        }
      )
      ()
    }

  private def takePrefetched(persistenceId: String): PrefetchedBatch = {
    val batch = prefetched.remove(persistenceId)
    if (batch ne null) prefetchedBytes.addAndGet(-batch.bytes)
    batch
  }

  /** Deserializes an event read by a replay (see [[JournalStatements.replayedMessagesSql]]): the default reads it as
    * the journal's own serializer writes it.
    */
  protected def deserializeReplayed(
      persistenceId: String,
      sequenceNr: Long,
      message: Array[Byte],
      metadata: String
  ): Try[PersistentRepr] =
    serializer match {
      case byteArray: ByteArrayJournalSerializer =>
        byteArray.deserializeReplayed(persistenceId, sequenceNr, message, metadata)
      case other =>
        // A serializer of its own: hand it a whole row, with what a replay does not read left empty
        import io.circe.parser.parse
        val json = if (metadata eq null) Success(io.circe.Json.Null) else parse(metadata).toTry
        json.flatMap { meta =>
          other.deserialize(JournalRow(0L, false, persistenceId, sequenceNr, message, Nil, meta)).map(_._1)
        }
    }

  override def replayMessages(persistenceId: String, fromSequenceNr: Long, toSequenceNr: Long, max: Long)(
      recoveryCallback: PersistentRepr => Unit
  ): Future[Unit] = {
    val from = math.max(1L, fromSequenceNr)
    val batch = takePrefetched(persistenceId)
    if (max <= 0L || from > toSequenceNr) Future.unit
    else if ((batch ne null) && batch.fromSequenceNr == from)
      replayPrefetched(persistenceId, batch, toSequenceNr, max, recoveryCallback)
    else new Replay(persistenceId, from, toSequenceNr, max, recoveryCallback).start()
  }

  // Replays the prefetched batch on the calling thread, then the rest from the reader threads
  private def replayPrefetched(
      persistenceId: String,
      batch: PrefetchedBatch,
      toSequenceNr: Long,
      max: Long,
      callback: PersistentRepr => Unit
  ): Future[Unit] = {
    var delivered = 0L
    var last = batch.fromSequenceNr - 1
    var i = 0
    try {
      while (i < batch.count && delivered < max && batch.sequenceNrs(i) <= toSequenceNr) {
        val sequenceNr = batch.sequenceNrs(i)
        deserializeReplayed(persistenceId, sequenceNr, batch.messages(i), batch.metadata(i)) match {
          case Success(repr) => callback(repr)
          case Failure(e)    => throw e
        }
        last = sequenceNr
        delivered += 1
        i += 1
      }
    } catch { case NonFatal(e) => return Future.failed(e) }
    // A full batch, all delivered, may have more behind it
    if (i == batch.count && batch.full && delivered < max && last < toSequenceNr)
      new Replay(persistenceId, last + 1, toSequenceNr, max - delivered, callback).start()
    else Future.unit
  }

  /** A replay: batches of at most `replayBatchSize` events, each read by one task on a reader thread, which
    * deserializes the events and calls the callback as it reads them. The next batch is queued when one completes (the
    * reader that ran it usually runs the next), so that a long replay leaves room to the reads queued meanwhile.
    */
  final private class Replay(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      max: Long,
      callback: PersistentRepr => Unit
  ) extends (Connection => Boolean) {
    private val done = Promise[Unit]()
    // Only read and written by the task of the current batch: the batches run one after the other, and queueing the
    // next one publishes them to the reader that takes it
    private var from = fromSequenceNr
    private var remaining = max
    private var last = 0L

    def start(): Future[Unit] = {
      readNextBatch()
      done.future
    }

    // Called from the completion of the previous batch: nothing may escape (the database closed meanwhile, say), or
    // the replay would never complete
    private def readNextBatch(): Unit =
      try
        database.readers
          .run(this)
          .onComplete {
            case Success(true)  => readNextBatch()
            case Success(false) => done.trySuccess(())
            case Failure(e)     => done.tryFailure(e)
          }(ExecutionContext.parasitic)
      catch { case NonFatal(e) => done.tryFailure(e) }

    // Reads one batch; true when there may be more to read
    override def apply(connection: Connection): Boolean = {
      val limit = math.min(replayBatchSize.toLong, remaining)
      val count = statements.foreachReplayed(connection, persistenceId, from, toSequenceNr, limit) {
        (sequenceNr, message, metadata) =>
          deserializeReplayed(persistenceId, sequenceNr, message, metadata) match {
            case Success(repr) => callback(repr)
            case Failure(e)    => throw e
          }
          last = sequenceNr
      }
      remaining -= count
      from = last + 1
      count == limit && remaining > 0L && last < toSequenceNr
    }
  }

  override def messages(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      max: Long
  ): Source[Try[(PersistentRepr, Long)], NotUsed] =
    // Pages of at most replayBatchSize events, read and deserialized on a reader thread
    Source
      .unfoldAsync[(Long, Long), Vector[Try[(PersistentRepr, Long)]]]((math.max(1L, fromSequenceNr), max)) {
        case (from, remaining) =>
          if (remaining <= 0L || from > toSequenceNr) Future.successful(None)
          else {
            val limit = math.min(replayBatchSize.toLong, remaining)
            database.readers.run { connection =>
              val page = Vector.newBuilder[Try[(PersistentRepr, Long)]]
              var last = 0L
              val count = statements.foreachMessage(connection, persistenceId, from, toSequenceNr, limit) { row =>
                page += serializer.deserialize(row)
                last = row.sequenceNumber
              }
              if (count == 0) None
              else Some(((last + 1, if (count < limit) 0L else remaining - count), page.result()))
            }
          }
      }
      .mapConcat(identity)
}

object BaseByteArrayJournalDao {

  /** How long the first batch of a replay read with the highest sequence number is kept for that replay. */
  val PrefetchTtl: FiniteDuration = FiniteDuration(5, java.util.concurrent.TimeUnit.SECONDS)

  /** Above this many bytes of payloads in the first batches kept for their replays, no more are kept. */
  val MaxPrefetchedBytes: Long = 32L * 1024 * 1024
}

/** The first batch of a replay, read with the highest sequence number of the persistence id: rows as a replay reads
  * them (see [[JournalStatements.replayedMessagesSql]]), from `fromSequenceNr` on, at most `limit` of them.
  */
final private[dao] class PrefetchedBatch(val fromSequenceNr: Long, limit: Int) {
  @volatile var id: Long = 0L
  private var size = 0
  private var payloadBytes = 0L
  private var _sequenceNrs = new Array[Long](math.min(limit, 16))
  private var _messages = new Array[Array[Byte]](_sequenceNrs.length)
  private var _metadata = new Array[String](_sequenceNrs.length)

  def add(sequenceNr: Long, message: Array[Byte], metadata: String): Unit = {
    if (size == _sequenceNrs.length) {
      val capacity = math.min(math.max(limit, 1), size * 2)
      _sequenceNrs = java.util.Arrays.copyOf(_sequenceNrs, capacity)
      _messages = java.util.Arrays.copyOf(_messages, capacity)
      _metadata = java.util.Arrays.copyOf(_metadata, capacity)
    }
    _sequenceNrs(size) = sequenceNr
    _messages(size) = message
    _metadata(size) = metadata
    payloadBytes += message.length
    size += 1
  }

  def count: Int = size
  def full: Boolean = size >= limit
  def bytes: Long = payloadBytes
  def sequenceNrs: Array[Long] = _sequenceNrs
  def messages: Array[Array[Byte]] = _messages
  def metadata: Array[String] = _metadata
}

trait BaseJournalDaoWithReadMessages extends JournalDaoWithReadMessages {
  import FlowControl.*

  implicit val ec: ExecutionContext
  implicit val mat: Materializer

  override def messagesWithBatch(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      batchSize: Int,
      refreshInterval: Option[(FiniteDuration, Scheduler)]
  ): Source[Try[(PersistentRepr, Long)], NotUsed] = {

    Source
      .unfoldAsync[(Long, FlowControl), Seq[Try[(PersistentRepr, Long)]]]((Math.max(1, fromSequenceNr), Continue)) {
        case (from, control) =>
          def retrieveNextBatch(): Future[Option[((Long, FlowControl), Seq[Try[(PersistentRepr, Long)]])]] = {
            for {
              xs <- messages(persistenceId, from, toSequenceNr, batchSize).runWith(Sink.seq)
            } yield {
              val hasMoreEvents = xs.size == batchSize
              // Events are ordered by sequence number, therefore the last one is the largest)
              val lastSeqNrInBatch: Option[Long] = xs.lastOption match {
                case Some(Success((repr, _))) => Some(repr.sequenceNr)
                case Some(Failure(e))         => throw e // fail the returned Future
                case None                     => None
              }
              val hasLastEvent = lastSeqNrInBatch.exists(_ >= toSequenceNr)
              val nextControl: FlowControl =
                if (hasLastEvent || from > toSequenceNr) Stop
                else if (hasMoreEvents) Continue
                else if (refreshInterval.isEmpty) Stop
                else ContinueDelayed

              val nextFrom: Long = lastSeqNrInBatch match {
                // Continue querying from the last sequence number (the events are ordered)
                case Some(lastSeqNr) => lastSeqNr + 1
                case None            => from
              }
              Some((nextFrom, nextControl), xs)
            }
          }

          control match {
            case Stop            => Future.successful(None)
            case Continue        => retrieveNextBatch()
            case ContinueDelayed =>
              val (delay, scheduler) = refreshInterval.get
              org.apache.pekko.pattern.after(delay, scheduler)(retrieveNextBatch())
          }
      }
      .mapConcat(identity)
  }
}
