package org.apache.pekko.persistence.postgres.query.dao

import com.typesafe.config.{ConfigValue, ConfigValueFactory}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.persistence.PersistentRepr
import org.apache.pekko.persistence.postgres.config.ReadJournalConfig
import org.apache.pekko.persistence.postgres.db.{DatabaseExtension, PostgresDatabase, TestDataSources}
import org.apache.pekko.persistence.postgres.journal.dao.ByteArrayJournalSerializer
import org.apache.pekko.persistence.postgres.query.{QueryTestSpec, TestJournalRows}
import org.apache.pekko.persistence.postgres.query.scaladsl.PostgresReadJournal
import org.apache.pekko.persistence.postgres.tag.{CachedTagIdResolver, SimpleTagDao}
import org.apache.pekko.persistence.postgres.util.Schema
import org.apache.pekko.persistence.postgres.util.Schema.SchemaType
import org.apache.pekko.persistence.query.PersistenceQuery
import org.apache.pekko.serialization.SerializationExtension
import org.apache.pekko.stream.{Materializer, SystemMaterializer}
import org.apache.pekko.stream.scaladsl.Sink

import java.sql.Connection
import java.util.concurrent.atomic.AtomicInteger

object PartitionedReadJournalDaoTest {
  val configOverrides: Map[String, ConfigValue] = Map(
    "postgres-read-journal.dao" -> ConfigValueFactory.fromAnyRef(classOf[PartitionedReadJournalDao].getName),
    "postgres-read-journal.use-journal-metadata" -> ConfigValueFactory.fromAnyRef(true),
    // The queries without partition windows (PartitionedReadWindowTest covers them)
    "postgres-read-journal.partition-windows" -> ConfigValueFactory.fromIterable(java.util.List.of())
  )
}

/** The partitioned layout's read DAO bounds the queries of the events of a persistence id by its lowest ordering, from
  * the journal metadata table, looked up once per query.
  */
