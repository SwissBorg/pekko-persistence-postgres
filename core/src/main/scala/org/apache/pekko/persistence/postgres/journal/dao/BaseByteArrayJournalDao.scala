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

  /** The windows, in partitions back from a persistence id's last event, a replay reads first, narrowest first (see
    * [[Replay]]): none but in the partitioned layout with the journal metadata table.
    */
  protected def replayPartitionWindows: Vector[Int] = Vector.empty

  /** The orderings per partition of the [[replayPartitionWindows]]. */
  protected def replayPartitionSize: Long = 0L

  // The windows' bounds need the journal metadata row and a partition size, which a DAO may override apart
  private lazy val replayWindows =
    if (minOrderingFromMetadata && replayPartitionSize > 0L) replayPartitionWindows else Vector.empty

  // The journal metadata rows of the recoveries between their highest sequence number read and their replay
  private lazy val replayMetadata = new ReplayMetadataCache(ReplayMetadataCache.DefaultSlotCount)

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

  /** With [[minOrderingFromMetadata]], the journal metadata row read for the highest sequence number is kept for the
    * replay that follows it in a recovery (see [[Replay]]).
    */
  override def highestSequenceNr(persistenceId: String, fromSequenceNr: Long): Future[Long] =
    database.readers.run { connection =>
      if (!minOrderingFromMetadata) statements.highestSequenceNr(connection, persistenceId)
      else {
        val metadata = statements.journalMetadata(connection, persistenceId)
        replayMetadata.put(persistenceId, metadata)
        metadata match {
          case Some(row) => row.maxSequenceNr
          case None      => statements.journalHighestSequenceNr(connection, persistenceId)
        }
      }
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
    if (max <= 0L || from > toSequenceNr) Future.unit
    else new Replay(persistenceId, from, toSequenceNr, max, recoveryCallback).start()
  }

  /** A replay: batches of at most `replayBatchSize` events, each read by one task on a reader thread, which
    * deserializes the events and calls the callback as it reads them. The next batch is queued when one completes (the
    * reader that ran it usually runs the next), so that a long replay leaves room to the reads queued meanwhile.
    *
    * With [[replayPartitionWindows]], a batch first reads only the last partitions of the persistence id's events (see
    * [[JournalStatements.replayedMessagesInWindowSql]]), so that replaying the events after a snapshot does not reach
    * back to the persistence id's first event. A window may leave events out: those whose `ordering` is below it, which
    * happens when the events to replay span more partitions, or when `ordering` does not grow with the sequence number
    * (two live actors that shared the persistence id, or events copied into the journal in another order). So a batch
    * only delivers the events that follow the last one delivered without a gap: those are the events the statement
    * without window reads first, in the same order. At a gap, or when the events stop short of the batch's last
    * sequence number, the batch leaves the other events of the window (Postgres has sent them) and reads on from there:
    * with the next wider window if this one delivered no event, otherwise, as in the end, with the statement without
    * window, which also delivers across the gaps of the persistence id itself (rejected writes, deleted events). A
    * window that delivered an event usually holds all the later ones, so that a wider one would miss the same; the
    * statement without window cannot be spared, as only it tells such a gap from an event below the windows.
    *
    * The next batch reads the window that delivered the last event, or, after the statement without window, the
    * narrowest one that holds the last event's `ordering`: none while the events are below the windows, so that a
    * replay of old events does not pay the windows' statements on every batch, nor once they are beyond the row's
    * `max_ordering`. Whichever it reads, the replay delivers what the statement without window does.
    *
    * The bounds of the windows, and that of the statement without window (the persistence id's `min_ordering`), come
    * from the persistence id's journal metadata row as parameters, so that Postgres leaves the partitions outside them
    * out of the plan and opens and locks only the others: computed in the statement, they would only let Postgres skip
    * the others when it runs it, after opening and locking every partition and index (see
    * [[JournalStatements.prepareCustomPlanned]]). The row is the one the recovery's highest sequence number read looked
    * up just before, when [[ReplayMetadataCache]] still holds it, or else the first batch looks it up. Without a row,
    * the replay reads without window. The bounds are as old as the row: events written since may be beyond them, which
    * the replay reads on at, as at any event a window leaves out.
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
    // The index in replayWindows of the window a batch reads first; replayWindows.length: none
    private var window = 0
    // The persistence id's journal metadata row, which bounds the windows and `min_ordering`: for the first batch
    private var metadataRead = !minOrderingFromMetadata
    private var metadata: Option[JournalStatements.JournalMetadata] = None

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
      // The last event of the batch, if the persistence id has no gap from `from` on
      val end = if (toSequenceNr - from < limit) toSequenceNr else from + limit - 1
      var count = 0L
      if (!metadataRead) {
        metadata = replayMetadata.take(persistenceId).getOrElse(statements.journalMetadata(connection, persistenceId))
        // Without a row, nothing bounds a window
        if (metadata.isEmpty) window = replayWindows.length
        metadataRead = true
      }
      while (window < replayWindows.length && from <= end) {
        val row = metadata.get
        val delivered = statements.foreachReplayedInWindow(
          connection,
          persistenceId,
          from,
          end,
          limit - count,
          windowStart(row, replayWindows(window)),
          row.maxOrdering
        ) { (sequenceNr, message, eventMetadata) =>
          // At a gap, the events in between may be below the window
          if (sequenceNr != from) false
          else {
            deliver(sequenceNr, message, eventMetadata)
            true
          }
        }
        count += delivered
        if (from <= end) window = if (delivered > 0) replayWindows.length else window + 1
      }
      if (from <= end && !minOrderingFromMetadata)
        count += statements.foreachReplayed(connection, persistenceId, from, toSequenceNr, limit - count)(deliver)
      else if (from <= end) {
        val lowest = metadata.fold(Long.MinValue)(_.minOrdering)
        val read =
          statements.foreachReplayedFromOrdering(connection, persistenceId, from, toSequenceNr, limit - count, lowest)(
            deliver
          )
        count += read.count
        metadata.foreach(row => window = windowOf(row, read.lastOrdering))
      }
      remaining -= count
      count == limit && remaining > 0L && from <= toSequenceNr
    }

    // The lowest ordering of a window: the start of the partition of the persistence id's last event, `partitions` - 1
    // partitions back, not below its first event
    private def windowStart(row: JournalStatements.JournalMetadata, partitions: Int): Long =
      math.max(row.minOrdering, (row.maxOrdering / replayPartitionSize - (partitions - 1)) * replayPartitionSize)

    // The index of the narrowest window that holds an ordering with events of the persistence id after it;
    // replayWindows.length: none
    private def windowOf(row: JournalStatements.JournalMetadata, ordering: Long): Int = {
      val narrowest =
        if (ordering >= row.maxOrdering) -1
        else replayWindows.indexWhere(partitions => ordering >= windowStart(row, partitions))
      if (narrowest < 0) replayWindows.length else narrowest
    }

    private def deliver(sequenceNr: Long, message: Array[Byte], eventMetadata: String): Unit = {
      deserializeReplayed(persistenceId, sequenceNr, message, eventMetadata) match {
        case Success(repr) => callback(repr)
        case Failure(e)    => throw e
      }
      from = sequenceNr + 1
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
