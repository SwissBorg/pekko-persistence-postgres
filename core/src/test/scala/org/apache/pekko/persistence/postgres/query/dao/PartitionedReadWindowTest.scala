package org.apache.pekko.persistence.postgres
package query.dao

import com.typesafe.config.{Config, ConfigFactory, ConfigValueFactory}
import org.apache.pekko.persistence.{AtomicWrite, PersistentRepr}
import org.apache.pekko.persistence.postgres.config.ReadJournalConfig
import org.apache.pekko.persistence.postgres.db.{
  DatabaseExtension,
  PostgresDatabase,
  ProxiedRowsDataSource,
  RecordingDataSource,
  TestDataSources
}
import org.apache.pekko.persistence.postgres.journal.dao.{JournalStatements, PartitionedJournalDao}
import org.apache.pekko.persistence.postgres.query.javadsl.PostgresReadJournal
import org.apache.pekko.persistence.postgres.tag.{CachedTagIdResolver, SimpleTagDao}
import org.apache.pekko.persistence.postgres.util.Schema.Partitioned
import org.apache.pekko.stream.KillSwitches
import org.apache.pekko.stream.scaladsl.{Keep, Sink}
import org.apache.pekko.stream.testkit.scaladsl.TestSink

import java.sql.{Connection, PreparedStatement}
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.immutable.Seq
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Random

/** The queries of the events of a persistence id of the partitioned layout's read journal with the journal metadata
  * table, which first read a window of the last partitions of the persistence id's events. Partitions of 10 orderings,
  * so that a few hundred events span tens of them.
  */
