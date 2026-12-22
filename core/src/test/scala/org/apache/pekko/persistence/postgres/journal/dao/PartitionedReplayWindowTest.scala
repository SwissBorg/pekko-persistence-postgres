package org.apache.pekko.persistence.postgres
package journal.dao

import com.typesafe.config.{ConfigFactory, ConfigValueFactory}
import org.apache.pekko.persistence.{AtomicWrite, PersistentRepr}
import org.apache.pekko.persistence.postgres.config.JournalConfig
import org.apache.pekko.persistence.postgres.db.{
  DatabaseExtension,
  PostgresDatabase,
  RecordingDataSource,
  TestDataSources
}
import org.apache.pekko.persistence.postgres.util.Schema.Partitioned

import java.sql.{Connection, PreparedStatement}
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
  private lazy val unwindowedConfig =
    new JournalConfig(cfg.withValue("replayPartitionWindows", ConfigValueFactory.fromIterable(List.empty[Int].asJava)))
  private lazy val unwindowed = new PartitionedJournalDao(database, unwindowedConfig, serialization)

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

  // The relation locks (tables, partitions, indexes) a backend holds after `f`, in one transaction: Postgres keeps them
  // until it ends
  private def relationLocks(f: Connection => Unit): Int =
    TestDataSources.withConnection { connection =>
      connection.setAutoCommit(false)
      try {
        f(connection)
        val rs = connection
          .createStatement()
          .executeQuery(
            "select count(*) from pg_locks where pid = pg_backend_pid() and locktype = 'relation' " +
              "and relation <> 'pg_locks'::regclass"
          )
        rs.next()
        rs.getInt(1)
      } finally connection.rollback()
    }

  private def journalPartitions: Int =
    TestDataSources.withConnection { connection =>
      val rs = connection
        .createStatement()
        .executeQuery("select count(*) from pg_inherits where inhparent = 'journal'::regclass")
      rs.next()
      rs.getInt(1)
    }

  // A journal on a data source of its own, recording the statements it prepares
  private def withRecordedDao(
      config: JournalConfig = journalConfig
  )(f: (PartitionedJournalDao, RecordingDataSource) => Unit): Unit = {
    val recording = new RecordingDataSource(TestDataSources.simple())
    val db = PostgresDatabase(
      recording,
      ConfigFactory.parseString("db { reader-threads = 2, maxConnections = 4 }"),
      allowShutdown = true,
      () => ()
    )
    try f(new PartitionedJournalDao(db, config, serialization), recording)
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

  "A replay" should "read only the last partitions of a persistence id's events, however old the persistence id" in {
    val pid = s"old-${UUID.randomUUID()}"
    write(pid, (1L to 5L).toList)
    filler(300)
    write(pid, (6L to 12L).toList)
    replays(pid, 8, 12, Long.MaxValue, (8L to 12L).toList)
    replays(pid, 1, 12, Long.MaxValue, (1L to 12L).toList)

    val row = TestDataSources.withConnection(dao.statements.journalMetadata(_, pid)).get
    val windowed = partitionsRead(dao.statements.replayedMessagesInWindowSql) { ps =>
      ps.setString(1, pid)
      ps.setLong(2, 8)
      ps.setLong(3, 12)
      ps.setLong(4, (row.maxOrdering / PartitionSize - 1) * PartitionSize)
      ps.setLong(5, row.maxOrdering)
      ps.setLong(6, 3)
    }
    val fromFirstEvent = partitionsRead(dao.statements.messagesMinOrderingBoundedSql) { ps =>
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

  it should "lock only the partitions it reads, and read the highest sequence number without locking any" in {
    val old = s"locks-old-${UUID.randomUUID()}"
    write(old, (1L to 5L).toList)
    filler(300)
    write(old, (6L to 12L).toList)
    val young = s"locks-young-${UUID.randomUUID()}"
    write(young, (1L to 6L).toList)
    val partitions = journalPartitions
    partitions should be >= 30

    val highest = relationLocks(dao.statements.highestSequenceNr(_, old) shouldBe 12L)
    // The flat layout's statement, which reads the journal in a subquery: planned, so locked, though not run
    val highestInOneStatement = relationLocks { connection =>
      val ps = connection.prepareStatement(dao.statements.highestSequenceNrFromMetadataSql)
      ps.setString(1, old)
      ps.setString(2, old)
      ps.executeQuery().close()
    }
    // The window of an old persistence id
    val window = relationLocks { connection =>
      val row = dao.statements.journalMetadata(connection, old).get
      val lowest = (row.maxOrdering / PartitionSize - 1) * PartitionSize
      dao.statements.foreachReplayedInWindow(connection, old, 8, 12, 3, lowest, row.maxOrdering)((_, _, _) => true)
    }
    // The statement without window, of a persistence id whose first event is recent: bounded by a parameter, then by
    // a subquery, as the read journal's statements still are
    val fromOrdering = relationLocks { connection =>
      val row = dao.statements.journalMetadata(connection, young).get
      dao.statements.foreachReplayedFromOrdering(connection, young, 1, 6, 3, row.minOrdering)((_, _, _) => ())
    }
    val fromOrderingInSubquery = relationLocks { connection =>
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
    // persistence id's events, so that the statement without window reads them too
    val locks = s"$partitions partitions, locks: highest $highest / $highestInOneStatement, window $window, " +
      s"without window $fromOrdering / $fromOrderingInSubquery"
    info(locks)
    withClue(s"$locks: ") {
      highest should be <= 6
      highestInOneStatement should be >= partitions
      window should be <= 16
      fromOrdering should be <= 40
      fromOrderingInSubquery should be >= partitions
    }
  }

  it should "send its statements unnamed, so that Postgres plans each with its bounds" in {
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
        dao.statements.foreachReplayedInWindow(connection, pid, 1, 4, 10, row.minOrdering, row.maxOrdering)((_, _, _) =>
          true
        )
        dao.statements.foreachReplayedFromOrdering(connection, pid, 1, 4, 10, row.minOrdering)((_, _, _) => ())
      }
      preparedOnServer(""""max_ordering" from "journal_metadata"""") shouldBe false
      preparedOnServer(""""ordering" >= $4""") shouldBe false
      // The driver's default for the same statement: prepared on the server after 5 executions
      (1 to 10).foreach { _ =>
        val ps = connection.prepareStatement(dao.statements.replayedMessagesInWindowSql)
        ps.setString(1, pid)
        ps.setLong(2, 1)
        ps.setLong(3, 4)
        ps.setLong(4, row.minOrdering)
        ps.setLong(5, row.maxOrdering)
        ps.setLong(6, 10)
        ps.executeQuery().close()
        ps.close()
      }
      preparedOnServer(""""ordering" <= $5""") shouldBe true
    }
  }

  it should "take the journal metadata row the highest sequence number read looked up, or look it up" in {
    val pid = s"handoff-${UUID.randomUUID()}"
    write(pid, (1L to 5L).toList)
    filler(300)
    write(pid, (6L to 8L).toList)
    withRecordedDao() { (recorded, recording) =>
      val metadataSql = recorded.statements.journalMetadataSql.toString
      val windowSql = recorded.statements.replayedMessagesInWindowSql.toString
      val fallbackSql = recorded.statements.replayedMessagesFromOrderingSql.toString

      // A recovery: the highest sequence number, then the replay from it, which reads its events in the first window
      recording.clear()
      recorded.highestSequenceNr(pid, 6).futureValue shouldBe 8L
      replay(recorded, pid, 6, 8, Long.MaxValue) shouldBe List(6L, 7L, 8L)
      recording.preparedSql shouldBe List(metadataSql, windowSql)

      // A replay alone looks the row up
      recording.clear()
      replay(recorded, pid, 6, 8, Long.MaxValue) shouldBe List(6L, 7L, 8L)
      recording.preparedSql shouldBe List(metadataSql, windowSql)

      // Events written after the row was read: beyond its bounds, read on without window (batches of 3: 6 to 8 in
      // the first window, then 9 and 10 in neither)
      recorded.highestSequenceNr(pid, 6).futureValue shouldBe 8L
      write(pid, (9L to 10L).toList)
      recording.clear()
      replay(recorded, pid, 6, Long.MaxValue, Long.MaxValue) shouldBe (6L to 10L).toList
      recording.preparedSql shouldBe List(windowSql, windowSql, windowSql, fallbackSql)

      // Without a journal metadata row: the highest sequence number from the journal, the replay without window
      deleteMetadataRow(pid)
      recording.clear()
      recorded.highestSequenceNr(pid, 1).futureValue shouldBe 10L
      replay(recorded, pid, 1, 10, Long.MaxValue) shouldBe (1L to 10L).toList
      recording.preparedSql shouldBe
        List(metadataSql, recorded.statements.highestSequenceNrSql.toString) ++ List.fill(4)(fallbackSql)
      recording.clear()
      replay(recorded, pid, 4, 10, Long.MaxValue) shouldBe (4L to 10L).toList
      recording.preparedSql shouldBe metadataSql :: List.fill(3)(fallbackSql)
    }
    replays(pid, 1, 10, Long.MaxValue, (1L to 10L).toList)
  }

  // The statements that read the events of a replay, in batches of 3, which delivers `expected`: "window" for
  // either window, "all" without window
  private def reads(pid: String, from: Long, to: Long, expected: List[Long]): List[String] = {
    var statements = List.empty[String]
    withRecordedDao() { (recorded, recording) =>
      val windowSql = recorded.statements.replayedMessagesInWindowSql.toString
      val allSql = recorded.statements.replayedMessagesFromOrderingSql.toString
      replay(recorded, pid, from, to, Long.MaxValue) shouldBe expected
      statements = recording.preparedSql.toList.collect { case `windowSql` => "window"; case `allSql` => "all" }
    }
    statements
  }

  it should "read the windows again once a batch without window has reached them" in {
    val pid = s"back-${UUID.randomUUID()}"
    write(pid, List(1L, 2L))
    filler(300)
    // 8 consecutive orderings: in the last 2 partitions
    write(pid, (3L to 10L).toList)
    // 1 to 3: neither window has event 1. Event 3 is in the first one, so 4 to 6, 7 to 9 and 10 are read from it.
    reads(pid, 1, 10, (1L to 10L).toList) shouldBe
      List("window", "window", "all", "window", "window", "window")
    replays(pid, 1, 10, Long.MaxValue, (1L to 10L).toList)
  }

  it should "read again the narrowest window that holds the last event of a batch without window" in {
    val pid = s"back-wide-${UUID.randomUUID()}"
    write(pid, List(1L, 2L))
    filler(300)
    write(pid, (3L to 5L).toList)
    filler(60)
    write(pid, (6L to 8L).toList)
    // Event 3 is in the wider window only: 4 to 6 are read from it, then 7 and 8, as the window only widens
    reads(pid, 1, 8, (1L to 8L).toList) shouldBe List("window", "window", "all", "window", "window")
    replays(pid, 1, 8, Long.MaxValue, (1L to 8L).toList)
  }

  it should "not read a window again while the events are below it, or beyond it" in {
    val old = s"below-${UUID.randomUUID()}"
    write(old, (1L to 9L).toList)
    filler(300)
    write(old, List(10L))
    // 1 to 9 are below both windows: only the first batch tries them
    reads(old, 1, 9, (1L to 9L).toList) shouldBe List("window", "window", "all", "all", "all")

    val written = s"beyond-${UUID.randomUUID()}"
    write(written, (1L to 3L).toList)
    withRecordedDao() { (recorded, recording) =>
      val windowSql = recorded.statements.replayedMessagesInWindowSql.toString
      val allSql = recorded.statements.replayedMessagesFromOrderingSql.toString
      recorded.highestSequenceNr(written, 1).futureValue shouldBe 3L
      write(written, (4L to 9L).toList)
      recording.clear()
      replay(recorded, written, 1, 9, Long.MaxValue) shouldBe (1L to 9L).toList
      // 1 to 3 in the window; 4 to 9 were written after the row that bounds the windows was read
      recording.preparedSql shouldBe List(windowSql, windowSql, windowSql, allSql, allSql)
    }
  }

  it should "read on without window at a gap that follows events read from a window" in {
    val pid = s"gap-inside-${UUID.randomUUID()}"
    write(pid, List(1L, 2L, 4L, 5L, 6L))
    // 1 and 2 from the window, 4 without window as 3 may be below it, then 5 and 6 from the window again
    reads(pid, 1, 6, List(1L, 2L, 4L, 5L, 6L)) shouldBe List("window", "all", "window")
    // A gap at the start may be events below the window: the wider one is read too
    reads(pid, 3, 6, List(4L, 5L, 6L)) shouldBe List("window", "window", "all")
    replays(pid, 1, 6, Long.MaxValue, List(1L, 2L, 4L, 5L, 6L))
  }

  it should "deliver an event below both windows that follows events read from a window" in {
    val pid = s"late-inside-${UUID.randomUUID()}"
    write(pid, List(7L))
    filler(300)
    write(pid, (1L to 6L).toList)
    write(pid, (8L to 10L).toList)
    // 5 and 6 from the window, 7 without window: it is below both, so the next batch reads without window too
    reads(pid, 5, 10, (5L to 10L).toList) shouldBe List("window", "all", "all")
    replays(pid, 5, 10, Long.MaxValue, (5L to 10L).toList)
  }

  it should "bound a replay without windows by the min_ordering of the row the highest sequence number read" in {
    val pid = s"unwindowed-${UUID.randomUUID()}"
    filler(300)
    write(pid, (1L to 6L).toList)
    withRecordedDao(unwindowedConfig) { (recorded, recording) =>
      val metadataSql = recorded.statements.journalMetadataSql.toString
      val fallbackSql = recorded.statements.replayedMessagesFromOrderingSql.toString
      recording.clear()
      recorded.highestSequenceNr(pid, 1).futureValue shouldBe 6L
      replay(recorded, pid, 1, 6, Long.MaxValue) shouldBe (1L to 6L).toList
      // two batches of 3, each bounded by the row's min_ordering
      recording.preparedSql shouldBe List(metadataSql, fallbackSql, fallbackSql)
      // a replay alone looks the row up
      recording.clear()
      replay(recorded, pid, 1, 6, Long.MaxValue) shouldBe (1L to 6L).toList
      recording.preparedSql shouldBe List(metadataSql, fallbackSql, fallbackSql)
    }
  }

  it should "replay without windows in a DAO whose windows lack the journal metadata bounds or a partition size" in {
    val pid = s"custom-${UUID.randomUUID()}"
    write(pid, (1L to 5L).toList)
    val withoutBounds = new PartitionedJournalDao(database, journalConfig, serialization) {
      override protected def minOrderingFromMetadata: Boolean = false
      override protected def replayPartitionWindows: Vector[Int] = Vector(2)
    }
    replay(withoutBounds, pid, 1, 5, Long.MaxValue) shouldBe (1L to 5L).toList
    val withoutSize = new PartitionedJournalDao(database, journalConfig, serialization) {
      override protected def replayPartitionSize: Long = 0L
    }
    replay(withoutSize, pid, 1, 5, Long.MaxValue) shouldBe (1L to 5L).toList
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
