package org.apache.pekko.persistence.postgres
package journal.dao

import com.typesafe.config.ConfigValueFactory
import io.circe.Json
import org.apache.pekko.persistence.{AtomicWrite, PersistentRepr}
import org.apache.pekko.persistence.journal.Tagged
import org.apache.pekko.persistence.postgres.config.JournalConfig
import org.apache.pekko.persistence.postgres.db.{DatabaseExtension, Jdbc, PostgresDatabase, Sql, TestDataSources}
import org.apache.pekko.persistence.postgres.db.Sql.sql
import org.apache.pekko.persistence.postgres.util.Schema
import org.apache.pekko.persistence.postgres.util.Schema.{Partitioned, Plain}

import java.util.UUID
import scala.collection.immutable.Seq
import scala.concurrent.duration.*

class FlatJournalWritePathTest extends SharedActorSystemTestSpec("plain-application.conf") {
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 30.seconds)

  private var database: PostgresDatabase = _
  private lazy val dao = new FlatJournalDao(database, journalConfig, serialization)

  override def beforeAll(): Unit = {
    super.beforeAll()
    dropCreate(Plain)
    database = DatabaseExtension(system).database(cfg)
  }

  override def afterAll(): Unit = {
    database.close()
    super.afterAll()
  }

  // The connections of a database's pool that are in use, pinned ones included
  private def activeConnections(db: PostgresDatabase): Int =
    db.dataSource.unwrap(classOf[com.zaxxer.hikari.HikariDataSource]).getHikariPoolMXBean.getActiveConnections

  "pin-connections" should "keep the lanes' and readers' connections when on, give them back after use when off" in {
    def writeAndRead(db: PostgresDatabase): Unit = {
      val dao = new FlatJournalDao(db, journalConfig, serialization)
      val pids = (1 to 8).map(i => s"pin-$i-${UUID.randomUUID()}")
      dao.asyncWriteMessages(pids.map(pid => AtomicWrite(PersistentRepr("e1", 1L, pid)))).futureValue shouldBe Nil
      pids.foreach(pid => dao.highestSequenceNr(pid, 0L).futureValue shouldBe 1L)
    }
    val off =
      DatabaseExtension(system).database(cfg.withValue("db.pin-connections", ConfigValueFactory.fromAnyRef(false)))
    try {
      off.pinsConnections shouldBe false
      writeAndRead(off)
      eventually(activeConnections(off) shouldBe 0)
    } finally off.close()
    val on =
      DatabaseExtension(system).database(cfg.withValue("db.pin-connections", ConfigValueFactory.fromAnyRef(true)))
    try {
      on.pinsConnections shouldBe true
      writeAndRead(on)
      // the lanes that wrote and the readers that read keep their connections
      activeConnections(on) should be > 0
    } finally on.close()
  }

  private def orderingsBySequenceNr(pid: String): List[Long] =
    TestDataSources.queryLongs(s"select ordering from journal where persistence_id = '$pid' order by sequence_number")

  "The journal write path" should "keep the writes of a persistence id in order when one waits for a new tag id" in {
    val pid = s"order-${UUID.randomUUID()}"
    // the first write needs a tag id that is not cached: it takes the asynchronous path, the second one would not
    val first = dao.asyncWriteMessages(
      Seq(AtomicWrite(PersistentRepr(Tagged("e1", Set(s"tag-${UUID.randomUUID()}")), 1L, pid)))
    )
    val second = dao.asyncWriteMessages(Seq(AtomicWrite(PersistentRepr("e2", 2L, pid))))
    first.futureValue shouldBe Nil
    second.futureValue shouldBe Nil
    val orderings = orderingsBySequenceNr(pid)
    orderings should have size 2
    orderings shouldBe orderings.sorted
  }

  it should "write the rows of a call carrying several persistence ids" in {
    val pids = List(s"a-${UUID.randomUUID()}", s"b-${UUID.randomUUID()}")
    val writes = Seq(
      AtomicWrite(PersistentRepr("a1", 1L, pids.head)),
      AtomicWrite(PersistentRepr("b1", 1L, pids(1))),
      AtomicWrite(PersistentRepr("a2", 2L, pids.head))
    )
    dao.asyncWriteMessages(writes).futureValue shouldBe Nil
    pids.map(pid => orderingsBySequenceNr(pid).size) shouldBe List(2, 1)
  }

  it should "write the AtomicWrites that serialize, and report the one that does not" in {
    val pid = s"serialization-${UUID.randomUUID()}"
    val writes = Seq(
      AtomicWrite(PersistentRepr("e1", 1L, pid)),
      AtomicWrite(PersistentRepr(new Object, 2L, pid)),
      AtomicWrite(PersistentRepr("e3", 3L, pid))
    )
    val result = dao.asyncWriteMessages(writes).futureValue
    result.map(_.isSuccess) shouldBe List(true, false, true)
    TestDataSources.queryLongs(s"select sequence_number from journal where persistence_id = '$pid' order by 1") shouldBe
      List(1L, 3L)
  }

  it should "refuse a write while postgres-journal.bufferSize writes wait on its lane, and count it" in {
    val refusing = new FlatJournalDao(
      database,
      new JournalConfig(cfg.withValue("bufferSize", ConfigValueFactory.fromAnyRef(0))),
      serialization
    )
    val pid = s"full-${UUID.randomUUID()}"
    val lane = database.writerLanes.laneOf(pid)
    val before = database.stats.lanes(lane).rejectedJobs
    refusing
      .asyncWriteMessages(Seq(AtomicWrite(PersistentRepr("e1", 1L, pid))))
      .failed
      .futureValue
      .getMessage should include("postgres-journal.bufferSize")
    database.stats.lanes(lane).rejectedJobs shouldBe before + 1
  }
}

