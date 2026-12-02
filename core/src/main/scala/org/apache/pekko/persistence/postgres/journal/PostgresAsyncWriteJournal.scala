/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.journal

import com.typesafe.config.Config
import org.apache.pekko.Done
import org.apache.pekko.actor.{ActorSystem, ExtendedActorSystem}
import org.apache.pekko.pattern.pipe
import org.apache.pekko.persistence.{AtomicWrite, PersistentRepr}
import org.apache.pekko.persistence.JournalProtocol.ReplayMessages
import org.apache.pekko.persistence.journal.AsyncWriteJournal
import org.apache.pekko.persistence.postgres.config.JournalConfig
import org.apache.pekko.persistence.postgres.db.{DatabaseExtension, PostgresDatabase}
import org.apache.pekko.persistence.postgres.journal.PostgresAsyncWriteJournal.{InPlaceUpdateEvent, WriteFinished}
import org.apache.pekko.persistence.postgres.journal.dao.{JournalDao, JournalDaoWithReplay, JournalDaoWithUpdates}
import org.apache.pekko.persistence.postgres.util.ConfigOps.*
import org.apache.pekko.persistence.postgres.util.PluginClasses
import org.apache.pekko.serialization.{Serialization, SerializationExtension}
import org.apache.pekko.stream.{Materializer, SystemMaterializer}

import java.util.{HashMap as JHMap, Map as JMap}
import scala.collection.immutable.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

object PostgresAsyncWriteJournal {
  private case class WriteFinished(pid: String, f: Future[_])

  /** Extra Plugin API: May be used to issue in-place updates for events. To be used only for data migrations such as
    * "encrypt all events" and similar operations.
    *
    * The write payload may be wrapped in a [[org.apache.pekko.persistence.journal.Tagged]], in which case the new tags
    * will be skipped and the old tags remain unchanged.
    */
  final case class InPlaceUpdateEvent(persistenceId: String, seqNr: Long, write: AnyRef)

  /** The most events of a replay worth reading with the highest sequence number of `persistenceId` from
    * `fromSequenceNr`: as many as `replay` (the ReplayMessages being handled, if any) can deliver from
    * `fromSequenceNr + 1`, 0 when it delivers none (`Recovery.none`: a replay up to sequence number 0), and
    * `Long.MaxValue` when unknown.
    */
  private[journal] def maxPrefetch(replay: ReplayMessages, persistenceId: String, fromSequenceNr: Long): Long =
    if ((replay eq null) || replay.persistenceId != persistenceId) Long.MaxValue
    else {
      val from = math.max(1L, fromSequenceNr + 1)
      if (replay.max <= 0L || replay.toSequenceNr < from) 0L
      else math.min(replay.max, replay.toSequenceNr - from + 1)
    }
}

class PostgresAsyncWriteJournal(config: Config) extends AsyncWriteJournal {

  implicit val ec: ExecutionContext = context.dispatcher
  implicit val system: ActorSystem = context.system
  implicit val mat: Materializer = SystemMaterializer(system).materializer
  val journalConfig = new JournalConfig(config)

  /** The journal's database: its pool, writer lanes and readers. */
  val database: PostgresDatabase = DatabaseExtension(system).database(config)

  val journalDao: JournalDao = {
    val fqcn = journalConfig.pluginConfig.dao
    val args = Seq(
      (classOf[PostgresDatabase], database),
      (classOf[JournalConfig], journalConfig),
      (classOf[Serialization], SerializationExtension(system)),
      (classOf[ExecutionContext], ec),
      (classOf[Materializer], mat)
    )
    PluginClasses.create[JournalDao](system.asInstanceOf[ExtendedActorSystem], fqcn, args, "postgres-journal.dao")
  }
  // only accessed if we need to perform Updates -- which is very rarely
  def journalDaoWithUpdates: JournalDaoWithUpdates =
    journalDao match {
      case upgraded: JournalDaoWithUpdates => upgraded
      case _                               =>
        throw new IllegalStateException(
          s"The ${journalDao.getClass} does NOT implement [JournalDaoWithUpdates], " +
            s"which is required to perform updates of events! Please configure a valid update capable DAO (e.g. the default [FlatJournalDao]."
        )
    }

  /** Whether a recovery reads the first batch of its replay with the highest sequence number (`replay-prefetch`, off by
    * default).
    */
  private val replayPrefetch: Boolean = config.asBoolean("replay-prefetch", default = false)