class PartitionedReadWindowTest
    extends SharedActorSystemTestSpec(
      "partitioned-application-with-use-journal-metadata.conf",
      Map(
        // few partitions created ahead of the writes
        "postgres-journal.batchSize" -> ConfigValueFactory.fromAnyRef(4),
        "postgres-journal.tables.journal.partitions.size" -> ConfigValueFactory.fromAnyRef(10),
        "postgres-read-journal.dao" -> ConfigValueFactory.fromAnyRef(classOf[PartitionedReadJournalDao].getName),
        "postgres-read-journal.use-journal-metadata" -> ConfigValueFactory.fromAnyRef(true),
        "postgres-read-journal.tables.journal.partitions.size" -> ConfigValueFactory.fromAnyRef(10)
      )
    ) {
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 30.seconds)

  private val PartitionSize = 10L
  private val readConfig: Config = config.getConfig(PostgresReadJournal.Identifier)

  private var database: PostgresDatabase = _
  private lazy val writer = new PartitionedJournalDao(database, journalConfig, serialization)

  // A database whose data source records the texts of the statements
  private def recordedDatabase(): (PostgresDatabase, RecordingDataSource) = {
    val recording = new RecordingDataSource(TestDataSources.simple())
    val db = PostgresDatabase(
      recording,
      ConfigFactory.parseString("db { reader-threads = 2, maxConnections = 4 }"),
      allowShutdown = true,
      () => ()
    )
    (db, recording)
  }

  // The read journal's statements go through this database
  private lazy val (readDatabase, recording) = recordedDatabase()

  private def readDao(overrides: (String, AnyRef)*): PartitionedReadJournalDao = readDaoOn(readDatabase, overrides*)

  private def readDaoOn(readDatabase: PostgresDatabase, overrides: (String, AnyRef)*): PartitionedReadJournalDao = {
    val readJournalConfig = new ReadJournalConfig(overrides.foldLeft(readConfig) { case (c, (path, value)) =>
      c.withValue(path, ConfigValueFactory.fromAnyRef(value))
    })
    new PartitionedReadJournalDao(
      readDatabase,
      readJournalConfig,
      serialization,
      new CachedTagIdResolver(
        new SimpleTagDao(readDatabase, readJournalConfig.tagsTableConfiguration),
        readJournalConfig.tagsConfig
      )
    )
  }

  // Windows of 2, then 16 partitions (the default), and the same without windows: the queries read every partition
  // from the persistence id's first event
  private lazy val windowed = readDao()
  private lazy val unwindowed = readDao("partition-windows" -> List.empty[Int].asJava)
  // The same, leaving the logically deleted events out
  private lazy val windowedNotDeleted = readDao("includeLogicallyDeleted" -> java.lang.Boolean.FALSE)
  private lazy val unwindowedNotDeleted =
    readDao("includeLogicallyDeleted" -> java.lang.Boolean.FALSE, "partition-windows" -> List.empty[Int].asJava)

  private lazy val windowSql: String = windowed.queries.messagesInWindowQuery
  // The journal metadata row that bounds the windows, looked up with the journal's statement
  private lazy val statements = new JournalStatements(
    readJournalConfig.journalTableConfiguration,
    readJournalConfig.journalMetadataTableConfiguration,
    useJournalMetadata = true,
    minOrderingFromMetadata = true
  )
  private lazy val metadataSql: String = statements.journalMetadataSql
  private lazy val fallbackSql: String = windowed.queries.messagesMinOrderingBoundedQuery

  override def beforeAll(): Unit = {
    super.beforeAll()
    dropCreate(Partitioned)
    database = DatabaseExtension(system).database(cfg)
  }

  override def afterAll(): Unit = {
    readDatabase.close()
    database.close()
    super.afterAll()
  }

  // The events of a persistence id, in one write: they take consecutive orderings
  private def write(pid: String, seqNrs: Seq[Long]): Unit =
    if (seqNrs.nonEmpty)
      writer
        .asyncWriteMessages(Seq(AtomicWrite(seqNrs.map(n => PersistentRepr(s"$pid-$n", n, pid)))))
        .futureValue shouldBe Nil

  // Events of another persistence id, which move the orderings on
  private def filler(events: Int): Unit = write(s"filler-${UUID.randomUUID()}", (1L to events.toLong).toList)

  private def sequenceNrs(pid: String, events: Seq[scala.util.Try[(PersistentRepr, Long)]]): List[Long] =
    events.toList.map { event =>
      val (repr, _) = event.get
      repr.payload shouldBe s"$pid-${repr.sequenceNr}"
      repr.sequenceNr
    }

  private def read(on: PartitionedReadJournalDao, pid: String, from: Long, to: Long, max: Long): List[Long] =
    sequenceNrs(pid, on.messages(pid, from, to, max).runWith(Sink.seq).futureValue)

  private def readInBatches(on: PartitionedReadJournalDao, pid: String, from: Long, to: Long, batch: Int): List[Long] =
    sequenceNrs(pid, on.messagesWithBatch(pid, from, to, batch, None).runWith(Sink.seq).futureValue)

  // Both DAOs of a pair return `expected`, in one query and in batches
  private def reads(
      pair: (PartitionedReadJournalDao, PartitionedReadJournalDao),
      pid: String,
      from: Long,
      to: Long,
      max: Long,
      batch: Int,
      expected: List[Long]
  ): Unit = {
    val (withWindows, withoutWindows) = pair
    val clue = s"$pid from $from to $to"
    withClue(s"$clue max $max, with windows: ")(
      read(withWindows, pid, from, to, max) shouldBe expected.take(max.min(1000L).toInt)
    )
    withClue(s"$clue max $max, without windows: ") {
      read(withoutWindows, pid, from, to, max) shouldBe expected.take(max.min(1000L).toInt)
    }
    withClue(s"$clue in batches of $batch, with windows: ")(
      readInBatches(withWindows, pid, from, to, batch) shouldBe expected
    )
    withClue(s"$clue in batches of $batch, without windows: ") {
      readInBatches(withoutWindows, pid, from, to, batch) shouldBe expected
    }
  }

  private def reads(pid: String, from: Long, to: Long, max: Long, batch: Int, expected: List[Long]): Unit =
    reads((windowed, unwindowed), pid, from, to, max, batch, expected)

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

  // A DAO on a database of its own, closed after `f`: the last poll of a live query may still run once it is stopped
  private def withOwnDatabase(
      overrides: (String, AnyRef)*
  )(f: (PartitionedReadJournalDao, RecordingDataSource) => Unit): Unit = {
    val (db, ownRecording) = recordedDatabase()
    try f(readDaoOn(db, overrides*), ownRecording)
    finally db.close()
  }

  // The statements prepared while `f` runs
  private def statementsOf(f: => Unit): List[String] = {
    recording.clear()
    f
    recording.preparedSql
  }

  "A query of the events of a persistence id" should "read only the last partitions of its events, however old the persistence id" in {
    val pid = s"old-${UUID.randomUUID()}"
    write(pid, (1L to 5L).toList)
    filler(300)
    write(pid, (6L to 12L).toList)
    reads(pid, 8, 12, Long.MaxValue, 3, (8L to 12L).toList)
    reads(pid, 1, 12, Long.MaxValue, 3, (1L to 12L).toList)

    val row = TestDataSources.withConnection(statements.journalMetadata(_, pid)).get
    val windowedPartitions = partitionsRead(windowSql) { ps =>
      ps.setString(1, pid)
      ps.setLong(2, 8)
      ps.setLong(3, 12)
      ps.setLong(4, (row.maxOrdering / PartitionSize - 1) * PartitionSize)
      ps.setLong(5, row.maxOrdering)
      ps.setLong(6, 3)
    }
    val fromFirstEvent = partitionsRead(fallbackSql) { ps =>
      ps.setString(1, pid)
      ps.setLong(2, 8)
      ps.setLong(3, 12)
      ps.setLong(4, 1)
      ps.setLong(5, 3)
    }
    windowedPartitions.size should (be >= 1 and be <= 2)
    fromFirstEvent.size should be >= 30
  }

  it should "cost one statement when it reaches the end of the events, such as a poll that finds no new event" in {
    val pid = s"end-${UUID.randomUUID()}"
    write(pid, (1L to 5L).toList)
    filler(300)
    write(pid, (6L to 12L).toList)
    // Beyond the highest sequence number of the journal metadata row: no event to read
    statementsOf(read(windowed, pid, 13, Long.MaxValue, 100) shouldBe Nil) shouldBe List(metadataSql)
    statementsOf(read(windowed, pid, 9, Long.MaxValue, 100) shouldBe (9L to 12L).toList) shouldBe
      List(metadataSql, windowSql)
    // From before the first event: the same as from it
    statementsOf(read(windowed, pid, 0, 12, 100) shouldBe (1L to 12L).toList) shouldBe
      statementsOf(read(windowed, pid, 1, 12, 100) shouldBe (1L to 12L).toList)
    statementsOf(read(windowed, pid, -5, Long.MaxValue, 100) shouldBe (1L to 12L).toList) shouldBe
      statementsOf(read(windowed, pid, 1, Long.MaxValue, 100) shouldBe (1L to 12L).toList)
    // The later batches bound their windows with the row of the first one, as long as they end within its highest
    // sequence number; the last one, which could read past it, reads the row again
    statementsOf(readInBatches(windowed, pid, 8, Long.MaxValue, 2) shouldBe (8L to 12L).toList) shouldBe
      List(metadataSql, windowSql, windowSql, metadataSql, windowSql)
    statementsOf(readInBatches(windowed, pid, 8, 12, 2) shouldBe (8L to 12L).toList) shouldBe
      metadataSql :: List.fill(3)(windowSql)
    // Without journal metadata row: the query without bound, as before
    statementsOf(read(windowed, s"unknown-${UUID.randomUUID()}", 1, Long.MaxValue, 100) shouldBe Nil) shouldBe
      List(metadataSql, windowed.queries.messagesQuery)
  }

  it should "deliver the events written while it runs, in the batch that reaches the end of those it started with" in {
    val pid = s"meanwhile-${UUID.randomUUID()}"
    write(pid, (1L to 5L).toList)
    // The first batch reads the journal metadata row; the events written before the last batch then follow
    val events = windowed
      .messagesWithBatch(pid, 1, Long.MaxValue, 2, None)
      .map(_.get._1.sequenceNr)
      .runWith(TestSink[Long]()(system))
    events.requestNext(1L)
    write(pid, (6L to 9L).toList)
    events.request(20)
    events.expectNextN(8) shouldBe (2L to 9L).toList
    events.expectComplete()
  }

  it should "decode the events of a window up to the first gap only" in {
    val pid = s"gap-${UUID.randomUUID()}"
    write(pid, List(3L, 4L, 6L, 7L, 8L))
    TestDataSources.withConnection { connection =>
      val row = windowed.windowMetadata(connection, pid).get
      def window(from: Long, max: Long) =
        windowed.readWindow(connection, pid, from, 8, max, row, 2).map(_.sequenceNumber)
      window(1, 10) shouldBe Nil
      window(3, 10) shouldBe List(3L, 4L)
      window(6, 10) shouldBe List(6L, 7L, 8L)
      window(6, 2) shouldBe List(6L, 7L)
    }
  }

  it should "read without windows when the partition size is not positive" in {
    val pid = s"unsized-${UUID.randomUUID()}"
    write(pid, (1L to 5L).toList)
    val unsized = readDao("tables.journal.partitions.size" -> Integer.valueOf(0))
    read(unsized, pid, 1, 5, 100) shouldBe (1L to 5L).toList
  }

  it should "read the rows of its queries through the driver's own result set" in {
    val pid = s"driver-${UUID.randomUUID()}"
    write(pid, (1L to 5L).toList)
    filler(300)
    write(pid, (6L to 8L).toList)
    val proxied = new ProxiedRowsDataSource(TestDataSources.simple())
    val db = PostgresDatabase(
      proxied,
      ConfigFactory.parseString("db { reader-threads = 2, maxConnections = 4 }"),
      allowShutdown = true,
      () => ()
    )
    try {
      val dao = readDaoOn(db)
      read(dao, pid, 6, 8, 100) shouldBe (6L to 8L).toList // a window
      read(dao, pid, 1, 8, 100) shouldBe (1L to 8L).toList // from the first event
      dao.messages(s"unknown-$pid", 1, 8, 100).runWith(Sink.seq).futureValue shouldBe Nil // without a row
      dao.journalSequence(0, 100).runWith(Sink.seq).futureValue should have size 100
      proxied.columnsRead.asScala.toSet shouldBe empty
    } finally db.close()
  }

  it should "read old events with the statement from the first event once the windows missed them" in {
    val pid = s"catch-up-${UUID.randomUUID()}"
    (1L to 9L).foreach { n =>
      write(pid, List(n))
      filler(250)
    }
    write(pid, (10L to 12L).toList)
    // Both windows miss event 1, then each batch reads from the first event, until the end
    statementsOf(readInBatches(windowed, pid, 1, Long.MaxValue, 3) shouldBe (1L to 12L).toList) shouldBe
      List(metadataSql, windowSql, windowSql) ++ List.fill(5)(fallbackSql)
  }

  it should "read on with a wider window, then without, when the events to read span more partitions" in {
    val pid = s"spread-${UUID.randomUUID()}"
    (1L to 12L).foreach { n =>
      write(pid, List(n))
      filler(if (n <= 4) 250 else 15) // events 1 to 4 below both windows, 5 to 12 in the wider one only
    }
    reads(pid, 1, 12, Long.MaxValue, 5, (1L to 12L).toList)
    reads(pid, 3, 12, Long.MaxValue, 4, (3L to 12L).toList)
    reads(pid, 6, 12, Long.MaxValue, 2, (6L to 12L).toList)
    reads(pid, 11, 12, Long.MaxValue, 1, List(11L, 12L))
    reads(pid, 2, 9, 5, 3, (2L to 9L).toList)
  }

  it should "deliver an event whose ordering is below the window, written before those around it" in {
    val pid = s"late-${UUID.randomUUID()}"
    write(pid, List(7L))
    filler(250)
    write(pid, (1L to 6L).toList)
    write(pid, (8L to 10L).toList)
    reads(pid, 5, 10, Long.MaxValue, 3, (5L to 10L).toList)
    reads(pid, 7, 10, Long.MaxValue, 2, (7L to 10L).toList)
    reads(pid, 8, 10, Long.MaxValue, 1, (8L to 10L).toList)
  }

  it should "deliver across the gaps of the sequence numbers and the deleted events" in {
    val pid = s"gaps-${UUID.randomUUID()}"
    write(pid, List(1L, 2L, 3L, 5L, 6L, 9L, 10L, 11L))
    writer.delete(pid, 2).futureValue
    reads(pid, 1, 11, Long.MaxValue, 2, List(1L, 2L, 3L, 5L, 6L, 9L, 10L, 11L))
    reads((windowedNotDeleted, unwindowedNotDeleted), pid, 1, 11, Long.MaxValue, 2, List(3L, 5L, 6L, 9L, 10L, 11L))
    reads(pid, 4, 11, 3, 3, List(5L, 6L, 9L, 10L, 11L))
    reads(pid, 7, 8, Long.MaxValue, 1, Nil)
  }

  it should "lock only the partitions it reads, also once the driver prepared its statements on the server" in {
    val old = s"locks-old-${UUID.randomUUID()}"
    write(old, (1L to 5L).toList)
    filler(300)
    write(old, (6L to 12L).toList)
    val young = s"locks-young-${UUID.randomUUID()}"
    write(young, (1L to 6L).toList)
    val partitions = journalPartitions
    partitions should be >= 30

    // Ten times on a connection, past the driver's prepareThreshold: a generic plan would hold every partition
    val window = relationLocks { connection =>
      (1 to 10).foreach { _ =>
        val row = windowed.windowMetadata(connection, old).get
        windowed.readWindow(connection, old, 8, 12, 3, row, 2).map(_.sequenceNumber) shouldBe List(8L, 9L, 10L)
      }
    }
    val fromFirstEvent = relationLocks { connection =>
      val lowest = windowed.lookupMinOrdering(connection, young)
      lowest should not be empty
      (1 to 10).foreach { _ =>
        windowed.readMessages(connection, young, 1, 6, 3, lowest).map(_.sequenceNumber) shouldBe List(1L, 2L, 3L)
      }
    }
    // A partition and its indexes are 4 relations; the partitions created ahead of the writes are above the young
    // persistence id's events, so that the statement from its first event reads them too
    val locks = s"$partitions partitions, locks: window $window, from the first event $fromFirstEvent"
    info(locks)
    withClue(s"$locks: ") {
      window should be <= 16
      fromFirstEvent should be <= 40
    }
  }

  "A live query of the events of a persistence id" should "poll with the journal metadata row alone once caught up, after reading old events, and read the new events with the window" in {
    val pid = s"live-${UUID.randomUUID()}"
    write(pid, (1L to 5L).toList)
    filler(300)
    write(pid, (6L to 8L).toList)
    val received = new ConcurrentLinkedQueue[Long]()
    withOwnDatabase() { (dao, recording) =>
      val killSwitch = dao
        .messagesWithBatch(pid, 1, Long.MaxValue, 3, Some(20.millis -> system.scheduler))
        .viaMat(KillSwitches.single)(Keep.right)
        .toMat(Sink.foreach(event => received.add(event.get._1.sequenceNr)))(Keep.left)
        .run()
      try {
        eventually(received.asScala.toList shouldBe (1L to 8L).toList)
        // The windows missed event 1: from the first event until caught up, then the journal metadata row alone, as
        // long as it has no new event
        eventually(recording.preparedSql.count(_ == metadataSql) should be >= 4)
        val statements = recording.preparedSql
        statements.take(3) shouldBe List(metadataSql, windowSql, windowSql)
        statements.drop(3).takeWhile(_ == fallbackSql) should not be empty
        statements.drop(3).dropWhile(_ == fallbackSql).toSet shouldBe Set(metadataSql)

        write(pid, (9L to 10L).toList)
        eventually(received.asScala.toList shouldBe (1L to 10L).toList)
        eventually(recording.preparedSql.drop(statements.size).count(_ == metadataSql) should be >= 3)
        val polls = recording.preparedSql.drop(statements.size)
        polls.count(_ == windowSql) shouldBe 1
        polls.toSet shouldBe Set(metadataSql, windowSql)
      } finally killSwitch.shutdown()
    }
  }

  it should "keep polling with the statement from the first event while only deleted events are left, without the windows' statements" in {
    val pid = s"deleted-${UUID.randomUUID()}"
    write(pid, (1L to 5L).toList)
    filler(300)
    writer.delete(pid, 5).futureValue
    val received = new ConcurrentLinkedQueue[Long]()
    withOwnDatabase("includeLogicallyDeleted" -> java.lang.Boolean.FALSE) { (dao, recording) =>
      // The texts without the logically deleted events
      val windowSql = dao.queries.messagesInWindowQuery
      val fallbackSql = dao.queries.messagesMinOrderingBoundedQuery
      val killSwitch = dao
        .messagesWithBatch(pid, 1, Long.MaxValue, 3, Some(20.millis -> system.scheduler))
        .viaMat(KillSwitches.single)(Keep.right)
        .toMat(Sink.foreach(event => received.add(event.get._1.sequenceNr)))(Keep.left)
        .run()
      try {
        eventually(recording.preparedSql.size should be >= 7)
        val statements = recording.preparedSql
        statements.take(4) shouldBe List(metadataSql, windowSql, windowSql, fallbackSql)
        statements.drop(4).toSet shouldBe Set(fallbackSql)
        received shouldBe empty

        // A new event: read from the first event, past where the windows missed, then the journal metadata row alone
        write(pid, List(6L))
        eventually(received.asScala.toList shouldBe List(6L))
        eventually(recording.preparedSql.drop(statements.size).dropWhile(_ == fallbackSql).size should be >= 3)
        recording.preparedSql.drop(statements.size).dropWhile(_ == fallbackSql).toSet shouldBe Set(metadataSql)
      } finally killSwitch.shutdown()
    }
  }

  "The queries with windows" should "deliver the same events as without windows, whatever the orderings, gaps and deletions" in {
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
    all.filter(_.deletedTo > 0).foreach(events => writer.delete(events.pid, events.deletedTo).futureValue)

    all.foreach { case Events(pid, written, deletedTo) =>
      val highest = written.last
      val cases = List((deletedTo + 1, highest, Long.MaxValue), (1L, highest, Long.MaxValue)) ++
        List.fill(20) {
          val from = random.nextLong(highest + 3)
          val to = List(highest, from + random.nextInt(12), Long.MaxValue)(random.nextInt(3))
          val max = if (random.nextBoolean()) Long.MaxValue else 1L + random.nextInt(8)
          (from, to, max)
        }
      cases.foreach { case (from, to, max) =>
        val batch = 1 + random.nextInt(6)
        val inRange = written.filter(n => n >= from && n <= to)
        reads(pid, from, to, max, batch, inRange)
        reads((windowedNotDeleted, unwindowedNotDeleted), pid, from, to, max, batch, inRange.filter(_ > deletedTo))
      }
    }
  }
}
