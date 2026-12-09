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
import org.apache.pekko.persistence.postgres.serialization.FlowPersistentReprSerializer
import org.apache.pekko.persistence.postgres.tag.TagIdResolver
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source

import java.sql.{Connection, PreparedStatement}
import scala.collection.immutable.*
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.FiniteDuration
import scala.util.{Failure, Success, Try}

/** The queries of the read journal, on the reader threads of its database.
  *
  * Each query is one statement, one round trip, run on a reader thread's pinned connection in auto-commit mode; the
  * rows are deserialized on that thread and the returned future completes there, so a poll of a live query costs no
  * thread hop besides handing the statement to the reader. The Sources of [[ReadJournalDao]] run their query when they
  * are materialized; the polls of the read journal's queries (the batch methods, and each batch of
  * [[messagesWithBatch]]) materialize no stream.
  */
trait BaseByteArrayReadJournalDao extends ReadJournalDao {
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

  // For the highest sequence number of a persistence id: the statements the journal of this layout runs for it
  private lazy val journalStatements = new JournalStatements(
    readJournalConfig.journalTableConfiguration,
    readJournalConfig.journalMetadataTableConfiguration,
    readJournalConfig.useJournalMetadata,
    minOrderingFromMetadata = readsJournalMetadataApart
  )

  override def allPersistenceIdsSource(max: Long): Source[String, NotUsed] =
    Source
      .lazyFuture { () =>
        readers.run { connection =>
          Jdbc.query(connection, queries.allPersistenceIdsDistinct)(_.setLong(1, max))(_.getString(1))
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
      val rows = Jdbc.query(connection, queries.eventsByTag) { ps =>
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
      .lazyFuture(() => readMessagesBatch(persistenceId, fromSequenceNr, toSequenceNr, max, None))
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
    // The state between batches: next sequence number, what to do next, the lowest ordering of the persistence id
    // once known (see `lookupMinOrdering`)
    type State = (Long, FlowControl, Option[Long])
    Source
      .unfoldAsync[State, Seq[Try[(PersistentRepr, Long)]]]((math.max(1L, fromSequenceNr), Continue, None)) {
        case (from, control, minOrdering) =>
          def retrieveNextBatch(): Future[Option[(State, Seq[Try[(PersistentRepr, Long)]])]] =
            if (from > toSequenceNr) Future.successful(Some(((from, Stop, minOrdering), Nil)))
            else
              readMessagesBatch(persistenceId, from, toSequenceNr, batchSize, minOrdering).map {
                case (xs, knownMinOrdering) =>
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
                  Some(((nextFrom, nextControl, knownMinOrdering), xs))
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

  // One query on a reader: the events, and the lowest ordering of the persistence id if it is known
  private def readMessagesBatch(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      max: Long,
      minOrdering: Option[Long]
  ): Future[(Seq[Try[(PersistentRepr, Long)]], Option[Long])] =
    readers.run { connection =>
      val knownMinOrdering = minOrdering.orElse(lookupMinOrdering(connection, persistenceId))
      (
        deserialize(readMessages(connection, persistenceId, fromSequenceNr, toSequenceNr, max, knownMinOrdering)),
        knownMinOrdering
      )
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
        Jdbc.query(connection, queries.messagesQuery) { ps =>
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
  ): Vector[JournalRow] = {
    val ps = JournalStatements.prepareCustomPlanned(connection, sql)
    try {
      setParameters(ps)
      val rs = ps.executeQuery()
      try {
        val rows = Vector.newBuilder[JournalRow]
        while (rs.next()) rows += RowCodecs.readJournalRow(rs)
        rows.result()
      } finally rs.close()
    } finally ps.close()
  }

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

  override def journalSequence(offset: Long, limit: Long): Source[Long, NotUsed] =
    Source.lazyFuture(() => readOrderings(offset, limit)).mapConcat(identity)

  override def journalSequenceBatch(offset: Long, limit: Long)(implicit mat: Materializer): Future[Seq[Long]] =
    readOrderings(offset, limit)

  private def readOrderings(offset: Long, limit: Long): Future[Seq[Long]] =
    readers.run { connection =>
      Jdbc.query(connection, queries.orderingByOrdering) { ps =>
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
