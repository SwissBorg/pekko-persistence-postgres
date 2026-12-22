package org.apache.pekko.persistence.postgres.db

import org.apache.pekko.persistence.postgres.SimpleSpec
import org.scalatest.time.{Millis, Seconds, Span}

import java.sql.{Connection, SQLException}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, Executors, TimeUnit}
import javax.sql.DataSource
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try

object WriterLanesSpec {

  /** Inserts (pid, seq) rows; sleeps first when a job asks for it, to hold the lane while other jobs queue up. */
  class TestWriter(val maxBatchWeight: Int) extends BatchWriter[TestJob] {
    // jobs per batch and backend process id, for the batches written
    val batches = new ConcurrentLinkedQueue[(Int, Int)]()
    // backend process id of every batch attempted, written or not
    val attempts = new ConcurrentLinkedQueue[Int]()

    override def write(connection: Connection, jobs: scala.collection.IndexedSeq[TestJob]): Unit = {
      val backend = backendPid(connection)
      attempts.add(backend)
      val sleep = jobs.map(_.sleepMillis).max
      if (sleep > 0) {
        val st = connection.createStatement()
        try st.execute(s"select pg_sleep(${sleep / 1000.0})")
        finally st.close()
      }
      val rows = jobs.flatMap(job => job.seqs.map(seq => (job.pid, seq)))
      val ps = connection.prepareStatement(
        "insert into lane_test (pid, seq) values " + rows.map(_ => "(?,?)").mkString(",")
      )
      try {
        rows.zipWithIndex.foreach { case ((pid, seq), i) =>
          ps.setString(2 * i + 1, pid)
          ps.setLong(2 * i + 2, seq)
        }
        ps.executeUpdate()
      } finally ps.close()
      batches.add((jobs.size, backend))
    }
  }

  final class TestJob(val pid: String, val seqs: Seq[Long], val writer: TestWriter, val sleepMillis: Int = 0)
      extends LaneJob {
    val promise: Promise[Unit] = Promise[Unit]()
    override val weight: Int = seqs.size
    override def succeed(): Unit = promise.trySuccess(())
    override def fail(cause: Throwable): Unit = promise.tryFailure(cause)
    override def hasSucceeded: Boolean = promise.future.value.exists(_.isSuccess)
    def future: Future[Unit] = promise.future
  }

  def backendPid(connection: Connection): Int = {
    val st = connection.createStatement()
    try {
      val rs = st.executeQuery("select pg_backend_pid()")
      rs.next()
      rs.getInt(1)
    } finally st.close()
  }

  /** The validity check timeout the lanes and readers of the tests use, for a data source other than HikariCP. */
  val ValidationTimeout: FiniteDuration = 5.seconds

  /** A statement that ends its own connection's backend, as a failover or a dead socket would: it fails with 57P01. */
  def terminateOwnBackend(connection: Connection): Unit = {
    val st = connection.createStatement()
    try st.execute("select pg_terminate_backend(pg_backend_pid())")
    finally st.close()
  }

  /** A data source whose borrows block (interruptibly) once `blocked` is set, as with an unreachable database. */
  class BlockingDataSource(underlying: DataSource) extends CountingDataSource(underlying) {
    val blocked = new java.util.concurrent.atomic.AtomicBoolean(false)
    val waiting = new java.util.concurrent.atomic.AtomicInteger()
    override def getConnection: Connection =
      if (!blocked.get) super.getConnection
      else {
        waiting.incrementAndGet()
        try {
          Thread.sleep(60000)
          throw new SQLException("timed out")
        } catch { case e: InterruptedException => throw new SQLException("interrupted", e) }
        finally waiting.decrementAndGet()
      }
  }
}

class WriterLanesSpec extends SimpleSpec {
  import TestDataSources.*
  import WriterLanesSpec.*

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(Span(30, Seconds), Span(20, Millis))

  override def beforeEach(): Unit = {
    super.beforeEach()
    executeSql("""drop table if exists lane_test;
        |create table lane_test (id bigserial primary key, pid text not null, seq bigint not null, unique (pid, seq))
        |""".stripMargin)
  }

  override def afterAll(): Unit = {
    executeSql("drop table if exists lane_test")
    super.afterAll()
  }

