package org.apache.pekko.persistence.postgres.db

import org.apache.pekko.persistence.postgres.SimpleSpec
import org.scalatest.time.{Millis, Seconds, Span}

import java.sql.{Connection, SQLException}
import java.util.concurrent.{CountDownLatch, RejectedExecutionException}
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.concurrent.duration.*

class ReaderPoolSpec extends SimpleSpec {
  import TestDataSources.*
  import WriterLanesSpec.{backendPid, terminateOwnBackend, ValidationTimeout}

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(Span(30, Seconds), Span(20, Millis))

  private def withReaders[A](
      dataSource: javax.sql.DataSource,
      maxThreads: Int,
      maxQueued: Int = DatabaseSettings.DefaultQueueSize
  )(
      f: ReaderPool => A
  ): A = {
    val readers = new ReaderPool(dataSource, ValidationTimeout, maxThreads, "test", maxQueued)
    try f(readers)
    finally readers.close()
  }

  private def sleepAndGetBackend(seconds: Double)(c: Connection): Int = {
    val st = c.createStatement()
    try st.execute(s"select pg_sleep($seconds)")
    finally st.close()
    backendPid(c)
  }

  // The reader thread a read runs on
  private def readerName(c: Connection): String = Thread.currentThread().getName

  "A reader pool" should "borrow a connection for each read and give it back right after" in {
    val dataSource = new CountingDataSource(simple())
    withReaders(dataSource, maxThreads = 4) { readers =>
      (1 to 3).foreach { n =>
        readers.run(backendPid).futureValue
        eventually(dataSource.closed.get shouldBe n)
      }
      // also after a read that fails without touching the database
      readers.run[Int](_ => throw new IllegalArgumentException("not a database error")).failed.futureValue
      eventually(dataSource.closed.get shouldBe 4)
      dataSource.borrowed.get shouldBe 4
      readers.startedThreads shouldBe 1
    }
  }

  it should "start readers on demand, up to its maximum" in {
    withReaders(simple(), maxThreads = 2) { readers =>
      val reads: Seq[Future[String]] = (1 to 4).map(_ => readers.run { c => sleepAndGetBackend(0.2)(c); readerName(c) })
      val names = reads.map(_.futureValue)
      readers.startedThreads shouldBe 2
      names.distinct.size shouldBe 2
    }
  }

  it should "run a read queued by the completion of another one on the same reader, without starting another" in {
    withReaders(simple(), maxThreads = 4) { readers =>
      implicit val ec: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.parasitic
      (1 to 50).foreach { _ =>
        val chained = readers.run(readerName).flatMap(first => readers.run(readerName).map(second => (first, second)))
        val (first, second) = chained.futureValue
        second shouldBe first
      }
      readers.startedThreads shouldBe 1
    }
  }

  it should "run a read submitted by another thread as a read completes on that reader, without starting another" in {
    withReaders(simple(), maxThreads = 4) { readers =>
      val release = new CountDownLatch(1)
      val first = readers.run { c =>
        release.await()
        readerName(c)
      }
      val next = Promise[Future[String]]()
      // Runs on the reader thread as it completes the first read, before it polls for the next one: the next read is
      // submitted by another thread then, as by a caller woken by that completion
      first.onComplete { _ =>
        val submitter = new Thread(() => { next.success(readers.run(readerName)); () })
        submitter.start()
        submitter.join()
      }(ExecutionContext.parasitic)
      release.countDown()
      next.future.futureValue.futureValue shouldBe first.futureValue
      readers.startedThreads shouldBe 1
    }
  }

  it should "fail a read whose statement fails, and give its connection back to the pool" in {
    val dataSource = new CountingDataSource(simple())
    withPool(dataSource) { pool =>
      withReaders(pool, maxThreads = 1) { readers =>
        val before = readers.run(backendPid).futureValue
        readers
          .run { c =>
            val st = c.createStatement()
            try st.executeQuery("select * from table_that_does_not_exist")
            finally st.close()
          }
          .failed
          .futureValue shouldBe a[SQLException]
        readers.run(backendPid).futureValue shouldBe before
        dataSource.closed.get shouldBe 0
      }
    }
  }