  // readHighestSequence must be performed after pending write for a persistenceId
  // when the persistent actor is restarted.
  private val writeInProgress: JMap[String, Future[_]] = new JHMap

  override def asyncWriteMessages(messages: Seq[AtomicWrite]): Future[Seq[Try[Unit]]] = {

    // add timestamp to all payloads in all AtomicWrite messages
    val timedMessages =
      messages.map { atomWrt =>
        // since they are all persisted atomically,
        // all PersistentRepr on the same atomic batch gets the same timestamp
        val now = System.currentTimeMillis()
        atomWrt.copy(payload = atomWrt.payload.map(pr => pr.withTimestamp(now)))
      }

    val future = journalDao.asyncWriteMessages(timedMessages)
    val persistenceId = timedMessages.head.persistenceId
    writeInProgress.put(persistenceId, future)
    val journal = self
    // Sending a message is cheap: done on the thread completing the write rather than through the dispatcher
    future.onComplete(_ => journal ! WriteFinished(persistenceId, future))(ExecutionContext.parasitic)
    future
  }

  override def asyncDeleteMessagesTo(persistenceId: String, toSequenceNr: Long): Future[Unit] =
    journalDao.delete(persistenceId, toSequenceNr)

  // The ReplayMessages Pekko is handling, while it handles it: it reads the highest sequence number before replaying,
  // on this thread, and the bounds of the replay tell how many events of it are worth reading ahead
  private var replayRequest: ReplayMessages = _

  override protected[pekko] def aroundReceive(receive: Receive, msg: Any): Unit = msg match {
    case replay: ReplayMessages =>
      replayRequest = replay
      try super.aroundReceive(receive, msg)
      finally replayRequest = null
    case _ => super.aroundReceive(receive, msg)
  }

  override def asyncReadHighestSequenceNr(persistenceId: String, fromSequenceNr: Long): Future[Long] = {
    // Pekko reads the highest sequence number when it starts a recovery, before it replays the events from
    // fromSequenceNr + 1: a DAO that replays itself may read the first of them in the same round trip
    val maxPrefetch = PostgresAsyncWriteJournal.maxPrefetch(replayRequest, persistenceId, fromSequenceNr)
    def fetchHighestSeqNr() = journalDao match {
      case dao: JournalDaoWithReplay if replayPrefetch =>
        dao.highestSequenceNrBeforeReplay(persistenceId, fromSequenceNr, maxPrefetch)
      case _ => journalDao.highestSequenceNr(persistenceId, fromSequenceNr)
    }
    writeInProgress.get(persistenceId) match {
      case null => fetchHighestSeqNr()
      case f    =>
        // we must fetch the highest sequence number after the previous write has completed
        // If the previous write failed then we can ignore this
        // (queueing the read is cheap: done on the thread completing the write)
        f.transformWith(_ => fetchHighestSeqNr())(ExecutionContext.parasitic)
    }
  }

  private def asyncUpdateEvent(persistenceId: String, sequenceNr: Long, message: AnyRef): Future[Done] = {
    journalDaoWithUpdates.update(persistenceId, sequenceNr, message)
  }

  override def asyncReplayMessages(persistenceId: String, fromSequenceNr: Long, toSequenceNr: Long, max: Long)(
      recoveryCallback: PersistentRepr => Unit
  ): Future[Unit] =
    journalDao match {
      case dao: JournalDaoWithReplay =>
        // The DAO calls back as it reads the events (on its reader threads, or here for a batch read with the highest
        // sequence number): no stream to materialize
        dao.replayMessages(persistenceId, fromSequenceNr, toSequenceNr, max)(recoveryCallback)
      case _ =>
        journalDao
          .messagesWithBatch(persistenceId, fromSequenceNr, toSequenceNr, journalConfig.daoConfig.replayBatchSize, None)
          .take(max)
          .mapAsync(1)(reprAndOrdNr => Future.fromTry(reprAndOrdNr))
          .runForeach { case (repr, _) =>
            recoveryCallback(repr)
          }
          .map(_ => ())
    }

  override def postStop(): Unit = {
    if (database.allowShutdown) {
      // Since a (new) database is created when this actor (re)starts, we must close it when the actor stops. That
      // stops its lanes and readers.
      database.close()
    }
    super.postStop()
  }

  override def receivePluginInternal: Receive = {
    case WriteFinished(persistenceId, future) =>
      writeInProgress.remove(persistenceId, future)
    case InPlaceUpdateEvent(pid, seq, write) =>
      asyncUpdateEvent(pid, seq, write).pipeTo(sender())
  }
}