  private def withLanes[A](dataSource: DataSource, lanes: Int, networkTimeout: Option[FiniteDuration] = None)(
      f: WriterLanes => A
  ): A = {
    val writerLanes = new WriterLanes(dataSource, ValidationTimeout, networkTimeout, lanes, "test")
    try f(writerLanes)
    finally writerLanes.close()
  }

  private def rowsOf(pid: String): List[Long] =
    queryLongs(s"select seq from lane_test where pid = '$pid' order by id")

  "A writer lane" should "write the jobs queued while it writes a batch together, in one batch" in {
    withLanes(simple(), lanes = 1) { lanes =>
      val writer = new TestWriter(maxBatchWeight = 100)
      val blocker = new TestJob("blocker", Seq(1L), writer, sleepMillis = 300)
      lanes.submit("blocker", blocker)
      eventually(writer.attempts.size shouldBe 1)
      // 50 writes of 10 persistence ids arrive while the lane sleeps on the first batch
      val jobs = (1 to 50).map(i => new TestJob(s"pid-${i % 10}", Seq(i.toLong), writer))
      jobs.foreach(job => lanes.submit(job.pid, job))
      (blocker +: jobs).foreach(_.future.futureValue)
      writer.batches.asScala.toList.map(_._1) shouldBe List(1, 50)
      queryLongs("select count(*) from lane_test") shouldBe List(51L)
    }
  }

  it should "split what is queued in batches of at most the writer's batch weight" in {
    withLanes(simple(), lanes = 1) { lanes =>
      val writer = new TestWriter(maxBatchWeight = 10)
      val blocker = new TestJob("blocker", Seq(1L), writer, sleepMillis = 300)
      lanes.submit("blocker", blocker)
      eventually(writer.attempts.size shouldBe 1)
      // 12 jobs of 3 rows: 3 jobs (9 rows) per batch
      val jobs = (1 to 12).map(i => new TestJob("pid", Seq(3L * i, 3L * i + 1, 3L * i + 2), writer))
      jobs.foreach(job => lanes.submit(job.pid, job))
      jobs.foreach(_.future.futureValue)
      writer.batches.asScala.toList.map(_._1) shouldBe List(1, 3, 3, 3, 3)
      rowsOf("pid") shouldBe (3L to 38L).toList
    }
  }

  "Writer lanes" should "route a persistence id to one lane and keep its writes in submission order" in {
    withLanes(simple(), lanes = 4) { lanes =>
      val writer = new TestWriter(maxBatchWeight = 400)
      val pids = (1 to 20).map(i => s"pid-$i")
      pids.map(lanes.laneOf).toSet.size should be > 1
      pids.foreach(pid => lanes.laneOf(pid) shouldBe lanes.laneOf(pid))
      // 4 threads, each writing 5 of the persistence ids, interleaved, 100 writes each
      val pool = Executors.newFixedThreadPool(4)
      val start = new CountDownLatch(1)
      val futures = new ConcurrentLinkedQueue[Future[Unit]]()
      try {
        pids.grouped(5).foreach { group =>
          pool.execute { () =>
            start.await()
            for (seq <- 1L to 100L; pid <- group) {
              val job = new TestJob(pid, Seq(seq), writer)
              futures.add(job.future)
              lanes.submit(pid, job)
            }
          }
        }
        start.countDown()
        pool.shutdown()
        pool.awaitTermination(30, TimeUnit.SECONDS) shouldBe true
        futures.asScala.foreach(_.futureValue)
      } finally pool.shutdownNow()
      pids.foreach(pid => rowsOf(pid) shouldBe (1L to 100L).toList)
      // several writes were written together
      writer.batches.size should be < 2000
    }
  }

  "A writer lane" should "fail every job of a failing batch, and give its connection back after a statement error" in {
    val dataSource = new CountingDataSource(simple())
    withPool(dataSource) { pool =>
      withLanes(pool, lanes = 1) { lanes =>
        val writer = new TestWriter(maxBatchWeight = 100)
        val first = new TestJob("pid", Seq(1L), writer)
        lanes.submit("pid", first)
        first.future.futureValue
        val firstBackend = writer.batches.asScala.head._2

        // a duplicate and a valid write, batched together behind a blocker
        val blocker = new TestJob("blocker", Seq(1L), writer, sleepMillis = 300)
        lanes.submit("blocker", blocker)
        eventually(writer.attempts.size shouldBe 2)
        val duplicate = new TestJob("pid", Seq(1L), writer)
        val valid = new TestJob("other", Seq(7L), writer)
        lanes.submit("pid", duplicate)
        lanes.submit("other", valid)
        blocker.future.futureValue
        duplicate.future.failed.futureValue shouldBe a[SQLException]
        valid.future.failed.futureValue shouldBe a[SQLException]
        rowsOf("other") shouldBe Nil

        val next = new TestJob("other", Seq(8L), writer)
        lanes.submit("other", next)
        next.future.futureValue
        // a unique violation leaves the connection usable: the lane gives it back to the pool, which hands it out again
        writer.batches.asScala.last._2 shouldBe firstBackend
        rowsOf("other") shouldBe List(8L)
        dataSource.borrowed.get shouldBe 1
        dataSource.closed.get shouldBe 0
      }
    }
  }

