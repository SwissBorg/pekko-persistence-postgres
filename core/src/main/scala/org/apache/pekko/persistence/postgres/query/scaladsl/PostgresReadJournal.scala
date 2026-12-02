/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.query
package scaladsl

import com.typesafe.config.Config
import org.apache.pekko.NotUsed
import org.apache.pekko.actor.{ExtendedActorSystem, Scheduler}
import org.apache.pekko.persistence.{Persistence, PersistentRepr}
import org.apache.pekko.persistence.postgres.config.ReadJournalConfig
import org.apache.pekko.persistence.postgres.db.{DatabaseExtension, PostgresDatabase}
import org.apache.pekko.persistence.postgres.journal.dao.FlowControl
import org.apache.pekko.persistence.postgres.query.JournalSequenceActor.{
  AwaitMaxOrderingId,
  GetMaxOrderingId,
  MaxOrderingId
}
import org.apache.pekko.persistence.postgres.query.dao.ReadJournalDao
import org.apache.pekko.persistence.postgres.tag.{CachedTagIdResolver, SimpleTagDao, TagIdResolver}
import org.apache.pekko.persistence.postgres.util.PluginClasses
import org.apache.pekko.persistence.query.{EventEnvelope, Offset, Sequence}
import org.apache.pekko.persistence.query.scaladsl.*
import org.apache.pekko.serialization.{Serialization, SerializationExtension}
import org.apache.pekko.stream.{Materializer, SystemMaterializer}
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.Timeout
import org.slf4j.LoggerFactory

import scala.collection.immutable.*
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.*

object PostgresReadJournal {
  final val Identifier = "postgres-read-journal"
}