class PartitionedReadJournalDaoTest
    extends QueryTestSpec(Schema.Partitioned.configName, PartitionedReadJournalDaoTest.configOverrides) {

  override val schemaType: SchemaType = Schema.Partitioned

  override def beforeEach(): Unit = {
    super.beforeEach()
    TestDataSources.executeSql(
      "CREATE TABLE IF NOT EXISTS j_1 PARTITION OF journal FOR VALUES FROM (0) TO (1000000000)"
    )
  }

  private val pid = "pid-1"

  // Ten events of `pid` with the orderings 101 to 110 (the insert trigger records them in journal_metadata)
  private def insertEvents(database: PostgresDatabase)(implicit system: ActorSystem): Unit = {
    import system.dispatcher
    val tagIdResolver = new CachedTagIdResolver(
      new SimpleTagDao(database, readJournalConfig.tagsTableConfiguration),
      readJournalConfig.tagsConfig
    )
    val serializer = new ByteArrayJournalSerializer(SerializationExtension(system), tagIdResolver)
    val rows = (1 to 10).map { seqNr =>
      serializer.serialize(PersistentRepr(s"event-$seqNr", seqNr, pid)).futureValue.copy(ordering = 100L + seqNr)
    }
    TestJournalRows.insertWithOrdering(journalConfig.journalTableConfiguration, rows.iterator)
  }

  private class CountingDao(database: PostgresDatabase, config: ReadJournalConfig)(implicit system: ActorSystem)
      extends PartitionedReadJournalDao(
        database,
        config,
        SerializationExtension(system),
        new CachedTagIdResolver(new SimpleTagDao(database, config.tagsTableConfiguration), config.tagsConfig)(
          system.dispatcher
        )
      )(system.dispatcher, SystemMaterializer(system).materializer) {
    val lookups = new AtomicInteger()
    override protected[dao] def lookupMinOrdering(connection: Connection, persistenceId: String): Option[Long] = {
      lookups.incrementAndGet()
      super.lookupMinOrdering(connection, persistenceId)
    }
  }

  private def withDao(f: (PostgresDatabase, CountingDao) => Unit)(implicit system: ActorSystem): Unit = {
    val database = DatabaseExtension(system).database(config.getConfig(PostgresReadJournal.Identifier))
    try f(database, new CountingDao(database, readJournalConfig))
    finally if (database.allowShutdown) database.close()
  }

  it should "look up the lowest ordering of a persistence id once for all the batches of a query" in withActorSystem {
    implicit system =>
      implicit val mat: Materializer = SystemMaterializer(system).materializer
      withDao { (database, dao) =>
        insertEvents(database)
        val events = dao.messagesWithBatch(pid, 1, Long.MaxValue, batchSize = 3, None).runWith(Sink.seq).futureValue
        events.map(_.get._1.sequenceNr) shouldBe (1L to 10L)
        events.map(_.get._2) shouldBe (101L to 110L)
        // 4 batches (3 + 3 + 3 + 1 events), one lookup
        dao.lookups.get() shouldBe 1
      }
  }

  it should "look up the lowest ordering again while the journal metadata does not know it" in withActorSystem {
    implicit system =>
      implicit val mat: Materializer = SystemMaterializer(system).materializer
      withDao { (_, dao) =>
        val events =
          dao.messagesWithBatch("unknown", 1, Long.MaxValue, batchSize = 3, None).runWith(Sink.seq).futureValue
        events shouldBe empty
        dao.messages("unknown", 1, Long.MaxValue, 10).runWith(Sink.seq).futureValue shouldBe empty
        dao.lookups.get() shouldBe 2
      }
  }

  it should "bound the queries of events by the lowest ordering the journal metadata knows" in withActorSystem {
    implicit system =>
      implicit val mat: Materializer = SystemMaterializer(system).materializer
      withDao { (database, dao) =>
        insertEvents(database)
        // A lowest ordering above the first events: the bounded queries leave them out (it never happens with a
        // trigger-maintained table, which only lowers it; it shows the bound is applied)
        TestDataSources.executeSql(s"UPDATE journal_metadata SET min_ordering = 104 WHERE persistence_id = '$pid'")
        dao.messages(pid, 1, Long.MaxValue, 100).runWith(Sink.seq).futureValue.map(_.get._1.sequenceNr) shouldBe
          (4L to 10L)
        dao
          .messagesWithBatch(pid, 1, Long.MaxValue, batchSize = 2, None)
          .runWith(Sink.seq)
          .futureValue
          .map(_.get._1.sequenceNr) shouldBe (4L to 10L)
      }
  }

  it should "not use the journal metadata when it is disabled" in withActorSystem { implicit system =>
    implicit val mat: Materializer = SystemMaterializer(system).materializer
    val withoutMetadata = new ReadJournalConfig(
      config
        .getConfig(PostgresReadJournal.Identifier)
        .withValue("use-journal-metadata", ConfigValueFactory.fromAnyRef(false))
    )
    val database = DatabaseExtension(system).database(config.getConfig(PostgresReadJournal.Identifier))
    try {
      val dao = new CountingDao(database, withoutMetadata)
      insertEvents(database)
      TestDataSources.executeSql(s"UPDATE journal_metadata SET min_ordering = 104 WHERE persistence_id = '$pid'")
      dao.messages(pid, 1, Long.MaxValue, 100).runWith(Sink.seq).futureValue.map(_.get._1.sequenceNr) shouldBe
        (1L to 10L)
    } finally if (database.allowShutdown) database.close()
  }

  it should "count its partition windows in the partitions of its write plugin" in withActorSystem { implicit system =>
    // partitioned-journal.conf sets postgres-journal's partition size, not the read journal's
    config.hasPath("postgres-read-journal.tables.journal.partitions.size") shouldBe false
    val readJournal = PersistenceQuery(system).readJournalFor[PostgresReadJournal](PostgresReadJournal.Identifier)
    readJournal.readJournalConfig.partitionsConfig.size shouldBe config.getInt(
      "postgres-journal.tables.journal.partitions.size"
    )
    readJournal.readJournalConfig.partitionsConfig.size shouldBe 2000
  }
}