  it should "discard its connection after a connection failure, so the next read runs on a fresh one" in {
    val dataSource = new CountingDataSource(simple())
    // HikariCP would evict the connection itself on 57P01: kept from it, only the reader's discard replaces it
    withPool(dataSource, evictOnErrors = false) { pool =>
      withReaders(pool, maxThreads = 1) { readers =>
        val before = readers.run(backendPid).futureValue
        readers.run(terminateOwnBackend).failed.futureValue shouldBe a[SQLException]
        readers.run(backendPid).futureValue should not be before
        eventually(dataSource.closed.get shouldBe 1)
      }
    }
  }

  it should "discard its connection after a failure without SQL state, which HikariCP does not evict on" in {
    val dataSource = new CountingDataSource(simple())
    withPool(dataSource) { pool =>
      withReaders(pool, maxThreads = 1) { readers =>
        val before = readers.run(backendPid).futureValue
        readers
          .run[Int](_ => throw new SQLException("An I/O error occurred while sending to the backend."))
          .failed
          .futureValue shouldBe a[SQLException]
        readers.run(backendPid).futureValue should not be before
        eventually(dataSource.closed.get shouldBe 1)
      }
    }
  }

  it should "give its connection back after a read fails without touching the database" in {
    withPool(simple()) { pool =>
      withReaders(pool, maxThreads = 1) { readers =>
        val before = readers.run(backendPid).futureValue
        readers
          .run[Int](_ => throw new IllegalArgumentException("not a database error"))
          .failed
          .futureValue shouldBe an[
          IllegalArgumentException
        ]
        readers.run(backendPid).futureValue shouldBe before
      }
    }
  }

  it should "discard a connection left in a transaction" in {
    withPool(simple()) { pool =>
      withReaders(pool, maxThreads = 1) { readers =>
        val before = readers.run(backendPid).futureValue
        readers.run { c =>
          c.setAutoCommit(false)
          backendPid(c)
        }.futureValue shouldBe before
        readers.run(backendPid).futureValue should not be before
      }
    }
  }

  it should "fail reads once closed" in {
    val readers = new ReaderPool(simple(), ValidationTimeout, 1, "test")
    readers.run(backendPid).futureValue
    readers.close()
    readers.run(backendPid).failed.futureValue shouldBe an[IllegalStateException]
  }

  it should "reject a read at once when its queue is full" in {
    withReaders(simple(), maxThreads = 1, maxQueued = 2) { readers =>
      val blocker = readers.run(sleepAndGetBackend(0.5))
      eventually(readers.startedThreads shouldBe 1)
      Thread.sleep(50)
      val queued = (1 to 2).map(_ => readers.run(backendPid))
      readers.run(backendPid).failed.futureValue shouldBe a[RejectedExecutionException]
      readers.stats.rejectedTasks shouldBe 1L
      blocker.futureValue
      queued.foreach(_.futureValue)
    }
  }

  it should "count the reads run and failed, the time busy and the time reads waited" in {
    withReaders(simple(), maxThreads = 1) { readers =>
      val before = readers.stats
      (before.maxThreads, before.startedThreads, before.tasks, before.busyNanos) shouldBe (1, 0, 0L, 0L)
      val first = readers.run(sleepAndGetBackend(0.3))
      // queued behind the first read, on the only reader
      val failing = readers.run[Int](_ => throw new SQLException("failed"))
      first.futureValue
      failing.failed.futureValue.getMessage shouldBe "failed"
      eventually(readers.stats.tasks shouldBe 2L)
      val stats = readers.stats
      (stats.startedThreads, stats.queuedTasks, stats.failedTasks, stats.rejectedTasks) shouldBe (1, 0, 1L, 0L)
      stats.busyNanos should be >= 300.millis.toNanos
      stats.queueWaitNanos should be >= 150.millis.toNanos
      eventually(readers.stats.idleThreads shouldBe 1)
    }
  }
}