class NestedPartitionsWritePathTest extends SharedActorSystemTestSpec("nested-partitions-application.conf") {
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 30.seconds)

  override def beforeAll(): Unit = {
    super.beforeAll()
    dropCreate(Schema.NestedPartitions)
  }

  private def job(pid: String, seqNrs: Seq[Long]): JournalWriteJob =
    new JournalWriteJob(
      seqNrs.map(seqNr => JournalRow(Long.MinValue, false, pid, seqNr, Array[Byte](1), Nil, Json.obj())),
      Nil,
      null
    )

  "The nested partitions" should "be created when missing, fail only the jobs whose partitions cannot be created" in {
    val partitions = new NestedPartitions(journalConfig, org.slf4j.LoggerFactory.getLogger(getClass))
    // a table that is not partitioned under the name of the persistence id partition: its partitions cannot be attached
    TestDataSources.executeSql("drop table if exists j_broken; create table j_broken (id int)")
    val ok = job("ok", Seq(1999L, 2000L, 2001L))
    val broken = job("broken", Seq(1L))
    TestDataSources.withConnection { connection =>
      partitions.attach(connection, Vector(ok, broken)) shouldBe Vector(ok)
      broken.future.failed.futureValue shouldBe a[java.sql.SQLException]
      new JournalRowsInsert(journalConfig.journalTableConfiguration).insert(connection, Vector(ok))
    }
    TestDataSources.queryLongs("select count(*) from journal where persistence_id = 'ok'") shouldBe List(3L)
    TestDataSources.queryLongs(
      "select count(*) from pg_inherits i join pg_class c on c.oid = i.inhrelid where c.relkind = 'r' and c.relname like 'j\\_ok\\_%'"
    ) shouldBe List(2L)
    TestDataSources.executeSql("drop table j_broken")
  }

  it should "create the partitions of persistence ids an attacker chose, without running anything else" in {
    // Each one sanitizes to its own partition name. The partition bound is written into the DDL (it cannot be a
    // parameter): these try to break out of that literal, with standard_conforming_strings on and off
    val hostile = List(
      "it's",
      "back\\slash",
      "x\\'); drop table journal; --",
      "y'); drop table journal; --",
      "z\\\\'' or 1=1; select pg_sleep(10); --"
    )
    List("on", "off").foreach { setting =>
      val partitions = new NestedPartitions(journalConfig, org.slf4j.LoggerFactory.getLogger(getClass))
      val jobs = hostile.map(pid => job(s"$pid-$setting", Seq(1L, 2L))).toVector
      TestDataSources.withConnection { connection =>
        Jdbc.execute(connection, Sql.unsafe(s"set standard_conforming_strings = $setting"))(Jdbc.NoParameters)
        partitions.attach(connection, jobs) shouldBe jobs
        new JournalRowsInsert(journalConfig.journalTableConfiguration).insert(connection, jobs)
        hostile.foreach { pid =>
          Jdbc.option(connection, sql"select count(*) from journal where persistence_id = ?")(
            _.setString(1, s"$pid-$setting")
          )(_.getLong(1)) shouldBe Some(2L)
        }
      }
    }
    TestDataSources.queryLongs("select count(*) from pg_class where relname = 'journal'") shouldBe List(1L)
  }

  it should "fail the job of a persistence id holding a NUL character, and only that one" in {
    val partitions = new NestedPartitions(journalConfig, org.slf4j.LoggerFactory.getLogger(getClass))
    val ok = job("fine-neighbour", Seq(1L))
    val nul = job("nul\u0000pid", Seq(1L))
    TestDataSources.withConnection(connection => partitions.attach(connection, Vector(ok, nul)) shouldBe Vector(ok))
    nul.future.failed.futureValue shouldBe a[java.sql.SQLException]
  }

  it should "not touch the database for partitions it knows exist" in {
    val partitions = new NestedPartitions(journalConfig, org.slf4j.LoggerFactory.getLogger(getClass))
    TestDataSources.withConnection(connection => partitions.attach(connection, Vector(job("cached", Seq(1L, 2L)))))
    val closed = TestDataSources.simple().getConnection
    closed.close()
    // a closed connection would fail any statement
    val again = job("cached", Seq(3L))
    partitions.attach(closed, Vector(again)) shouldBe Vector(again)
    // a partition to create on a connection that failed: the lane must fail the batch and replace the connection
    val missing = job("cached", Seq(2000L))
    a[java.sql.SQLException] should be thrownBy partitions.attach(closed, Vector(missing))
  }

  it should "after a timed-out partition DDL, fail the jobs needing partitions without waiting again, and keep the others" in {
    val partitions = new NestedPartitions(journalConfig, org.slf4j.LoggerFactory.getLogger(getClass))
    val a = job(s"timeout-a-${UUID.randomUUID()}", Seq(1L))
    val known = job(s"timeout-known-${UUID.randomUUID()}", Seq(1L))
    val b = job(s"timeout-b-${UUID.randomUUID()}", Seq(1L))
    // the partitions of `known` exist already
    TestDataSources.withConnection(connection => partitions.attach(connection, Vector(known)) shouldBe Vector(known))
    TestDataSources.withConnection { locker =>
      locker.setAutoCommit(false)
      val lock = locker.createStatement()
      try {
        // the journal held, as by a long transaction: creating a partition of it waits, until its statement_timeout
        lock.execute("lock table only journal in access exclusive mode")
        TestDataSources.withConnection { connection =>
          Jdbc.execute(connection, Sql.unsafe("set statement_timeout = '300ms'"))(Jdbc.NoParameters)
          partitions.attach(connection, Vector(a, known, b)) shouldBe Vector(known)
          val timedOut = a.future.failed.futureValue.asInstanceOf[java.sql.SQLException]
          timedOut.getSQLState shouldBe "57014"
          // b failed with a's timeout, without running DDL of its own (which would have waited as long again)
          b.future.failed.futureValue should be theSameInstanceAs timedOut
          known.future.isCompleted shouldBe false
          locker.rollback()
          Jdbc.execute(connection, Sql.unsafe("set statement_timeout = 0"))(Jdbc.NoParameters)
          // the connection is still usable: once the journal is free, the partitions are created
          val again = Vector(job(a.rows.head.persistenceId, Seq(1L)), job(b.rows.head.persistenceId, Seq(1L)))
          partitions.attach(connection, again) shouldBe again
        }
      } finally {
        lock.close()
        locker.rollback()
      }
    }
  }

  it should "make the lane replace a connection that failed while creating partitions" in {
    // Regression: a connection failure while creating partitions failed only the job, so the lane kept its dead
    // connection, and every write of a new persistence id on that lane failed on it (with pinned connections: a
    // borrowed one is checked by the pool after a failure)
    val database =
      DatabaseExtension(system).database(cfg.withValue("db.pin-connections", ConfigValueFactory.fromAnyRef(true)))
    val dao = new NestedPartitionsJournalDao(database, journalConfig, serialization)
    try {
      def write(pid: String) = dao.asyncWriteMessages(Seq(AtomicWrite(PersistentRepr("e1", 1L, pid))))
      val lanes = database.writerLanes
      val dead = s"dead-${UUID.randomUUID()}"
      // new persistence ids on the same lane
      def onSameLane(prefix: String) =
        Iterator.continually(s"$prefix-${UUID.randomUUID()}").find(lanes.laneOf(_) == lanes.laneOf(dead)).get
      val after = onSameLane("after")
      // the lane has its connection
      write(onSameLane("before")).futureValue shouldBe Nil
      TestDataSources.executeSql(
        "select pg_terminate_backend(pid) from pg_stat_activity " +
          "where datname = current_database() and pid <> pg_backend_pid()"
      )
      // the pool checks a connection idle for 500 ms when it hands it out: its idle ones, killed too, are not reused
      Thread.sleep(600)
      write(dead).failed.futureValue shouldBe a[java.sql.SQLException]
      write(after).futureValue shouldBe Nil
      TestDataSources.queryLongs(s"select count(*) from journal where persistence_id = '$after'") shouldBe List(1L)
    } finally database.close()
  }
}

