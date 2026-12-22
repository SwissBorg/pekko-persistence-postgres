/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres
package query.dao

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.Scheduler
import org.apache.pekko.persistence.PersistentRepr
import org.apache.pekko.persistence.postgres.config.ReadJournalConfig
import org.apache.pekko.persistence.postgres.db.{Jdbc, PostgresDatabase, ReaderPool, RowCodecs, Sql}
import org.apache.pekko.persistence.postgres.journal.dao.{FlowControl, JournalStatements}
import org.apache.pekko.persistence.postgres.journal.dao.JournalStatements.JournalMetadata
import org.apache.pekko.persistence.postgres.serialization.FlowPersistentReprSerializer
import org.apache.pekko.persistence.postgres.tag.TagIdResolver
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source

import java.sql.{Connection, PreparedStatement, ResultSet}
import scala.collection.immutable.*
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.FiniteDuration
import scala.util.{Failure, Success, Try}

/** The queries of the read journal, on the reader threads of its database.
  *
  * Each query is one statement, one round trip, run on a reader thread in auto-commit mode; the rows are deserialized
  * on that thread and the returned future completes there, so a poll of a live query costs no thread hop besides
  * handing the statement to the reader. The Sources of [[ReadJournalDao]] run their query when they are materialized;
  * the polls of the read journal's queries (the batch methods, and each batch of [[messagesWithBatch]]) materialize no
  * stream.
  */
trait BaseByteArrayReadJournalDao extends ReadJournalDao {
  import BaseByteArrayReadJournalDao.*

  def database: PostgresDatabase
  def queries: ReadJournalQueries
  def serializer: FlowPersistentReprSerializer[JournalRow]
  def tagIdResolver: TagIdResolver
  def readJournalConfig: ReadJournalConfig
  implicit val ec: ExecutionContext
  implicit val mat: Materializer

  private lazy val readers: ReaderPool = database.readers

  /** Whether the journal metadata row is read with a statement of its own, before the journal: the partitioned layout
    * does this with `use-journal-metadata`, as its recoveries do, since a statement reading both locks every partition
    * (see [[JournalStatements.highestSequenceNr]]).
    */
  protected def readsJournalMetadataApart: Boolean = false

  // For the highest sequence number of a persistence id and the journal metadata row of the windows: the journal's own
  // statements, so the same texts (and pganalyze series) as its recoveries
  protected lazy val journalStatements = new JournalStatements(
    readJournalConfig.journalTableConfiguration,
    readJournalConfig.journalMetadataTableConfiguration,
    readJournalConfig.useJournalMetadata,
    minOrderingFromMetadata = readsJournalMetadataApart
  )

  override def allPersistenceIdsSource(max: Long): Source[String, NotUsed] =
    Source
      .lazyFuture { () =>
        readers.run { connection =>
          query(connection, queries.allPersistenceIdsDistinct)(_.setLong(1, max))(_.getString(1))
        }
      }
      .mapConcat(identity)

  override def eventsByTag(
      tag: String,
      offset: Long,
      maxOffset: Long,
      max: Long
  ): Source[Try[(PersistentRepr, Long)], NotUsed] =
    Source.lazyFuture(() => readEventsByTag(tag, offset, maxOffset)).mapConcat(identity)

  override def eventsByTagBatch(tag: String, offset: Long, maxOffset: Long, max: Long)(implicit
      mat: Materializer
  ): Future[Seq[Try[(PersistentRepr, Long)]]] =
    readEventsByTag(tag, offset, maxOffset)

  // The events of the tag in the window, which bounds the result (`max` is not needed)
  private def readEventsByTag(tag: String, offset: Long, maxOffset: Long): Future[Seq[Try[(PersistentRepr, Long)]]] =
    tagIdResolver.cachedIdsFor(Set(tag)) match {
      case Some(tagId :: Nil) => readEventsByTagId(tagId, offset, maxOffset)
      case _                  =>
        tagIdResolver
          .lookupIdFor(tag)
          .flatMap {
            case Some(tagId) => readEventsByTagId(tagId, offset, maxOffset)
            case None        => Future.successful(Nil)
          }(ExecutionContext.parasitic)
    }

