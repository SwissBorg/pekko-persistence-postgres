package org.apache.pekko.persistence.postgres
package journal.dao

import com.typesafe.config.ConfigValueFactory
import org.apache.pekko.persistence.{AtomicWrite, PersistentRepr}
import org.apache.pekko.persistence.postgres.config.JournalConfig
import org.apache.pekko.persistence.postgres.db.{DatabaseExtension, PostgresDatabase, TestDataSources}
import org.apache.pekko.persistence.postgres.util.Schema.Partitioned

import java.sql.PreparedStatement
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.immutable.Seq
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Random

/** The replays of the partitioned layout with the journal metadata table, which first read a window of the last
  * partitions of a persistence id's events. Partitions of 10 orderings, so that a few hundred events span tens of them.
  */
class PartitionedReplayWindowTest
    extends SharedActorSystemTestSpec(
      "partitioned-application-with-use-journal-metadata.conf",
      Map(
        "postgres-journal.replayBatchSize" -> ConfigValueFactory.fromAnyRef(3),
        // few partitions created ahead of the writes
        "postgres-journal.batchSize" -> ConfigValueFactory.fromAnyRef(4),
        "postgres-journal.tables.journal.partitions.size" -> ConfigValueFactory.fromAnyRef(10)
      )
    ) {
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 30.seconds)

  private val PartitionSize = 10L

  private var database: PostgresDatabase = _
  // The journal under test: windows of 2, then 16 partitions (the default)
  private lazy val dao = new PartitionedJournalDao(database, journalConfig, serialization)
  // The same journal without windows: replays read every partition from the persistence id's first event
  private lazy val unwindowed = new PartitionedJournalDao(
    database,
    new JournalConfig(cfg.withValue("replayPartitionWindows", ConfigValueFactory.fromIterable(List.empty[Int].asJava))),
    serialization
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

  // Both journals replay `expected`
  private def replays(pid: String, from: Long, to: Long, max: Long, expected: List[Long]): Unit = {
    withClue(s"$pid from $from to $to max $max, with windows: ") {
      replay(dao, pid, from, to, max) shouldBe expected
    }
    withClue(s"$pid from $from to $to max $max, without windows: ") {
      replay(unwindowed, pid, from, to, max) shouldBe expected
    }
  }

  // The partitions a statement reads, by EXPLAIN ANALYZE: Postgres leaves those it skips out of the plan, or never
  // executes them
  private def partitionsRead(sql: String)(setParameters: PreparedStatement => Unit): Set[String] =
    TestDataSources.withConnection { connection =>
      val ps = connection.prepareStatement(s"explain (analyze, costs off, timing off, summary off) $sql")
      try {
        setParameters(ps)
        val rs = ps.executeQuery()
        val plan = Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toList
        val PartitionRead = """.* on (j_\d+) .*\(actual .*""".r
        plan.collect { case PartitionRead(partition) => partition }.toSet
      } finally ps.close()
    }

  "A replay" should "read only the last partitions of a persistence id's events, however old the persistence id" in {
    val pid = s"old-${UUID.randomUUID()}"
    write(pid, (1L to 5L).toList)
    filler(300)
    write(pid, (6L to 12L).toList)
    replays(pid, 8, 12, Long.MaxValue, (8L to 12L).toList)
    replays(pid, 1, 12, Long.MaxValue, (1L to 12L).toList)

    val windowed = partitionsRead(dao.statements.replayedMessagesInWindowSql) { ps =>
      ps.setString(1, pid)
      ps.setLong(2, 8)
      ps.setLong(3, 12)
      ps.setLong(4, PartitionSize)
      ps.setLong(5, 1)
      ps.setLong(6, PartitionSize)
      ps.setString(7, pid)
      ps.setLong(8, Long.MinValue)
      ps.setString(9, pid)
      ps.setLong(10, Long.MaxValue)
      ps.setLong(11, 3)
    }
    val fromFirstEvent = partitionsRead(dao.statements.replayedMessagesMinOrderingBoundedSql) { ps =>
      ps.setString(1, pid)
      ps.setLong(2, 8)
      ps.setLong(3, 12)
      ps.setString(4, pid)
      ps.setLong(5, Long.MinValue)
      ps.setLong(6, 3)
    }
    windowed.size should (be >= 1 and be <= 2)
    fromFirstEvent.size should be >= 30
  }

  it should "read on with a wider window, then without, when the events to replay span more partitions" in {
    val pid = s"spread-${UUID.randomUUID()}"
    (1L to 12L).foreach { n =>
      write(pid, List(n))
      filler(if (n <= 4) 250 else 15) // events 1 to 4 below both windows, 5 to 12 in the wider one only
    }
    replays(pid, 1, 12, Long.MaxValue, (1L to 12L).toList)
    replays(pid, 3, 12, Long.MaxValue, (3L to 12L).toList)
    replays(pid, 6, 12, Long.MaxValue, (6L to 12L).toList)
    replays(pid, 11, 12, Long.MaxValue, List(11L, 12L))
    replays(pid, 2, 9, 5, (2L to 6L).toList)
  }

  it should "deliver an event whose ordering is below the window, written before those around it" in {
    val pid = s"late-${UUID.randomUUID()}"
    write(pid, List(7L))
    filler(250)
    write(pid, (1L to 6L).toList)
    write(pid, (8L to 10L).toList)
    replays(pid, 5, 10, Long.MaxValue, (5L to 10L).toList)
    replays(pid, 7, 10, Long.MaxValue, (7L to 10L).toList)
    replays(pid, 8, 10, Long.MaxValue, (8L to 10L).toList)
  }

  it should "deliver across the gaps of the sequence numbers and the deleted events" in {
    val pid = s"gaps-${UUID.randomUUID()}"
    write(pid, List(1L, 2L, 3L, 5L, 6L, 9L, 10L, 11L))
    dao.delete(pid, 2).futureValue
    replays(pid, 1, 11, Long.MaxValue, List(3L, 5L, 6L, 9L, 10L, 11L))
    replays(pid, 4, 11, Long.MaxValue, List(5L, 6L, 9L, 10L, 11L))
    replays(pid, 4, 11, 3, List(5L, 6L, 9L))
    replays(pid, 7, 8, Long.MaxValue, Nil)
  }

  it should "deliver the same events as without windows, whatever the orderings, gaps and deletions" in {
    val random = new Random(1473)
    final case class Events(pid: String, written: List[Long], deletedTo: Long)
    val all = (1 to 8).toList.map { i =>
      val highest = 20L + random.nextInt(40)
      // a few sequence numbers never written, as after rejected writes
      val written = (1L to highest).filter(n => n == highest || random.nextInt(20) != 0).toList
      Events(s"mixed-$i-${UUID.randomUUID()}", written, if (i % 3 == 0) random.nextLong(highest - 1) else 0L)
    }

    // The events in small writes, interleaved across the persistence ids with filler in between: the events of a
    // persistence id span many partitions. The writes of every other persistence id in a shuffled order: its ordering
    // then does not grow with the sequence number.
    def chunks(seqNrs: List[Long]): List[List[Long]] =
      if (seqNrs.isEmpty) Nil
      else {
        val (chunk, rest) = seqNrs.splitAt(1 + random.nextInt(6))
        chunk :: chunks(rest)
      }
    var pending = all.zipWithIndex.map { case (events, i) =>
      val inOrder = chunks(events.written)
      events.pid -> (if (i % 2 == 0) inOrder else random.shuffle(inOrder))
    }
    while (pending.nonEmpty) {
      val (pid, chunksLeft) = pending(random.nextInt(pending.size))
      write(pid, chunksLeft.head)
      filler(List(0, 3, 15, 60)(random.nextInt(4)))
      pending = pending.map(p => if (p._1 == pid) pid -> chunksLeft.tail else p).filter(_._2.nonEmpty)
    }
    all.filter(_.deletedTo > 0).foreach(events => dao.delete(events.pid, events.deletedTo).futureValue)

    all.foreach { case Events(pid, written, deletedTo) =>
      val highest = written.last
      val cases = List((deletedTo + 1, highest, Long.MaxValue), (1L, highest, Long.MaxValue)) ++
        List.fill(30) {
          val from = random.nextLong(highest + 3)
          val to = List(highest, from + random.nextInt(12), Long.MaxValue)(random.nextInt(3))
          val max = if (random.nextBoolean()) Long.MaxValue else 1L + random.nextInt(8)
          (from, to, max)
        }
      cases.foreach { case (from, to, max) =>
        val expected = written.filter(n => n > deletedTo && n >= from && n <= to).take(math.min(max, 1000L).toInt)
        replays(pid, from, to, max, expected)
      }
    }
  }
}