class PartitionedWritePathTest extends SharedActorSystemTestSpec("partitioned-application.conf") {
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 30.seconds)

  private var database: PostgresDatabase = _
  private var dao: PartitionedJournalDao = _
  private val partitionSize = journalConfig.partitionsConfig.size.toLong

  override def beforeEach(): Unit = {
    super.beforeEach()
    dropCreate(Partitioned)
    database = DatabaseExtension(system).database(cfg)
    dao = new PartitionedJournalDao(database, journalConfig, serialization)
  }

  override def afterEach(): Unit = {
    database.close()
    super.afterEach()
  }

  private def write(pid: String, seqNrs: Range): Unit =
    dao
      .asyncWriteMessages(Seq(AtomicWrite(seqNrs.map(seqNr => PersistentRepr(s"e$seqNr", seqNr.toLong, pid)))))
      .futureValue shouldBe Nil

  private def orderings(pid: String): List[Long] =
    TestDataSources.queryLongs(s"select ordering from journal where persistence_id = '$pid' order by sequence_number")

  private def partitions(): List[Long] =
    TestDataSources.queryLongs(
      "select substring(c.relname from 3)::bigint from pg_inherits i join pg_class c on c.oid = i.inhrelid " +
        "join pg_class p on p.oid = i.inhparent where p.relname = 'journal' order by 1"
    )

  private def margin: Long =
    new OrderingPartitions(journalConfig, database.writerLaneCount, org.slf4j.LoggerFactory.getLogger(getClass)).margin

  "The partitioned layout" should "take the orderings from the sequence in the INSERT, without gaps" in {
    val pid = s"p-${UUID.randomUUID()}"
    (1 to 50).foreach(i => write(pid, (i * 3 - 2) to (i * 3)))
    val written = orderings(pid)
    written shouldBe (written.head until written.head + 150).toList
  }

  it should "create the partitions ahead of the highest ordering written, with their unique index" in {
    val pid = s"p-${UUID.randomUUID()}"
    write(pid, 1 to 1)
    partitions() shouldBe (0L to (1 + margin) / partitionSize).toList
    TestDataSources.queryLongs(
      "select count(*) from pg_indexes where indexname = 'j_0_persistence_sequence_idx'"
    ) shouldBe List(1L)
    // far enough into the partitions created that the margin goes past them
    val target = partitions().last * partitionSize + partitionSize - margin + 1
    TestDataSources.executeSql(s"select setval('journal_ordering_seq', $target)")
    write(pid, 2 to 2)
    orderings(pid).last shouldBe target + 1
    partitions() shouldBe (0L to (target + 1 + margin) / partitionSize).toList
  }

  it should "write rows that go past the partitions created ahead, at the price of a gap" in {
    val pid = s"p-${UUID.randomUUID()}"
    write(pid, 1 to 1)
    // as if other nodes had written that many rows: the next INSERT fails for want of a partition, the lane creates it
    // and inserts again
    val target = (partitions().last + 3) * partitionSize + 10
    TestDataSources.executeSql(s"select setval('journal_ordering_seq', $target)")
    write(pid, 2 to 4)
    val written = orderings(pid)
    written should have size 4
    written.drop(1).head should be > target
    written.drop(1) shouldBe (written(1) until written(1) + 3).toList
    partitions() should contain((written.last + margin) / partitionSize)
  }

  it should "write atomic writes of more rows than one INSERT takes, over several partitions" in {
    val pid = s"p-${UUID.randomUUID()}"
    write(pid, 1 to 2500)
    val written = orderings(pid)
    written shouldBe (written.head until written.head + 2500).toList
  }

  it should "create partitions without deadlocking the INSERTs that already hold the journal" in {
    // Regression: the partitions' DDL went as one text, so one transaction. `create index if not exists` on the
    // partition of the sequence's last value kept that partition locked (share) until `create table` of the next
    // partition got the journal (access exclusive), and an INSERT holding the journal that routed a row to the first
    // partition closed the cycle: Postgres aborted one of them (40P01).
    TestDataSources.executeSql(
      s"create table j_0 partition of journal for values from (0) to ($partitionSize);" +
        "create unique index j_0_persistence_sequence_idx on j_0 (persistence_id, sequence_number)"
    )
    // the sequence in partition 0, close enough to its end that the partitions after it are to be created
    TestDataSources.executeSql(s"select setval('journal_ordering_seq', ${partitionSize - 1})")
    val ordering =
      new OrderingPartitions(journalConfig, database.writerLaneCount, org.slf4j.LoggerFactory.getLogger(getClass))
    TestDataSources.withConnection { insert =>
      val st = insert.createStatement()
      try {
        insert.setAutoCommit(false)
        // the INSERT is the one to give up when they deadlock, as when it waits the longer
        st.execute("set deadlock_timeout = '100ms'")
        // as an INSERT holds the journal from its planning, before it routes its rows to their partitions (without
        // `only`, the lock would take the partitions too)
        st.execute("lock table only journal in row exclusive mode")
        val ddl = scala.concurrent.Future {
          TestDataSources.withConnection { connection =>
            Jdbc.executeText(connection.createStatement(), sql"set deadlock_timeout = '10s'")
            ordering.afterMissingPartition(connection)
          }
        }(system.dispatcher)
        // the DDL waits for the journal, to create partition 1
        eventually {
          TestDataSources.queryLongs(
            "select count(*) from pg_locks " +
              "where relation = 'journal'::regclass and mode = 'AccessExclusiveLock' and not granted"
          ) shouldBe List(1L)
        }
        // the INSERT routes a row to partition 0
        st.execute("lock table j_0 in row exclusive mode")
        insert.commit()
        ddl.futureValue
      } finally st.close()
    }
    partitions() should contain(1L)
  }
}