  it should "give its connection back after a statement timeout, and fail only the batch that timed out" in {
    val dataSource = new CountingDataSource(simple())
    withPool(dataSource) { pool =>
      withLanes(pool, lanes = 1) { lanes =>
        val writer = new TestWriter(maxBatchWeight = 100)
        val first = new TestJob("pid-timeout", Seq(1L), writer)
        lanes.submit("pid-timeout", first)
        first.future.futureValue
        val firstBackend = writer.batches.asScala.head._2

        // a statement_timeout on the lane's connection, then a batch that sleeps past it: the server cancels it (57014)
        val slowWriter = new TestWriter(maxBatchWeight = 100) {
          override def write(connection: Connection, jobs: scala.collection.IndexedSeq[TestJob]): Unit = {
            val st = connection.createStatement()
            try {
              st.execute("set statement_timeout = '200ms'")
              super.write(connection, jobs)
            } finally {
              // scoped to this batch: the next writes on the connection run without it
              st.execute("set statement_timeout = 0")
              st.close()
            }
          }
        }
        val slow = new TestJob("pid-timeout", Seq(2L), slowWriter, sleepMillis = 2000)
        lanes.submit("pid-timeout", slow)
        slow.future.failed.futureValue match {
          case e: SQLException => e.getSQLState shouldBe "57014"
          case other           => fail(s"expected a statement timeout, got $other")
        }
        rowsOf("pid-timeout") shouldBe List(1L)

        val next = new TestJob("pid-timeout", Seq(3L), writer)
        lanes.submit("pid-timeout", next)
        next.future.futureValue
        // the same backend: the lane gave its connection back, and the next write got it again
        slowWriter.attempts.asScala.toList shouldBe List(firstBackend)
        writer.batches.asScala.last._2 shouldBe firstBackend
        rowsOf("pid-timeout") shouldBe List(1L, 3L)
        dataSource.borrowed.get shouldBe 1
        dataSource.closed.get shouldBe 0
      }
    }
  }

  it should "discard its connection after a connection failure, so the next batch writes on a fresh one" in {
    val dataSource = new CountingDataSource(simple())
    // HikariCP would evict the connection itself on 57P01: kept from it, only the lane's discard replaces it
    withPool(dataSource, evictOnErrors = false) { pool =>
      withLanes(pool, lanes = 1) { lanes =>
        val writer = new TestWriter(maxBatchWeight = 100)
        val first = new TestJob("pid-term", Seq(1L), writer)
        lanes.submit("pid-term", first)
        first.future.futureValue
        val firstBackend = writer.batches.asScala.head._2
        // the backend dies during the batch
        val dying = new TestWriter(maxBatchWeight = 100) {
          override def write(connection: Connection, jobs: scala.collection.IndexedSeq[TestJob]): Unit =
            terminateOwnBackend(connection)
        }
        val failed = new TestJob("pid-term", Seq(2L), dying)
        lanes.submit("pid-term", failed)
        failed.future.failed.futureValue shouldBe a[SQLException]
        val next = new TestJob("pid-term", Seq(3L), writer)
        lanes.submit("pid-term", next)
        next.future.futureValue
        writer.batches.asScala.last._2 should not be firstBackend
        dataSource.borrowed.get shouldBe 2
        eventually(dataSource.closed.get shouldBe 1)
      }
    }
  }

