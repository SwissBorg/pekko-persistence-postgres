package org.apache.pekko.persistence.postgres
package journal.dao

import com.typesafe.config.{ConfigFactory, ConfigValueFactory}
import org.apache.pekko.persistence.{AtomicWrite, PersistentRepr}
import org.apache.pekko.persistence.postgres.db.{
  DatabaseExtension,
  PostgresDatabase,
  RecordingDataSource,
  TestDataSources
}
import org.apache.pekko.persistence.postgres.util.RelationLocks.{heldAfter, journalPartitions}
import org.apache.pekko.persistence.postgres.util.Schema.Partitioned

import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.immutable.Seq
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** The replays of the partitioned layout with the journal metadata table and without replay windows, which bound
  * `ordering` from below with the persistence id's `min_ordering`, a parameter (the windows are
  * [[PartitionedReplayWindowTest]]'s). Partitions of 10 orderings, so that a few hundred events span tens of them.
  */
class PartitionedReplayTest
    extends SharedActorSystemTestSpec(
      "partitioned-application-with-use-journal-metadata.conf",
      Map(
        "postgres-journal.replayBatchSize" -> ConfigValueFactory.fromAnyRef(3),
        // few partitions created ahead of the writes
        "postgres-journal.batchSize" -> ConfigValueFactory.fromAnyRef(4),
        "postgres-journal.tables.journal.partitions.size" -> ConfigValueFactory.fromAnyRef(10),
        "postgres-journal.replayPartitionWindows" -> ConfigValueFactory.fromIterable(List.empty[Int].asJava)
      )
    ) {
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 30.seconds)

  private var database: PostgresDatabase = _
  private lazy val dao = new PartitionedJournalDao(database, journalConfig, serialization)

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
    if (seqNrs.nonEmpty)
      dao
        .asyncWriteMessages(Seq(AtomicWrite(seqNrs.map(n => PersistentRepr(s"$pid-$n", n, pid)))))
        .futureValue shouldBe Nil

  // Events of another persistence id, which move the orderings on
  private def filler(events: Int): Unit = write(s"filler-${UUID.randomUUID()}", (1L to events.toLong).toList)

  private def replay(on: PartitionedJournalDao, pid: String, from: Long, to: Long, max: Long): List[Long] = {
    val replayed = new ConcurrentLinkedQueue[PersistentRepr]()
    on.replayMessages(pid, from, to, max)(replayed.add(_): Unit).futureValue
    val events = replayed.asScala.toList
    events.foreach(repr => repr.payload shouldBe s"$pid-${repr.sequenceNr}")
    events.map(_.sequenceNr)
  }

  // A journal on a data source of its own, recording the statements it prepares
  private def withRecordedDao(f: (PartitionedJournalDao, RecordingDataSource) => Unit): Unit = {
    val recording = new RecordingDataSource(TestDataSources.simple())
    val db = PostgresDatabase(
      recording,
      ConfigFactory.parseString("db { reader-threads = 2, maxConnections = 4 }"),
      allowShutdown = true,
      () => ()
    )
    try f(new PartitionedJournalDao(db, journalConfig, serialization), recording)
    finally db.close()
  }

  private def deleteMetadataRow(pid: String): Unit =
    TestDataSources.withConnection { connection =>
      val ps = connection.prepareStatement("delete from journal_metadata where persistence_id = ?")
      try {
        ps.setString(1, pid)
        ps.executeUpdate() shouldBe 1
      } finally ps.close()
    }

  "A replay" should "deliver across the gaps of the sequence numbers and the deleted events" in {
    val pid = s"gaps-${UUID.randomUUID()}"
    write(pid, List(1L, 2L, 3L))
    filler(100)
    write(pid, List(5L, 6L, 9L, 10L, 11L))
    dao.delete(pid, 2).futureValue
    replay(dao, pid, 1, 11, Long.MaxValue) shouldBe List(3L, 5L, 6L, 9L, 10L, 11L)
    replay(dao, pid, 4, 11, Long.MaxValue) shouldBe List(5L, 6L, 9L, 10L, 11L)
    replay(dao, pid, 4, 11, 3) shouldBe List(5L, 6L, 9L)
    replay(dao, pid, 7, 8, Long.MaxValue) shouldBe Nil
  }

  it should "lock only the partitions it reads, and read the highest sequence number without locking any" in {
    val old = s"locks-old-${UUID.randomUUID()}"
    write(old, (1L to 5L).toList)
    filler(300)
    write(old, (6L to 12L).toList)
    val young = s"locks-young-${UUID.randomUUID()}"
    write(young, (1L to 6L).toList)
    val partitions = journalPartitions
    partitions should be >= 30

    val highest = heldAfter(dao.statements.highestSequenceNr(_, old) shouldBe 12L)
    // The flat layout's statement, which reads the journal in a subquery: planned, so locked, though not run
    val highestInOneStatement = heldAfter { connection =>
      val ps = connection.prepareStatement(dao.statements.highestSequenceNrFromMetadataSql)
      ps.setString(1, old)
      ps.setString(2, old)
      ps.executeQuery().close()
    }
    // A persistence id whose first event is recent: bounded by a parameter, then by a subquery
    val fromOrdering = heldAfter { connection =>
      val row = dao.statements.journalMetadata(connection, young).get
      dao.statements.foreachReplayedFromOrdering(connection, young, 1, 6, 3, row.minOrdering)((_, _, _) => ())
    }
    val fromOrderingInSubquery = heldAfter { connection =>
      val ps = connection.prepareStatement(dao.statements.messagesMinOrderingBoundedSql)
      ps.setString(1, young)
      ps.setLong(2, 1)
      ps.setLong(3, 6)
      ps.setString(4, young)
      ps.setLong(5, Long.MinValue)
      ps.setLong(6, 3)
      ps.executeQuery().close()
    }
    // A partition and its indexes are 4 relations; the partitions created ahead of the writes are above the young
    // persistence id's events, so that the replay reads them too
    val locks = s"$partitions partitions, locks: highest $highest / $highestInOneStatement, " +
      s"replay $fromOrdering / $fromOrderingInSubquery"
    info(locks)
    withClue(s"$locks: ") {
      highest should be <= 6
      highestInOneStatement should be >= partitions
      fromOrdering should be <= 40
      fromOrderingInSubquery should be >= partitions
    }
  }

  it should "send its statements unnamed, so that Postgres plans each with its bound" in {
    val pid = s"unnamed-${UUID.randomUUID()}"
    write(pid, (1L to 4L).toList)
    TestDataSources.withConnection { connection =>
      def preparedOnServer(fragment: String): Boolean = {
        val ps = connection.prepareStatement("select count(*) from pg_prepared_statements where statement like ?")
        ps.setString(1, s"%$fragment%")
        val rs = ps.executeQuery()
        rs.next()
        try rs.getInt(1) > 0
        finally ps.close()
      }
      val row = dao.statements.journalMetadata(connection, pid).get
      (1 to 10).foreach { _ =>
        dao.statements.journalMetadata(connection, pid)
        dao.statements.foreachReplayedFromOrdering(connection, pid, 1, 4, 10, row.minOrdering)((_, _, _) => ())
      }
      preparedOnServer(""""max_ordering" from "journal_metadata"""") shouldBe false
      preparedOnServer(""""ordering" >= $4""") shouldBe false
      // The driver's default for the same statement: prepared on the server after 5 executions
      (1 to 10).foreach { _ =>
        val ps = connection.prepareStatement(dao.statements.replayedMessagesFromOrderingSql)
        ps.setString(1, pid)
        ps.setLong(2, 1)
        ps.setLong(3, 4)
        ps.setLong(4, row.minOrdering)
        ps.setLong(5, 10)
        ps.executeQuery().close()
        ps.close()
      }
      preparedOnServer(""""ordering" >= $4""") shouldBe true
    }
  }

  it should "take the journal metadata row the highest sequence number read looked up, or look it up" in {
    val pid = s"handoff-${UUID.randomUUID()}"
    write(pid, (1L to 5L).toList)
    filler(300)
    write(pid, (6L to 8L).toList)
    withRecordedDao { (recorded, recording) =>
      val metadataSql = recorded.statements.journalMetadataSql.toString
      val replaySql = recorded.statements.replayedMessagesFromOrderingSql.toString

      // A recovery: the highest sequence number, then the replay from it, in batches of 3
      recording.clear()
      recorded.highestSequenceNr(pid, 1).futureValue shouldBe 8L
      replay(recorded, pid, 1, 8, Long.MaxValue) shouldBe (1L to 8L).toList
      recording.preparedSql shouldBe List(metadataSql, replaySql, replaySql, replaySql)

      // A replay alone looks the row up
      recording.clear()
      replay(recorded, pid, 6, 8, Long.MaxValue) shouldBe List(6L, 7L, 8L)
      recording.preparedSql shouldBe List(metadataSql, replaySql)

      // Events written after the row was read: min_ordering never grows, so the row still bounds them all
      recorded.highestSequenceNr(pid, 6).futureValue shouldBe 8L
      write(pid, (9L to 10L).toList)
      recording.clear()
      replay(recorded, pid, 6, Long.MaxValue, Long.MaxValue) shouldBe (6L to 10L).toList
      recording.preparedSql shouldBe List(replaySql, replaySql)

      // Without a journal metadata row: the highest sequence number from the journal, the replay unbounded
      deleteMetadataRow(pid)
      recording.clear()
      recorded.highestSequenceNr(pid, 1).futureValue shouldBe 10L
      replay(recorded, pid, 1, 10, Long.MaxValue) shouldBe (1L to 10L).toList
      recording.preparedSql shouldBe
        List(metadataSql, recorded.statements.highestSequenceNrSql.toString) ++ List.fill(4)(replaySql)
      recording.clear()
      replay(recorded, pid, 4, 10, Long.MaxValue) shouldBe (4L to 10L).toList
      recording.preparedSql shouldBe metadataSql :: List.fill(3)(replaySql)
    }
  }
}