class PostgresReadJournal(config: Config, configPath: String)(implicit val system: ExtendedActorSystem)
    extends ReadJournal
    with CurrentPersistenceIdsQuery
    with PersistenceIdsQuery
    with CurrentEventsByPersistenceIdQuery
    with EventsByPersistenceIdQuery
    with CurrentEventsByTagQuery
    with EventsByTagQuery
    with CurrentLastSequenceNumberByPersistenceIdQuery {

  private val log = LoggerFactory.getLogger(this.getClass)

  implicit val ec: ExecutionContext = system.dispatcher
  implicit val mat: Materializer = SystemMaterializer(system).materializer
  val readJournalConfig = new ReadJournalConfig(config)

  private val writePluginId = config.getString("write-plugin")
  // If 'config' is empty, or if the plugin reference is not found, then the write plugin will be resolved from the
  // ActorSystem configuration. Otherwise, it will be resolved from the provided 'config'.
  private val eventAdapters = Persistence(system).adaptersFor(writePluginId, config)

  /** The database the queries run on: the plugin's own, or a shared one (`use-shared-db`). */
  val database: PostgresDatabase = DatabaseExtension(system).database(config)

  val readJournalDao: ReadJournalDao = {
    val tagIdResolver = new CachedTagIdResolver(
      new SimpleTagDao(database, readJournalConfig.tagsTableConfiguration),
      readJournalConfig.tagsConfig
    )
    if (readJournalConfig.addShutdownHook && database.allowShutdown) {
      system.registerOnTermination {
        database.close()
      }
    }
    val fqcn = readJournalConfig.pluginConfig.dao
    val args = Seq(
      (classOf[PostgresDatabase], database),
      (classOf[ReadJournalConfig], readJournalConfig),
      (classOf[Serialization], SerializationExtension(system)),
      (classOf[TagIdResolver], tagIdResolver),
      (classOf[ExecutionContext], ec),
      (classOf[Materializer], mat)
    )
    PluginClasses.create[ReadJournalDao](system, fqcn, args, "postgres-read-journal.dao")
  }

  // Started lazily to prevent the actor for querying the db if no eventsByTag queries are used
  private[query] lazy val journalSequenceActor = system.systemActorOf(
    JournalSequenceActor.props(readJournalDao, readJournalConfig.journalSequenceRetrievalConfiguration),
    s"$configPath.pekko-persistence-postgres-journal-sequence-actor"
  )
  private val delaySource =
    Source.tick(readJournalConfig.refreshInterval, readJournalConfig.refreshInterval, 0).take(1)

  /** Same type of query as `persistenceIds` but the event stream is completed immediately when it reaches the end of
    * the "result set". Events that are stored after the query is completed are not included in the event stream.
    */
  override def currentPersistenceIds(): Source[String, NotUsed] =
    readJournalDao.allPersistenceIdsSource(Long.MaxValue)

  /** `persistenceIds` is used to retrieve a stream of all `persistenceId`s as strings.
    *
    * The stream guarantees that a `persistenceId` is only emitted once and there are no duplicates. Order is not
    * defined. Multiple executions of the same stream (even bounded) may emit different sequence of `persistenceId`s.
    *
    * The stream is not completed when it reaches the end of the currently known `persistenceId`s, but it continues to
    * push new `persistenceId`s when new events are persisted. Corresponding query that is completed when it reaches the
    * end of the currently known `persistenceId`s is provided by `currentPersistenceIds`.
    */
  override def persistenceIds(): Source[String, NotUsed] =
    Source
      .repeat(0)
      .flatMapConcat(_ => delaySource.flatMapConcat(_ => currentPersistenceIds()))
      .statefulMap(() => Set.empty[String])(
        (knownIds, id) => {
          (knownIds + id, if (knownIds.contains(id)) None else Some(id))
        },
        _ => None
      )
      .collect { case Some(id) => id }

  private def adaptEvents(repr: PersistentRepr): Seq[PersistentRepr] = {
    val adapter = eventAdapters.get(repr.payload.getClass)
    adapter.fromJournal(repr.payload, repr.manifest).events.map(repr.withPayload)
  }

  /** Same type of query as `eventsByPersistenceId` but the event stream is completed immediately when it reaches the
    * end of the "result set". Events that are stored after the query is completed are not included in the event stream.
    */
  override def currentEventsByPersistenceId(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long
  ): Source[EventEnvelope, NotUsed] =
    eventsByPersistenceIdSource(persistenceId, fromSequenceNr, toSequenceNr, None)

  /** `eventsByPersistenceId` is used to retrieve a stream of events for a particular persistenceId.
    *
    * The `EventEnvelope` contains the event and provides `persistenceId` and `sequenceNr` for each event. The
    * `sequenceNr` is the sequence number for the persistent actor with the `persistenceId` that persisted the event.
    * The `persistenceId` + `sequenceNr` is an unique identifier for the event.
    *
    * `fromSequenceNr` and `toSequenceNr` can be specified to limit the set of returned events. The `fromSequenceNr` and
    * `toSequenceNr` are inclusive.
    *
    * The `EventEnvelope` also provides the `offset` that corresponds to the `ordering` column in the Journal table. The
    * `ordering` is a sequential id number that uniquely identifies the position of each event, also across different
    * `persistenceId`. The `Offset` type is `org.apache.pekko.persistence.query.Sequence` with the `ordering` as the
    * offset value. This is the same `ordering` number as is used in the offset of the `eventsByTag` query.
    *
    * The returned event stream is ordered by `sequenceNr`.
    *
    * Causality is guaranteed (`sequenceNr`s of events for a particular `persistenceId` are always ordered in a sequence
    * monotonically increasing by one). Multiple executions of the same bounded stream are guaranteed to emit exactly
    * the same stream of events.
    *
    * The stream is not completed when it reaches the end of the currently stored events, but it continues to push new
    * events when new events are persisted. Corresponding query that is completed when it reaches the end of the
    * currently stored events is provided by `currentEventsByPersistenceId`.
    */
  override def eventsByPersistenceId(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long
  ): Source[EventEnvelope, NotUsed] =
    eventsByPersistenceIdSource(
      persistenceId,
      fromSequenceNr,
      toSequenceNr,
      Some(readJournalConfig.refreshInterval -> system.scheduler)
    )

  private def eventsByPersistenceIdSource(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      refreshInterval: Option[(FiniteDuration, Scheduler)]
  ): Source[EventEnvelope, NotUsed] = {
    val batchSize = readJournalConfig.maxBufferSize
    readJournalDao
      .messagesWithBatch(persistenceId, fromSequenceNr, toSequenceNr, batchSize, refreshInterval)
      // One stage (fewer stages to materialize per query): a deserialization failure fails the stream
      .mapConcat { reprAndOrdNr =>
        val (repr, ordNr) = reprAndOrdNr.get
        adaptEvents(repr).map { r =>
          EventEnvelope(Sequence(ordNr), r.persistenceId, r.sequenceNr, r.payload, r.timestamp)
        }
      }
  }

  /** Same type of query as `eventsByTag` but the event stream is completed immediately when it reaches the end of the
    * "result set". Events that are stored after the query is completed are not included in the event stream.
    */
  override def currentEventsByTag(tag: String, offset: Offset): Source[EventEnvelope, NotUsed] =
    currentEventsByTag(tag, offset.value)

  /** @param terminateAfterOffset
    *   If None, the stream never completes. If a Some, then the stream will complete once a query has been executed
    *   which might return an event with this offset (or a higher offset). The stream may include offsets higher than
    *   the value in terminateAfterOffset, since the last batch will be returned completely.
    */
  private def eventsByTag(
      tag: String,
      offset: Long,
      terminateAfterOffset: Option[Long]
  ): Source[EventEnvelope, NotUsed] = {
    import FlowControl.*
    import org.apache.pekko.pattern.ask
    val batchSize = readJournalConfig.maxBufferSize
    val refreshInterval = readJournalConfig.refreshInterval
    val askTimeout = readJournalConfig.journalSequenceRetrievalConfiguration.askTimeout
    // An AwaitMaxOrderingId is answered after refreshInterval at the latest
    val awaitTimeout = Timeout(refreshInterval + askTimeout)

    Source
      .unfoldAsync[(Long, FlowControl), Seq[(PersistentRepr, Long)]]((math.max(0L, offset), Continue)) {
        case (from, control) =>
          def retrieveNextBatch(
              queryUntil: MaxOrderingId
          ): Future[Option[((Long, FlowControl), Seq[(PersistentRepr, Long)])]] = {
            val to = from + batchSize
            // The window (from, min(to, maxOrdering)] holds no event when maxOrdering <= from: no query then
            val events =
              if (queryUntil.maxOrdering <= from) Future.successful(Nil)
              else readJournalDao.eventsByTagBatch(tag, from, math.min(to, queryUntil.maxOrdering), batchSize)
            events.map { results =>
              // A deserialization failure fails the stream
              val xs = results.map(_.get)
              // The events come by ordering: the last one has the highest
              val highestOffset = if (xs.isEmpty) to else xs.last._2
              val hasMoreEvents = {
                highestOffset < queryUntil.maxOrdering
              }
              val nextControl: FlowControl =
                terminateAfterOffset match {
                  // we may stop if target is behind queryUntil and we don't have more events to fetch
                  case Some(target) if !hasMoreEvents && target <= queryUntil.maxOrdering => Stop
                  // We may also stop if we have found an event with an offset >= target
                  case Some(target) if xs.exists(_._2 >= target) => Stop

                  // otherwise, disregarding if Some or None, we must decide how to continue
                  case _ =>
                    if (hasMoreEvents) Continue else ContinueDelayed
                }

              val nextStartingOffset =
                if (xs.isEmpty) {
                  if (queryUntil.maxOrdering == 0L) {
                    /* If `maxOrdering` is not known yet or journal is empty (min value for Postgres' bigserial is 1)
                     * then we should not move the query window forward. Otherwise we might miss (skip) some events.
                     * By setting nextStartingOffset to `from` we wait for either maxOrdering to be discovered or first
                     * event to be persisted in the journal. */
                    from
                  } else if (queryUntil.maxOrdering < from) {
                    /* In case of either `maxOrdering` is not yet discovered or journal didn't reach the offset - we
                     * should wait for either maximum ordering value to be eventually discovered or journal to reach
                     * the requested offset */
                    from
                  } else {
                    /* If no events matched the tag between `from` and `to` (`from + batchSize`) and `maxOrdering` then
                     * there is no need to execute the exact same query again. We can continue querying from `to`,
                     * which will save some load on the db. */
                    math.min(to, queryUntil.maxOrdering)
                  }
                } else {
                  // Continue querying from the largest offset
                  highestOffset
                }

              log.trace(
                s"tag = $tag => ($nextStartingOffset, $nextControl), [highestOffset = $highestOffset, maxOrdering = ${queryUntil.maxOrdering}, hasMoreEvents = $hasMoreEvents, results = ${xs.size}, from = $from]"
              )
              Some(((nextStartingOffset, nextControl), xs))
            }(ExecutionContext.parasitic)
          }

          control match {
            case Stop     => Future.successful(None)
            case Continue =>
              journalSequenceActor
                .ask(GetMaxOrderingId)(Timeout(askTimeout))
                .mapTo[MaxOrderingId]
                .flatMap(retrieveNextBatch)(ExecutionContext.parasitic)
            case ContinueDelayed =>
              // Every event up to the max ordering id was queried: wait for the journal sequence actor to find a higher
              // one, at most refreshInterval
              journalSequenceActor
                .ask(AwaitMaxOrderingId(from, refreshInterval))(awaitTimeout)
                .mapTo[MaxOrderingId]
                .flatMap(retrieveNextBatch)(ExecutionContext.parasitic)
          }
      }
      .mapConcat { batch =>
        batch.flatMap { case (repr, ordering) =>
          adaptEvents(repr)
            .map(r => EventEnvelope(Sequence(ordering), r.persistenceId, r.sequenceNr, r.payload, r.timestamp))
        }
      }
  }

  def currentEventsByTag(tag: String, offset: Long): Source[EventEnvelope, NotUsed] = {
    Source
      .lazyFutureSource { () =>
        readJournalDao
          .maxJournalSequence()
          .map { maxOrderingInDb =>
            eventsByTag(tag, offset, terminateAfterOffset = Some(maxOrderingInDb))
          }(ExecutionContext.parasitic)
      }
      .mapMaterializedValue(_ => NotUsed)
  }

  /** Query events that have a specific tag.
    *
    * The consumer can keep track of its current position in the event stream by storing the `offset` and restart the
    * query from a given `offset` after a crash/restart. The offset is exclusive, i.e. the event corresponding to the
    * given `offset` parameter is not included in the stream.
    *
    * For pekko-persistence-postgres the `offset` corresponds to the `ordering` column in the Journal table. The
    * `ordering` is a sequential id number that uniquely identifies the position of each event within the event stream.
    * The `Offset` type is `org.apache.pekko.persistence.query.Sequence` with the `ordering` as the offset value.
    *
    * The returned event stream is ordered by `offset`.
    *
    * In addition to the `offset` the `EventEnvelope` also provides `persistenceId` and `sequenceNr` for each event. The
    * `sequenceNr` is the sequence number for the persistent actor with the `persistenceId` that persisted the event.
    * The `persistenceId` + `sequenceNr` is an unique identifier for the event.
    *
    * The stream is not completed when it reaches the end of the currently stored events, but it continues to push new
    * events when new events are persisted. Corresponding query that is completed when it reaches the end of the
    * currently stored events is provided by [[CurrentEventsByTagQuery#currentEventsByTag]].
    */
  override def eventsByTag(tag: String, offset: Offset): Source[EventEnvelope, NotUsed] =
    eventsByTag(tag, offset.value)

  def eventsByTag(tag: String, offset: Long): Source[EventEnvelope, NotUsed] =
    eventsByTag(tag, offset, terminateAfterOffset = None)

  /** The highest sequence number of a persistence id, as the journal knows it when a persistent actor recovers: from
    * the journal metadata table first with `use-journal-metadata`, and including deleted events. `None` for a
    * persistence id without events.
    */
  override def currentLastSequenceNumberByPersistenceId(persistenceId: String): Future[Option[Long]] =
    readJournalDao.lastSequenceNumber(persistenceId)
}
