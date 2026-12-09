package org.apache.pekko.persistence.postgres.db

import org.apache.pekko.persistence.postgres.SimpleSpec
import org.scalatest.time.{Millis, Seconds, Span}

import java.sql.{Connection, SQLException}
import java.util.concurrent.{CountDownLatch, RejectedExecutionException}
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.concurrent.duration.*

class ReaderPoolSpec extends SimpleSpec {
  import TestDataSources.*
  import WriterLanesSpec.{backendPid, pinning, BlockingDataSource}

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(Span(30, Seconds), Span(20, Millis))

  private def withReaders[A](
      dataSource: javax.sql.DataSource,
      maxThreads: Int,
      extraSettings: String = "",
      adjust: PinningSettings => PinningSettings = identity,
      maxQueued: Int = DatabaseSettings.DefaultQueueSize
  )(
      f: ReaderPool => A
  ): A = {
    val readers = new ReaderPool(dataSource, adjust(pinning(extraSettings)), maxThreads, "test", maxQueued)
    try f(readers)
    finally readers.close()
  }

  private def sleepAndGetBackend(seconds: Double)(c: Connection): Int = {
    val st = c.createStatement()
    try st.execute(s"select pg_sleep($seconds)")
    finally st.close()
    backendPid(c)
  }

  "A reader pool" should "run reads on a pinned connection, reused from one read to the next" in {
    val dataSource = new CountingDataSource(simple())
    withReaders(dataSource, maxThreads = 4) { readers =>
      val backends = (1 to 20).map(_ => readers.run(backendPid).futureValue)
      backends.distinct.size shouldBe 1
      readers.startedThreads shouldBe 1
      dataSource.borrowed.get shouldBe 1
    }
  }

  it should "start readers on demand, up to its maximum" in {
    withReaders(simple(), maxThreads = 2) { readers =>
      val reads: Seq[Future[Int]] = (1 to 4).map(_ => readers.run(sleepAndGetBackend(0.2)))
      val backends = reads.map(_.futureValue)
      readers.startedThreads shouldBe 2
      backends.distinct.size shouldBe 2
    }
  }

  it should "run a read queued by the completion of another one on the same reader, without starting another" in {
    withReaders(simple(), maxThreads = 4) { readers =>
      implicit val ec: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.parasitic
      (1 to 50).foreach { _ =>
        val chained = readers.run(backendPid).flatMap(first => readers.run(backendPid).map(second => (first, second)))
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
        backendPid(c)
      }
      val next = Promise[Future[Int]]()
      // Runs on the reader thread as it completes the first read, before it polls for the next one: the next read is
      // submitted by another thread then, as by a caller woken by that completion
      first.onComplete { _ =>
        val submitter = new Thread(() => { next.success(readers.run(backendPid)); () })
        submitter.start()
        submitter.join()
      }(ExecutionContext.parasitic)
      release.countDown()
      next.future.futureValue.futureValue shouldBe first.futureValue
      readers.startedThreads shouldBe 1
    }
  }

  it should "fail a read whose statement fails, and keep its connection for the next one" in {
    val dataSource = new CountingDataSource(simple())
    withReaders(dataSource, maxThreads = 1) { readers =>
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

  it should "run the next read on a fresh connection after a connection failure" in {
    val dataSource = new CountingDataSource(simple())
    withReaders(dataSource, maxThreads = 1) { readers =>
      val before = readers.run(backendPid).futureValue
      executeSql(s"select pg_terminate_backend($before)")
      readers.run(backendPid).failed.futureValue shouldBe a[SQLException]
      readers.run(backendPid).futureValue should not be before
      dataSource.closed.get shouldBe 1
    }
  }

  it should "keep its connection after a read fails without touching the database" in {
    withReaders(simple(), maxThreads = 1) { readers =>
      val before = readers.run(backendPid).futureValue
      readers.run[Int](_ => throw new IllegalArgumentException("not a database error")).failed.futureValue shouldBe an[
        IllegalArgumentException
      ]
      readers.run(backendPid).futureValue shouldBe before
    }
  }

  it should "discard a connection left in a transaction" in {
    withReaders(simple(), maxThreads = 1) { readers =>
      val before = readers.run(backendPid).futureValue
      readers.run { c =>
        c.setAutoCommit(false)
        backendPid(c)
      }.futureValue shouldBe before
      readers.run(backendPid).futureValue should not be before
    }
  }

  it should "keep an idle connection alive and replace one that died" in {
    val dataSource = new CountingDataSource(simple())
    withReaders(dataSource, maxThreads = 1, "connection-keepalive-interval = 100ms") { readers =>
      val before = readers.run(backendPid).futureValue
      executeSql(s"select pg_terminate_backend($before)")
      eventually(dataSource.borrowed.get shouldBe 2)
      readers.run(backendPid).futureValue should not be before
    }
  }

  it should "fail reads once closed" in {
    val readers = new ReaderPool(simple(), pinning(), 1, "test")
    readers.run(backendPid).futureValue
    readers.close()
    readers.run(backendPid).failed.futureValue shouldBe an[IllegalStateException]
  }

  it should "complete a read before it replaces a connection pinned for too long" in {
    // Regression: the reader rotated its connection, waiting for the next borrow, before completing the read
    val dataSource = new BlockingDataSource(simple())
    withReaders(dataSource, maxThreads = 1, "max-pinned-connection-lifetime = 200ms") { readers =>
      readers.run(backendPid).futureValue
      // a read that outlives the pinned lifetime, after which the next borrow blocks (an exhausted pool, a failover)
      val read = readers.run { c =>
        val backend = sleepAndGetBackend(0.4)(c)
        dataSource.blocked.set(true)
        backend
      }
      read.futureValue(timeout(2.seconds))
      // the rotation runs after it
      eventually(dataSource.waiting.get shouldBe 1)
      dataSource.blocked.set(false)
    }
  }

  it should "stop the readers above a lowered limit and give their connections back" in {
    val dataSource = new CountingDataSource(simple())
    withReaders(dataSource, maxThreads = 4) { readers =>
      (1 to 8).map(_ => readers.run(sleepAndGetBackend(0.2))).foreach(_.futureValue)
      readers.startedThreads shouldBe 4
      readers.limitTo(1)
      eventually(readers.startedThreads shouldBe 1)
      eventually(dataSource.closed.get shouldBe 3)
      (1 to 4).map(_ => readers.run(sleepAndGetBackend(0.05))).map(_.futureValue).distinct.size shouldBe 1
      readers.startedThreads shouldBe 1
    }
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

  it should "borrow a connection for each read and give it back right after when it does not pin connections" in {
    val dataSource = new CountingDataSource(simple())
    withReaders(dataSource, maxThreads = 2, adjust = _.copy(pin = false)) { readers =>
      (1 to 3).foreach { n =>
        readers.run(backendPid).futureValue
        eventually(dataSource.closed.get shouldBe n)
      }
      // also after a read that fails without touching the database
      readers.run[Int](_ => throw new IllegalArgumentException("not a database error")).failed.futureValue
      eventually(dataSource.closed.get shouldBe 4)
      dataSource.borrowed.get shouldBe 4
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
