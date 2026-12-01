package org.apache.pekko.persistence.postgres
package journal.dao

import com.typesafe.config.ConfigValueFactory
import org.apache.pekko.persistence.{AtomicWrite, PersistentRepr}
import org.apache.pekko.persistence.postgres.db.{DatabaseExtension, PostgresDatabase, TestDataSources}
import org.apache.pekko.persistence.postgres.util.Schema.Plain
import org.apache.pekko.stream.scaladsl.Sink

import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.immutable.Seq
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class JournalReadPathTest
    extends SharedActorSystemTestSpec(
      "plain-application.conf",
      Map("postgres-journal.replayBatchSize" -> ConfigValueFactory.fromAnyRef(3))
    ) {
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

  // Events 1 to n of a new persistence id
  private def writeEvents(n: Int): String = {
    val pid = s"read-${UUID.randomUUID()}"
    val writes = (1 to n).map(seqNr => AtomicWrite(PersistentRepr(s"e$seqNr", seqNr.toLong, pid)))
    dao.asyncWriteMessages(writes).futureValue shouldBe Nil
    pid
  }

  private def replay(pid: String, from: Long, to: Long, max: Long): List[Long] = {
    val replayed = new ConcurrentLinkedQueue[PersistentRepr]()
    dao.replayMessages(pid, from, to, max)(replayed.add(_): Unit).futureValue
    val events = replayed.asScala.toList
    events.foreach(repr => repr.payload shouldBe s"e${repr.sequenceNr}")
    events.map(_.sequenceNr)
  }

  "Replaying events" should "deliver them in order over several batches" in {
    val pid = writeEvents(10)
    replay(pid, 1, Long.MaxValue, Long.MaxValue) shouldBe (1L to 10L).toList
    replay(pid, 0, Long.MaxValue, Long.MaxValue) shouldBe (1L to 10L).toList
    // a batch that ends on the last event, then an empty one
    replay(pid, 2, Long.MaxValue, Long.MaxValue) shouldBe (2L to 10L).toList
  }

  it should "stop at the highest sequence number and at the maximum number of events asked for" in {
    val pid = writeEvents(10)
    replay(pid, 2, 7, Long.MaxValue) shouldBe (2L to 7L).toList
    replay(pid, 2, 6, Long.MaxValue) shouldBe (2L to 6L).toList
    replay(pid, 1, Long.MaxValue, 4) shouldBe (1L to 4L).toList
    replay(pid, 1, Long.MaxValue, 6) shouldBe (1L to 6L).toList
    replay(pid, 4, 9, 2) shouldBe List(4L, 5L)
    replay(pid, 1, Long.MaxValue, 0) shouldBe Nil
    replay(pid, 8, 7, Long.MaxValue) shouldBe Nil
    replay(pid, 11, Long.MaxValue, Long.MaxValue) shouldBe Nil
    replay("no-such-pid", 1, Long.MaxValue, Long.MaxValue) shouldBe Nil
  }

  it should "skip the deleted events, and count only the others towards the maximum" in {
    val pid = writeEvents(10)
    dao.delete(pid, 4).futureValue
    replay(pid, 1, Long.MaxValue, Long.MaxValue) shouldBe (5L to 10L).toList
    replay(pid, 1, Long.MaxValue, 4) shouldBe (5L to 8L).toList
  }

  it should "fail with the first error of the callback, and not call it again" in {
    val pid = writeEvents(10)
    val calls = new ConcurrentLinkedQueue[Long]()
    val failure = new IllegalStateException("boom")
    val replayed = dao.replayMessages(pid, 1, Long.MaxValue, Long.MaxValue) { repr =>
      calls.add(repr.sequenceNr)
      if (repr.sequenceNr == 5L) throw failure
    }
    replayed.failed.futureValue shouldBe failure
    calls.asScala.toList shouldBe (1L to 5L).toList
    // the reader that ran it is still usable
    replay(pid, 1, 2, Long.MaxValue) shouldBe List(1L, 2L)
  }

  it should "fail with the first event that cannot be deserialized" in {
    val pid = writeEvents(5)
    TestDataSources.executeSql(
      s"update journal set metadata = '{\"sid\": 999999, \"wid\": \"w\", \"t\": 0}' where persistence_id = '$pid' and sequence_number = 4"
    )
    val calls = new ConcurrentLinkedQueue[Long]()
    dao
      .replayMessages(pid, 1, Long.MaxValue, Long.MaxValue)(repr => calls.add(repr.sequenceNr): Unit)
      .failed
      .futureValue
    calls.asScala.toList shouldBe List(1L, 2L, 3L)
  }

  // A recovery: the highest sequence number, read with the first batch, then the replay
  private def recover(pid: String, from: Long, to: Long, max: Long): (Long, List[Long]) = {
    val highest = dao.highestSequenceNrBeforeReplay(pid, math.max(0L, from - 1)).futureValue
    (highest, replay(pid, from, to, max))
  }

  "A recovery" should "replay from the first batch read with the highest sequence number, then the next batches" in {
    val pid = writeEvents(10)
    recover(pid, 1, Long.MaxValue, Long.MaxValue) shouldBe ((10L, (1L to 10L).toList))
    recover(pid, 0, Long.MaxValue, Long.MaxValue) shouldBe ((10L, (1L to 10L).toList))
    recover(pid, 3, Long.MaxValue, Long.MaxValue) shouldBe ((10L, (3L to 10L).toList))
    recover(pid, 9, Long.MaxValue, Long.MaxValue) shouldBe ((10L, List(9L, 10L)))
    recover(pid, 1, 2, Long.MaxValue) shouldBe ((10L, List(1L, 2L)))
    recover(pid, 1, 3, Long.MaxValue) shouldBe ((10L, List(1L, 2L, 3L)))
    recover(pid, 1, 5, Long.MaxValue) shouldBe ((10L, (1L to 5L).toList))
    recover(pid, 1, Long.MaxValue, 2) shouldBe ((10L, List(1L, 2L)))
    recover(pid, 1, Long.MaxValue, 5) shouldBe ((10L, (1L to 5L).toList))
    recover(pid, 11, Long.MaxValue, Long.MaxValue) shouldBe ((10L, Nil))
    recover("no-such-pid", 1, Long.MaxValue, Long.MaxValue) shouldBe ((0L, Nil))
  }

  it should "not replay from a batch read before later writes" in {
    val pid = writeEvents(2)
    // a recovery that replays nothing (Recovery.none): the batch read with the highest sequence number stays unused
    dao.highestSequenceNrBeforeReplay(pid, 0).futureValue shouldBe 2L
    val more = (3 to 5).map(seqNr => AtomicWrite(PersistentRepr(s"e$seqNr", seqNr.toLong, pid)))
    dao.asyncWriteMessages(more).futureValue shouldBe Nil
    recover(pid, 1, Long.MaxValue, Long.MaxValue) shouldBe ((5L, (1L to 5L).toList))
    // nor from one read for a replay from another sequence number
    dao.highestSequenceNrBeforeReplay(pid, 0).futureValue shouldBe 5L
    replay(pid, 2, Long.MaxValue, Long.MaxValue) shouldBe (2L to 5L).toList
    // nor from one read before a deletion
    dao.highestSequenceNrBeforeReplay(pid, 0).futureValue shouldBe 5L
    dao.delete(pid, 2).futureValue
    recover(pid, 1, Long.MaxValue, Long.MaxValue) shouldBe ((5L, (3L to 5L).toList))
  }

  it should "fail with the first error of the callback in the first batch, and not call it again" in {
    val pid = writeEvents(10)
    dao.highestSequenceNrBeforeReplay(pid, 0).futureValue shouldBe 10L
    val calls = new ConcurrentLinkedQueue[Long]()
    val failure = new IllegalStateException("boom")
    val replayed = dao.replayMessages(pid, 1, Long.MaxValue, Long.MaxValue) { repr =>
      calls.add(repr.sequenceNr)
      if (repr.sequenceNr == 2L) throw failure
    }
    replayed.failed.futureValue shouldBe failure
    calls.asScala.toList shouldBe List(1L, 2L)
  }

  it should "serve many recoveries at once" in {
    val pids = (1 to 100).map(_ => writeEvents(4)).toVector
    (1 to 5).foreach { _ =>
      val recovered = pids.map { pid =>
        dao
          .highestSequenceNrBeforeReplay(pid, 0)
          .flatMap { highest =>
            val replayed = new ConcurrentLinkedQueue[Long]()
            dao.replayMessages(pid, 1, highest, Long.MaxValue)(repr => replayed.add(repr.sequenceNr): Unit).map { _ =>
              (highest, replayed.asScala.toList)
            }
          }
      }
      scala.concurrent.Future.sequence(recovered).futureValue.foreach(_ shouldBe ((4L, List(1L, 2L, 3L, 4L))))
    }
  }

  "The messages of a persistence id" should "be read page by page, in order" in {
    val pid = writeEvents(10)
    def messages(from: Long, to: Long, max: Long): List[Long] =
      dao.messages(pid, from, to, max).runWith(Sink.seq).futureValue.map(_.get._1.sequenceNr).toList
    messages(1, Long.MaxValue, Long.MaxValue) shouldBe (1L to 10L).toList
    messages(3, 8, Long.MaxValue) shouldBe (3L to 8L).toList
    messages(1, Long.MaxValue, 7) shouldBe (1L to 7L).toList
    messages(1, Long.MaxValue, 6) shouldBe (1L to 6L).toList
    messages(11, Long.MaxValue, Long.MaxValue) shouldBe Nil
    dao.messagesWithBatch(pid, 2, 9, 4, None).runWith(Sink.seq).futureValue.map(_.get._1.sequenceNr) shouldBe
      (2L to 9L).toList
  }

  "The highest sequence number" should "be 0 without events, the highest sequence number written otherwise" in {
    dao.highestSequenceNr("no-such-pid", 0).futureValue shouldBe 0L
    val pid = writeEvents(7)
    dao.highestSequenceNr(pid, 0).futureValue shouldBe 7L
    // hard to tell apart from the logical deletion here: the highest event stays either way
    dao.delete(pid, 7).futureValue
    dao.highestSequenceNr(pid, 0).futureValue shouldBe 7L
  }

  "An in-place update" should "replace the payload of an event and keep its tags" in {
    val pid = writeEvents(3)
    TestDataSources.executeSql(
      s"update journal set tags = '{7,8}' where persistence_id = '$pid' and sequence_number = 2"
    )
    dao.update(pid, 2, "updated").futureValue
    val replayed = new ConcurrentLinkedQueue[PersistentRepr]()
    dao.replayMessages(pid, 1, Long.MaxValue, Long.MaxValue)(replayed.add(_): Unit).futureValue
    replayed.asScala.toList.map(_.payload) shouldBe List("e1", "updated", "e3")
    TestDataSources.queryLongs(
      s"select unnest(tags) from journal where persistence_id = '$pid' and sequence_number = 2"
    ) shouldBe List(7L, 8L)
  }

  "A recovery that replays nothing" should "read the highest sequence number alone" in {
    // Regression: Recovery.none read a whole replay batch, payloads included, with the highest sequence number
    val pid = writeEvents(5)
    val kept = dao.prefetchedBatches
    dao.highestSequenceNrBeforeReplay(pid, 0, maxPrefetch = 0).futureValue shouldBe 5L
    dao.prefetchedBatches shouldBe kept
    // a recovery bounded below the batch size reads no more than it replays
    dao.highestSequenceNrBeforeReplay(pid, 0, maxPrefetch = 2).futureValue shouldBe 5L
    dao.prefetchedBatches shouldBe kept + 1
    replay(pid, 1, 2, Long.MaxValue) shouldBe List(1L, 2L)
    dao.prefetchedBatches shouldBe kept
    // and the batch, even shorter than the replay asks, is followed by the rest
    dao.highestSequenceNrBeforeReplay(pid, 0, maxPrefetch = 2).futureValue shouldBe 5L
    replay(pid, 1, Long.MaxValue, Long.MaxValue) shouldBe (1L to 5L).toList
  }

  "The journal" should "tell the DAO how many events of the replay to read with the highest sequence number" in {
    import org.apache.pekko.persistence.JournalProtocol.ReplayMessages
    import org.apache.pekko.persistence.postgres.journal.PostgresAsyncWriteJournal.maxPrefetch
    def request(from: Long, to: Long, max: Long) = ReplayMessages(from, to, max, "pid", null)
    // Recovery.none: a replay up to 0
    maxPrefetch(request(1, 0, Long.MaxValue), "pid", 0) shouldBe 0L
    maxPrefetch(request(1, Long.MaxValue, 0), "pid", 0) shouldBe 0L
    maxPrefetch(request(1, Long.MaxValue, Long.MaxValue), "pid", 0) shouldBe Long.MaxValue
    maxPrefetch(request(1, 10, Long.MaxValue), "pid", 0) shouldBe 10L
    maxPrefetch(request(6, 10, Long.MaxValue), "pid", 5) shouldBe 5L
    maxPrefetch(request(6, 10, 3), "pid", 5) shouldBe 3L
    maxPrefetch(request(11, 10, Long.MaxValue), "pid", 10) shouldBe 0L
    // no request, or another persistence id's: unknown
    maxPrefetch(null, "pid", 0) shouldBe Long.MaxValue
    maxPrefetch(request(1, 0, Long.MaxValue), "other", 0) shouldBe Long.MaxValue
  }

  "A replay" should "fail rather than never complete when the database closes between two batches" in {
    // Regression: the next batch was queued from the completion of the previous one, where the exception thrown by a
    // closed database was swallowed, and the replay never completed
    val ownDatabase = DatabaseExtension(system).database(cfg)
    val ownDao = new FlatJournalDao(ownDatabase, journalConfig, serialization)
    val pid = writeEvents(10)
    val closing = new java.util.concurrent.CountDownLatch(1)
    val replayed = ownDao.replayMessages(pid, 1, Long.MaxValue, Long.MaxValue) { repr =>
      // the last event of the first batch (replayBatchSize = 3): the database closes before the next one is queued
      if (repr.sequenceNr == 3L) {
        closing.countDown()
        val deadline = System.nanoTime() + 5.seconds.toNanos
        while (!ownDatabase.isClosed && System.nanoTime() < deadline) Thread.sleep(5)
      }
    }
    closing.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
    val closed = scala.concurrent.Future(ownDatabase.close())(scala.concurrent.ExecutionContext.global)
    replayed.failed.futureValue shouldBe an[IllegalStateException]
    closed.futureValue
  }
}
