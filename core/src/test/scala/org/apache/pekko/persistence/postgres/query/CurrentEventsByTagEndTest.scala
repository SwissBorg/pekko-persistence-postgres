package org.apache.pekko.persistence.postgres.query

import com.typesafe.config.{Config, ConfigFactory}
import org.apache.pekko.NotUsed
import org.apache.pekko.actor.{ActorSystem, Scheduler}
import org.apache.pekko.persistence.PersistentRepr
import org.apache.pekko.persistence.postgres.SimpleSpec
import org.apache.pekko.persistence.postgres.config.ReadJournalConfig
import org.apache.pekko.persistence.postgres.db.{DatabaseProvider, PostgresDatabase}
import org.apache.pekko.persistence.postgres.query.dao.ReadJournalDao
import org.apache.pekko.persistence.postgres.query.scaladsl.PostgresReadJournal
import org.apache.pekko.persistence.postgres.tag.TagIdResolver
import org.apache.pekko.persistence.query.{NoOffset, PersistenceQuery}
import org.apache.pekko.serialization.Serialization
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.postgresql.ds.PGSimpleDataSource

import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.collection.immutable.Seq
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.{Success, Try}

object CurrentEventsByTagEndTest {

  /** The highest ordering of the journal in memory: it holds one event, with every tag, per ordering from 1. */
  private val journalEnd = new AtomicLong()

  /** How many times the end of the journal was read. */
  private val endReads = new AtomicInteger()

  /** A database nothing connects to. */
  class UnusedDatabaseProvider(system: ActorSystem) extends DatabaseProvider {
    override def database(config: Config): PostgresDatabase =
      PostgresDatabase(new PGSimpleDataSource(), config, allowShutdown = true, () => ())
  }

  class InMemoryReadJournalDao(
      database: PostgresDatabase,
      config: ReadJournalConfig,
      serialization: Serialization,
      tagIdResolver: TagIdResolver
  )(implicit ec: ExecutionContext, mat: Materializer)
      extends ReadJournalDao {

    private def orderings(offset: Long, maxOffset: Long, max: Long): Source[Long, NotUsed] =
      Source((offset + 1) to math.min(maxOffset, journalEnd.get)).take(max)

    override def eventsByTag(
        tag: String,
        offset: Long,
        maxOffset: Long,
        max: Long
    ): Source[Try[(PersistentRepr, Long)], NotUsed] =
      orderings(offset, maxOffset, max).map(n => Success(PersistentRepr(s"event-$n", n, "pid") -> n))

    override def journalSequence(offset: Long, limit: Long): Source[Long, NotUsed] =
      orderings(offset, Long.MaxValue, limit)

    override def maxJournalSequence(): Future[Long] = {
      endReads.incrementAndGet()
      Future.successful(journalEnd.get)
    }

    override def allPersistenceIdsSource(max: Long): Source[String, NotUsed] = ???

    override def messages(
        persistenceId: String,
        fromSequenceNr: Long,
        toSequenceNr: Long,
        max: Long
    ): Source[Try[(PersistentRepr, Long)], NotUsed] = ???

    override def messagesWithBatch(
        persistenceId: String,
        fromSequenceNr: Long,
        toSequenceNr: Long,
        batchSize: Int,
        refreshInterval: Option[(FiniteDuration, Scheduler)]
    ): Source[Try[(PersistentRepr, Long)], NotUsed] = ???
  }
}

/** Where `currentEventsByTag` ends, over a journal in memory: these tests need no database. */
class CurrentEventsByTagEndTest extends SimpleSpec {
  import CurrentEventsByTagEndTest.*

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 10.seconds, interval = 50.millis)

  // Batches of 2 events: a query stops after the batch that reaches the end it was given
  private val config = ConfigFactory
    .parseString(s"""
        |pekko-persistence-postgres.database-provider-fqcn = "${classOf[UnusedDatabaseProvider].getName}"
        |postgres-read-journal {
        |  dao = "${classOf[InMemoryReadJournalDao].getName}"
        |  max-buffer-size = "2"
        |  refresh-interval = 50ms
        |  journal-sequence-retrieval.query-delay = 50ms
        |}
        |""".stripMargin)
    .withFallback(ConfigFactory.load("plain-application.conf"))

  private def withReadJournal[A](f: ActorSystem => PostgresReadJournal => A): A = {
    journalEnd.set(1)
    endReads.set(0)
    val system = ActorSystem("current-events-by-tag-end", config)
    try f(system)(PersistenceQuery(system).readJournalFor[PostgresReadJournal](PostgresReadJournal.Identifier))
    finally system.terminate().futureValue(timeout(30.seconds))
  }

  it should "end where the journal ends when the query runs, not when its Source is created" in withReadJournal {
    implicit system => readJournal =>
      val query = readJournal.currentEventsByTag("tag", NoOffset).map(_.sequenceNr)
      journalEnd.set(5)
      query.runWith(Sink.seq).futureValue shouldBe Seq(1, 2, 3, 4, 5)

      // The same Source, run again
      journalEnd.set(10)
      query.runWith(Sink.seq).futureValue shouldBe (1 to 10)
  }

  it should "not read the journal for a Source that never runs" in withReadJournal { _ => readJournal =>
    readJournal.currentEventsByTag("tag", NoOffset)
    endReads.get shouldBe 0
  }
}
