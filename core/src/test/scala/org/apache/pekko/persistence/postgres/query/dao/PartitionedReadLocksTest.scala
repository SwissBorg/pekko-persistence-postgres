package org.apache.pekko.persistence.postgres
package query.dao

import com.typesafe.config.ConfigValueFactory
import org.apache.pekko.persistence.{AtomicWrite, PersistentRepr}
import org.apache.pekko.persistence.postgres.db.{DatabaseExtension, PostgresDatabase}
import org.apache.pekko.persistence.postgres.journal.dao.PartitionedJournalDao
import org.apache.pekko.persistence.postgres.tag.{CachedTagIdResolver, SimpleTagDao}
import org.apache.pekko.persistence.postgres.util.RelationLocks.{heldAfter, journalPartitions}
import org.apache.pekko.persistence.postgres.util.Schema.Partitioned

import java.util.UUID
import scala.collection.immutable.Seq
import scala.concurrent.duration.*

/** What the read journal's queries of the events of a persistence id lock on the partitioned layout. Partitions of 10
  * orderings, so that a few hundred events span tens of them.
  */
class PartitionedReadLocksTest
    extends SharedActorSystemTestSpec(
      "partitioned-application-with-use-journal-metadata.conf",
      Map(
        "postgres-read-journal.use-journal-metadata" -> ConfigValueFactory.fromAnyRef(true),
        // few partitions created ahead of the writes
        "postgres-journal.batchSize" -> ConfigValueFactory.fromAnyRef(4),
        "postgres-journal.tables.journal.partitions.size" -> ConfigValueFactory.fromAnyRef(10)
      )
    ) {
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 30.seconds)

  private var database: PostgresDatabase = _
  private lazy val journal = new PartitionedJournalDao(database, journalConfig, serialization)
  private lazy val readJournal = new PartitionedReadJournalDao(
    database,
    readJournalConfig,
    serialization,
    new CachedTagIdResolver(
      new SimpleTagDao(database, readJournalConfig.tagsTableConfiguration),
      readJournalConfig.tagsConfig
    )
  )

  override def beforeAll(): Unit = {
    super.beforeAll()
    dropCreate(Partitioned)
    database = DatabaseExtension(system).database(cfg)
  }

  override def afterAll(): Unit = {
    database.close()
    super.afterAll()
  }

  // The events of a persistence id, in one write: they take consecutive orderings
  private def write(pid: String, seqNrs: Seq[Long]): Unit =
    journal
      .asyncWriteMessages(Seq(AtomicWrite(seqNrs.map(n => PersistentRepr(s"$pid-$n", n, pid)))))
      .futureValue shouldBe Nil

  "A query of the events of a persistence id" should "lock only the partitions it reads, also once the driver prepared its statements on the server" in {
    write(s"filler-${UUID.randomUUID()}", (1L to 300L).toList)
    val young = s"locks-young-${UUID.randomUUID()}"
    write(young, (1L to 6L).toList)
    val partitions = journalPartitions
    partitions should be >= 30

    // Ten times on a connection, past the driver's prepareThreshold: a generic plan would hold every partition
    val fromFirstEvent = heldAfter { connection =>
      val lowest = readJournal.lookupMinOrdering(connection, young)
      lowest should not be empty
      (1 to 10).foreach { _ =>
        readJournal.readMessages(connection, young, 1, 6, 3, lowest).map(_.sequenceNumber) shouldBe List(1L, 2L, 3L)
      }
    }
    // A partition and its indexes are 4 relations; the partitions created ahead of the writes are above the young
    // persistence id's events, so that the statement from its first event reads them too
    val locks = s"$partitions partitions, locks from the first event: $fromFirstEvent"
    info(locks)
    withClue(s"$locks: ") {
      fromFirstEvent should be <= 40
    }
  }

  "The highest sequence number of a persistence id" should "be read from its journal metadata row without locking the partitions" in {
    write(s"filler-${UUID.randomUUID()}", (1L to 300L).toList)
    val pid = s"locks-highest-${UUID.randomUUID()}"
    write(pid, (1L to 6L).toList)
    val partitions = journalPartitions
    partitions should be >= 30

    val highest = heldAfter(readJournal.highestSequenceNr(_, pid) shouldBe 6L)
    // Without a journal metadata row (none for an unknown persistence id), from the journal: 0
    heldAfter(readJournal.highestSequenceNr(_, s"unknown-${UUID.randomUUID()}") shouldBe 0L)
    val locks = s"$partitions partitions, locks of the highest sequence number: $highest"
    info(locks)
    withClue(s"$locks: ") {
      highest should be <= 6
    }
  }
}