  it should "discard its connection after a failure without SQL state, which HikariCP does not evict on" in {
    val dataSource = new CountingDataSource(simple())
    withPool(dataSource) { pool =>
      withLanes(pool, lanes = 1) { lanes =>
        val writer = new TestWriter(maxBatchWeight = 100)
        val first = new TestJob("pid-io", Seq(1L), writer)
        lanes.submit("pid-io", first)
        first.future.futureValue
        val firstBackend = writer.batches.asScala.head._2
        val broken = new TestWriter(maxBatchWeight = 100) {
          override def write(connection: Connection, jobs: scala.collection.IndexedSeq[TestJob]): Unit =
            throw new SQLException("An I/O error occurred while sending to the backend.")
        }
        val failed = new TestJob("pid-io", Seq(2L), broken)
        lanes.submit("pid-io", failed)
        failed.future.failed.futureValue shouldBe a[SQLException]
        val next = new TestJob("pid-io", Seq(3L), writer)
        lanes.submit("pid-io", next)
        next.future.futureValue
        writer.batches.asScala.last._2 should not be firstBackend
        rowsOf("pid-io") shouldBe List(1L, 3L)
        dataSource.borrowed.get shouldBe 2
        eventually(dataSource.closed.get shouldBe 1)
      }
    }
  }

  it should "discard a connection its writer left out of auto-commit, rather than give back an open transaction" in {
    // HikariCP would roll the transaction back and hand the same connection out again: only the lane replaces it
    val dataSource = new CountingDataSource(simple())
    withPool(dataSource) { pool =>
      withLanes(pool, lanes = 1) { lanes =>
        val writer = new TestWriter(maxBatchWeight = 100)
        val first = new TestJob("pid-tx", Seq(1L), writer)
        lanes.submit("pid-tx", first)
        first.future.futureValue
        val firstBackend = writer.batches.asScala.head._2
        // a statement error after an insert in a transaction the writer opened and did not end
        val leaving = new TestWriter(maxBatchWeight = 100) {
          override def write(connection: Connection, jobs: scala.collection.IndexedSeq[TestJob]): Unit = {
            connection.setAutoCommit(false)
            super.write(connection, jobs)
            throw new SQLException("a row refused after its insert", "22023")
          }
        }
        val failed = new TestJob("pid-tx", Seq(2L), leaving)
        lanes.submit("pid-tx", failed)
        failed.future.failed.futureValue shouldBe a[SQLException]
        val next = new TestJob("pid-tx", Seq(3L), writer)
        lanes.submit("pid-tx", next)
        next.future.futureValue
        leaving.batches.asScala.map(_._2).toList shouldBe List(firstBackend)
        writer.batches.asScala.last._2 should not be firstBackend
        // the insert of the open transaction was never committed
        rowsOf("pid-tx") shouldBe List(1L, 3L)
        dataSource.borrowed.get shouldBe 2
        eventually(dataSource.closed.get shouldBe 1)
      }
    }
  }

  "A borrowed connection" should "give its slot back to the pool even when its network timeout cannot be restored" in {
    // Regression: a failing setNetworkTimeout skipped close(), so the connection never went back to the pool
    val dataSource = new CountingDataSource(simple())
    dataSource.failRestoringNetworkTimeout = true
    val connection = new BorrowedConnection(dataSource, ValidationTimeout, Some(5.seconds), "t")
    backendPid(connection.get())
    connection.release()
    connection.isBorrowed shouldBe false
    dataSource.closed.get shouldBe 1
  }

  "A writer lane" should "fail the jobs when no connection can be borrowed, and write once the database is reachable again" in {
    val reachable = new java.util.concurrent.atomic.AtomicBoolean(false)
    val underlying = simple()
    val flaky = new CountingDataSource(underlying) {
      override def getConnection: Connection =
        if (reachable.get) super.getConnection else throw new SQLException("unreachable")
    }
    withLanes(flaky, lanes = 1) { lanes =>
      val writer = new TestWriter(maxBatchWeight = 100)
      val failed = new TestJob("pid", Seq(1L), writer)
      lanes.submit("pid", failed)
      failed.future.failed.futureValue.getMessage shouldBe "unreachable"
      reachable.set(true)
      val written = new TestJob("pid", Seq(1L), writer)
      lanes.submit("pid", written)
      written.future.futureValue
      rowsOf("pid") shouldBe List(1L)
    }
  }