  private def readEventsByTagId(tagId: Int, offset: Long, maxOffset: Long): Future[Seq[Try[(PersistentRepr, Long)]]] =
    readers.run { connection =>
      val rows = query(connection, queries.eventsByTag) { ps =>
        RowCodecs.setTags(ps, 1, tagId :: Nil)
        ps.setLong(2, offset)
        ps.setLong(3, maxOffset)
      }(RowCodecs.readJournalRow)
      deserialize(rows)
    }

  override def messages(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      max: Long
  ): Source[Try[(PersistentRepr, Long)], NotUsed] =
    Source
      .lazyFuture(() =>
        // From the first event at the earliest: a window would take the sequence numbers below 1 for missing events
        readMessagesBatch(persistenceId, math.max(1L, fromSequenceNr), toSequenceNr, max, Position.Start)
      )
      .mapConcat(_._1)

  /** The events of a persistence id, `batchSize` at a time: one query per batch, as many as needed, then (with a
    * `refreshInterval`) one every interval for the events persisted later.
    */
  override def messagesWithBatch(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      batchSize: Int,
      refreshInterval: Option[(FiniteDuration, Scheduler)]
  ): Source[Try[(PersistentRepr, Long)], NotUsed] = {
    import FlowControl.*
    // The state between batches: next sequence number, what to do next, where the batches read (see Position)
    type State = (Long, FlowControl, Position)
    Source
      .unfoldAsync[State, Seq[Try[(PersistentRepr, Long)]]]((math.max(1L, fromSequenceNr), Continue, Position.Start)) {
        case (from, control, position) =>
          def retrieveNextBatch(): Future[Option[(State, Seq[Try[(PersistentRepr, Long)]])]] =
            if (from > toSequenceNr) Future.successful(Some(((from, Stop, position), Nil)))
            else
              readMessagesBatch(persistenceId, from, toSequenceNr, batchSize, position).map { case (xs, nextPosition) =>
                val hasMoreEvents = xs.size == batchSize
                // Events are ordered by sequence number, therefore the last one is the largest
                val lastSeqNrInBatch: Option[Long] = xs.lastOption match {
                  case Some(Success((repr, _))) => Some(repr.sequenceNr)
                  case Some(Failure(e))         => throw e // fail the returned Future
                  case None                     => None
                }
                val hasLastEvent = lastSeqNrInBatch.exists(_ >= toSequenceNr)
                val nextControl: FlowControl =
                  if (hasLastEvent) Stop
                  else if (hasMoreEvents) Continue
                  else if (refreshInterval.isEmpty) Stop
                  else ContinueDelayed
                // Continue querying from the last sequence number (the events are ordered)
                val nextFrom = lastSeqNrInBatch.fold(from)(_ + 1)
                Some(((nextFrom, nextControl, nextPosition), xs))
              }(ExecutionContext.parasitic)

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

  /** One batch of the events of a persistence id on a reader, and where the next batch reads.
    *
    * With partition windows, the batch bounds them with the persistence id's journal metadata row (see
    * [[windowMetadata]]). It reads the row first unless the query has one from an earlier batch and the batch ends
    * within its highest sequence number: the events up to that one were stored when the row was read, inside its
    * orderings. A batch that could read past it reads the row again, so that it also delivers the events written since
    * and does not take the row's last event for the end of the events. A batch beyond the persistence id's highest
    * sequence number (or `toSequenceNr`) stops there, without reading events: one statement for a poll that finds no
    * new event. The batch reads the window of [[Position.window]] (see [[readWindow]]), which only returns the events
    * that follow the last one delivered without a gap: those are the first events the query without window would
    * return, as a persistence id's sequence numbers are unique. It stops there when the batch is full, or when the next
    * sequence number is beyond the row's highest one or `toSequenceNr`: no event is left out then. Otherwise (a gap, or
    * fewer events than the highest sequence number promises) it reads on from the first missing event with the next
    * window, then with the statement bounded by the persistence id's lowest ordering, which also crosses the
    * persistence id's own gaps.
    */
  private def readMessagesBatch(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      max: Long,
      position: Position
  ): Future[(Seq[Try[(PersistentRepr, Long)]], Position)] =
    readers.run { connection =>
      val delivered = Vector.newBuilder[JournalRow]
      var next = fromSequenceNr
      var count = 0L
      var window = position.window
      var missedAt = position.missedAt
      var minOrdering = position.minOrdering
      var metadata = position.metadata
      var metadataRead = false
      var complete = false
      // The last sequence number the batch can deliver, without overflow: `max` may be Long.MaxValue
      val end = if (toSequenceNr - next < max) toSequenceNr else next + max - 1
      if (window < partitionWindows.size && metadata.forall(end > _.maxSequenceNr)) {
        metadata = windowMetadata(connection, persistenceId)
        metadataRead = true
        metadata match {
          case None =>
            // No journal metadata row: no window to read
            window = partitionWindows.size
            if (missedAt.isEmpty) missedAt = Some(next)
          case Some(row) =>
            minOrdering = Some(row.minOrdering)
            complete = next > math.min(toSequenceNr, row.maxSequenceNr)
        }
      }
      while (!complete && window < partitionWindows.size) {
        val row = metadata.get
        // Up to `end`: the events beyond it could only follow a gap, where the window stops
        val events = readWindow(connection, persistenceId, next, end, max - count, row, partitionWindows(window))
        delivered ++= events
        next += events.size
        count += events.size
        complete = count == max || next > math.min(toSequenceNr, row.maxSequenceNr)
        if (!complete) {
          window += 1
          if (missedAt.isEmpty) missedAt = Some(next)
        }
      }
      if (!complete) {
        val lowest = if (metadataRead) minOrdering else minOrdering.orElse(lookupMinOrdering(connection, persistenceId))
        minOrdering = lowest
        delivered ++= readMessages(connection, persistenceId, next, toSequenceNr, max - count, lowest)
      }
      val rows = delivered.result()
      val nextFrom = rows.lastOption.fold(fromSequenceNr)(_.sequenceNumber + 1)
      // Once the query has read past where the windows missed and caught up with the events (a batch that is not full),
      // the next batches read with the first window again; until then they keep the window they reached, so that a
      // query reading old events does not pay the windows' statements on every batch
      val nextPosition =
        if (rows.size < max && missedAt.exists(_ < nextFrom)) Position(minOrdering, 0, None, metadata)
        else Position(minOrdering, window, missedAt, metadata)
      (deserialize(rows), nextPosition)
    }

  // The events of a persistence id, bounded by its lowest ordering when it is known
  private[dao] def readMessages(
      connection: Connection,
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      max: Long,
      minOrdering: Option[Long]
  ): Vector[JournalRow] =
    minOrdering match {
      case None =>
        query(connection, queries.messagesQuery) { ps =>
          setMessagesParameters(ps, persistenceId, fromSequenceNr, toSequenceNr)
          ps.setLong(4, max)
        }(RowCodecs.readJournalRow)
      case Some(lowest) =>
        customPlannedQuery(connection, queries.messagesMinOrderingBoundedQuery) { ps =>
          setMessagesParameters(ps, persistenceId, fromSequenceNr, toSequenceNr)
          ps.setLong(4, lowest)
          ps.setLong(5, max)
        }
    }

  /** The journal rows of a statement whose parameters bound `ordering`, sent unnamed so that Postgres plans it with
    * their values on every execution: a generic plan would open and lock every partition (see
    * [[JournalStatements.prepareCustomPlanned]]).
    */
  protected def customPlannedQuery(connection: Connection, sql: Sql)(
      setParameters: PreparedStatement => Unit
  ): Vector[JournalRow] =
    customPlannedQueryWhile(connection, sql)(setParameters)(_ => true)

  /** As [[customPlannedQuery]], up to the first row that `accept` refuses, which is left out: the rows after it are not
    * decoded, though the driver has fetched them.
    */
  protected def customPlannedQueryWhile(connection: Connection, sql: Sql)(
      setParameters: PreparedStatement => Unit
  )(accept: JournalRow => Boolean): Vector[JournalRow] =
    readRows(JournalStatements.prepareCustomPlanned(connection, sql))(setParameters)(RowCodecs.readJournalRow)(accept)

  // As Jdbc.query, which reads the rows through the proxies of the pool
  private def query[A](connection: Connection, sql: Sql)(setParameters: PreparedStatement => Unit)(
      readRow: ResultSet => A
  ): Vector[A] =
    readRows(Jdbc.prepare(connection, sql))(setParameters)(readRow)(_ => true)

  // Runs and closes a prepared statement. Its rows, up to the first one `accept` refuses, are read from the driver's
  // own result set (see JournalStatements.driverResultSet): a batch of events is up to hundreds of rows of 7 columns.
  private def readRows[A](ps: PreparedStatement)(setParameters: PreparedStatement => Unit)(readRow: ResultSet => A)(
      accept: A => Boolean
  ): Vector[A] =
    try {
      setParameters(ps)
      val rs = ps.executeQuery()
      try {
        val driverRows = JournalStatements.driverResultSet(rs)
        val rows = Vector.newBuilder[A]
        var accepted = true
        while (accepted && driverRows.next()) {
          val row = readRow(driverRows)
          accepted = accept(row)
          if (accepted) rows += row
        }
        rows.result()
      } finally rs.close()
    } finally ps.close()

  // The persistence id and sequence number range, the first parameters of the queries of the events of a persistence id
  private def setMessagesParameters(
      ps: PreparedStatement,
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long
  ): Unit = {
    ps.setString(1, persistenceId)
    ps.setLong(2, fromSequenceNr)
    ps.setLong(3, toSequenceNr)
  }

  /** The lowest ordering of the events of a persistence id, if this layout can know it cheaply: the queries of the
    * events of the persistence id then filter on it, which lets the planner skip partitions. Called on a reader thread
    * before a query of events, until it returns a value, which the later batches of the same query reuse (it never
    * grows). None by default.
    */
  protected[dao] def lookupMinOrdering(connection: Connection, persistenceId: String): Option[Long] = None

  /** The partition windows of the queries of the events of a persistence id, increasing (see [[readMessagesBatch]]);
    * none by default.
    */
  protected def partitionWindows: Vector[Int] = Vector.empty

  /** On a reader thread: the persistence id's journal metadata row, which bounds the windows, if it has one. Only
    * called with [[partitionWindows]].
    */
  protected[dao] def windowMetadata(connection: Connection, persistenceId: String): Option[JournalMetadata] =
    journalStatements.journalMetadata(connection, persistenceId)

  /** On a reader thread: the events of a persistence id in a window of the last `partitions` partitions of its events,
    * as its journal metadata row bounds them, by sequence number, at most `max`. Only the events from `fromSequenceNr`
    * on that follow each other without a gap: the result stops at the first sequence number missing from the window.
    * Only called with [[partitionWindows]].
    */
  protected[dao] def readWindow(
      connection: Connection,
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      max: Long,
      metadata: JournalMetadata,
      partitions: Int
  ): Vector[JournalRow] = Vector.empty

  override def journalSequence(offset: Long, limit: Long): Source[Long, NotUsed] =
    Source.lazyFuture(() => readOrderings(offset, limit)).mapConcat(identity)

  override def journalSequenceBatch(offset: Long, limit: Long)(implicit mat: Materializer): Future[Seq[Long]] =
    readOrderings(offset, limit)

  private def readOrderings(offset: Long, limit: Long): Future[Seq[Long]] =
    readers.run { connection =>
      query(connection, queries.orderingByOrdering) { ps =>
        ps.setLong(1, offset)
        ps.setLong(2, limit)
      }(_.getLong(1))
    }

  override def lastSequenceNumber(persistenceId: String): Future[Option[Long]] =
    readers.run { connection =>
      // Sequence numbers start at 1: 0 means the journal knows no event of the persistence id
      val highest = highestSequenceNr(connection, persistenceId)
      if (highest > 0L) Some(highest) else None
    }

  /** The highest sequence number of a persistence id, 0 without events. */
  private[dao] def highestSequenceNr(connection: Connection, persistenceId: String): Long =
    journalStatements.highestSequenceNr(connection, persistenceId)

  override def maxJournalSequence(): Future[Long] =
    readers.run { connection =>
      // An empty journal's NULL reads as 0, which getLong returns for a SQL NULL
      Jdbc.option(connection, queries.maxOrdering)(Jdbc.NoParameters)(_.getLong(1)).getOrElse(0L)
    }

  private def deserialize(rows: Vector[JournalRow]): Vector[Try[(PersistentRepr, Long)]] =
    rows.map(serializer.deserialize)
}

object BaseByteArrayReadJournalDao {

  /** Where the batches of a query of the events of a persistence id read: the persistence id's lowest ordering once
    * known, the index of the partition window the next batch reads first (the number of windows: none), the sequence
    * number from which the windows missed events since they last read the first window, and the journal metadata row
    * the windows were last bounded with.
    */
  final case class Position(
      minOrdering: Option[Long],
      window: Int,
      missedAt: Option[Long],
      metadata: Option[JournalMetadata]
  )

  object Position {
    val Start: Position = Position(None, 0, None, None)
  }
}