  it should "fail the queued jobs when the lanes are closed" in {
    val dataSource = simple()
    val lanes = new WriterLanes(dataSource, ValidationTimeout, None, 1, "test")
    val writer = new TestWriter(maxBatchWeight = 1)
    val blocker = new TestJob("pid", Seq(1L), writer, sleepMillis = 300)
    lanes.submit("pid", blocker)
    eventually(writer.attempts.size shouldBe 1)
    val queued = new TestJob("pid", Seq(2L), writer)
    lanes.submit("pid", queued)
    lanes.close()
    blocker.future.futureValue
    queued.future.failed.futureValue shouldBe an[IllegalStateException]
    val late = new TestJob("pid", Seq(3L), writer)
    lanes.submit("pid", late)
    late.future.failed.futureValue shouldBe an[IllegalStateException]
    Try(Await.result(late.future, 1.second)).isFailure shouldBe true
  }

  it should "fail a batch whose answer does not come within the network timeout, then write on a fresh connection" in {
    // Regression: without a network timeout, a statement waiting on a dead socket blocked its lane forever
    val dataSource = new CountingDataSource(simple())
    withPool(dataSource) { pool =>
      withLanes(pool, lanes = 1, networkTimeout = Some(500.millis)) { lanes =>
        val writer = new TestWriter(maxBatchWeight = 100)
        val first = new TestJob("pid", Seq(1L), writer)
        lanes.submit("pid", first)
        first.future.futureValue
        val firstBackend = writer.batches.asScala.head._2

        // the answer to this one comes after 5 s: the lane gives up after 500 ms
        val started = System.nanoTime()
        val stuck = new TestJob("pid", Seq(2L), writer, sleepMillis = 5000)
        lanes.submit("pid", stuck)
        stuck.future.failed.futureValue shouldBe a[SQLException]
        (System.nanoTime() - started).nanos should be < 4.seconds

        val next = new TestJob("pid", Seq(3L), writer)
        lanes.submit("pid", next)
        next.future.futureValue
        // the connection that timed out was discarded, not given back
        writer.batches.asScala.last._2 should not be firstBackend
        rowsOf("pid") shouldBe List(1L, 3L)
      }
    }
  }

  it should "borrow a connection for each batch and give it back right after" in {
    val dataSource = new CountingDataSource(simple())
    withLanes(dataSource, lanes = 1) { lanes =>
      val writer = new TestWriter(maxBatchWeight = 100)
      // the lane borrows nothing until it writes
      Thread.sleep(200)
      dataSource.borrowed.get shouldBe 0
      (1L to 3L).foreach { seq =>
        val job = new TestJob("pid", Seq(seq), writer)
        lanes.submit("pid", job)
        job.future.futureValue
        eventually(dataSource.closed.get shouldBe seq.toInt)
      }
      dataSource.borrowed.get shouldBe 3
      rowsOf("pid") shouldBe List(1L, 2L, 3L)
    }
  }

  it should "stop within a few seconds when its lanes wait for connections of an unreachable database" in {
    // Regression: closing joined each lane for 10 s, one after the other, without interrupting their borrows
    val dataSource = new BlockingDataSource(simple())
    dataSource.blocked.set(true)
    val lanes = new WriterLanes(dataSource, ValidationTimeout, None, 4, "test")
    val writer = new TestWriter(maxBatchWeight = 1)
    // a write on each lane, each waiting for a connection, and one more queued behind one of them
    val pids = Iterator.from(1).map(i => s"pid-$i").distinctBy(lanes.laneOf).take(4).toList
    val waiting = pids.map(pid => new TestJob(pid, Seq(1L), writer))
    waiting.foreach(job => lanes.submit(job.pid, job))
    eventually(dataSource.waiting.get shouldBe 4)
    val queued = new TestJob(pids.head, Seq(2L), writer)
    lanes.submit(pids.head, queued)
    val started = System.nanoTime()
    lanes.close()
    (System.nanoTime() - started).nanos should be < 5.seconds
    lanes.threads.exists(_.isAlive) shouldBe false
    (queued :: waiting).foreach(_.future.failed.futureValue shouldBe an[Exception])
  }

  "Writer lanes' stats" should "count the batches, jobs and weight written, the time busy and the time jobs waited" in {
    withLanes(simple(), lanes = 2) { lanes =>
      lanes.stats.map(_.index) shouldBe Vector(0, 1)
      val writer = new TestWriter(maxBatchWeight = 100)
      val blocker = new TestJob("blocker", Seq(1L), writer, sleepMillis = 300)
      val lane = lanes.laneOf("blocker")
      lanes.submit("blocker", blocker)
      eventually(lanes.stats(lane).inFlightJobs shouldBe 1)
      // 5 jobs of 2 rows queued on the same lane behind the batch that sleeps 300 ms
      val jobs = (1 to 5).map(i => new TestJob("pid", Seq(10L * i, 10L * i + 1), writer))
      jobs.foreach(job => lanes.submit("blocker", job))
      lanes.stats(lane).queuedJobs shouldBe 5
      (blocker +: jobs).foreach(_.future.futureValue)
      eventually(lanes.stats(lane).inFlightJobs shouldBe 0)
      val stats = lanes.stats(lane)
      (stats.queuedJobs, stats.batches, stats.failedBatches, stats.jobs, stats.weight) shouldBe (0, 2L, 0L, 6L, 11L)
      stats.busyNanos should be >= 300.millis.toNanos
      // the 5 jobs waited for the first batch to end
      stats.queueWaitNanos should be >= 5 * 150.millis.toNanos
      val other = lanes.stats(1 - lane)
      (other.batches, other.jobs, other.busyNanos, other.queueWaitNanos) shouldBe (0L, 0L, 0L, 0L)
    }
  }

  it should "count the failed batches" in {
    withLanes(simple(), lanes = 1) { lanes =>
      val writer = new TestWriter(maxBatchWeight = 100)
      val first = new TestJob("pid", Seq(1L), writer)
      lanes.submit("pid", first)
      first.future.futureValue
      val duplicate = new TestJob("pid", Seq(1L), writer)
      lanes.submit("pid", duplicate)
      duplicate.future.failed.futureValue shouldBe a[SQLException]
      eventually(lanes.stats(0).batches shouldBe 2L)
      (lanes.stats(0).failedBatches, lanes.stats(0).jobs) shouldBe (1L, 2L)
    }
  }

  it should "not count as failed a batch whose writer throws after completing its jobs" in {
    withLanes(simple(), lanes = 1) { lanes =>
      // As the partitioned layout does: the jobs complete once written, then the partitions ahead fail to be created
      val writer = new TestWriter(maxBatchWeight = 100) {
        override def write(connection: Connection, jobs: scala.collection.IndexedSeq[TestJob]): Unit = {
          super.write(connection, jobs)
          jobs.foreach(_.succeed())
          throw new SQLException("after the write", "08006")
        }
      }
      val job = new TestJob("pid", Seq(1L), writer)
      lanes.submit("pid", job)
      job.future.futureValue
      eventually(lanes.stats(0).batches shouldBe 1L)
      lanes.stats(0).failedBatches shouldBe 0L
    }
  }

  it should "count as failed a batch whose writer fails its jobs itself, then throws" in {
    withLanes(simple(), lanes = 1) { lanes =>
      val writer = new TestWriter(maxBatchWeight = 100) {
        override def write(connection: Connection, jobs: scala.collection.IndexedSeq[TestJob]): Unit = {
          jobs.foreach(_.fail(new SQLException("its partitions", "42P01")))
          throw new SQLException("then the batch", "57014")
        }
      }
      val job = new TestJob("pid", Seq(1L), writer)
      lanes.submit("pid", job)
      job.future.failed.futureValue shouldBe a[SQLException]
      eventually(lanes.stats(0).batches shouldBe 1L)
      lanes.stats(0).failedBatches shouldBe 1L
    }
  }

  it should "refuse a job when as many jobs wait on its lane as allowed, and count it" in {
    withLanes(simple(), lanes = 1) { lanes =>
      val writer = new TestWriter(maxBatchWeight = 100)
      val blocker = new TestJob("blocker", Seq(1L), writer, sleepMillis = 300)
      lanes.submit("blocker", blocker)
      eventually(lanes.stats(0).inFlightJobs shouldBe 1)
      val queued = (1 to 2).map(i => new TestJob("pid", Seq(i.toLong), writer))
      queued.map(job => lanes.trySubmit("pid", job, maxQueued = 2)) shouldBe List(true, true)
      val refused = new TestJob("pid", Seq(3L), writer)
      lanes.trySubmit("pid", refused, maxQueued = 2) shouldBe false
      lanes.stats(0).rejectedJobs shouldBe 1L
      (blocker +: queued).foreach(_.future.futureValue)
      refused.future.isCompleted shouldBe false
      rowsOf("pid") shouldBe List(1L, 2L)
    }
  }
}
