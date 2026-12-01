/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.journal.dao

import org.apache.pekko.persistence.{AtomicWrite, PersistentRepr}

import scala.concurrent.Future
import scala.util.Try

trait JournalDao extends JournalDaoWithReadMessages {

  /** Deletes all persistent messages up to toSequenceNr (inclusive) for the persistenceId
    */
  def delete(persistenceId: String, toSequenceNr: Long): Future[Unit]

  /** Returns the highest sequence number for the events that are stored for that `persistenceId`. When no events are
    * found for the `persistenceId`, 0L will be the highest sequence number
    */
  def highestSequenceNr(persistenceId: String, fromSequenceNr: Long): Future[Long]

  /** @see
    *   [[org.apache.pekko.persistence.journal.AsyncWriteJournal.asyncWriteMessages(messages)]]
    */
  def asyncWriteMessages(messages: Seq[AtomicWrite]): Future[Seq[Try[Unit]]]
}

/** A [[JournalDao]] that replays the events of a persistence id itself, without Pekko Streams. The journal recovers a
  * persistent actor through [[replayMessages]] when its DAO implements this trait, through
  * [[JournalDaoWithReadMessages.messagesWithBatch]] otherwise.
  */
trait JournalDaoWithReplay extends JournalDao {

  /** The highest sequence number of the persistence id, as [[highestSequenceNr]], read by a recovery before it replays
    * the events from `fromSequenceNr + 1` with [[replayMessages]]. An implementation may read the first of those events
    * in the same round trip, for the replay to start from: the default reads the highest sequence number alone.
    *
    * @param maxPrefetch
    *   the most events the replay can use (`Long.MaxValue` when unknown): 0 when the recovery replays nothing
    */
  def highestSequenceNrBeforeReplay(
      persistenceId: String,
      fromSequenceNr: Long,
      maxPrefetch: Long = Long.MaxValue
  ): Future[Long] =
    highestSequenceNr(persistenceId, fromSequenceNr)

  /** Calls `recoveryCallback` with each event of the persistence id that is not deleted, with a sequence number from
    * `fromSequenceNr` to `toSequenceNr` (both included), in sequence number order, at most `max` of them, one after the
    * other (never concurrently), on a thread of the DAO's choosing. The future completes after the last call, or fails
    * with the first error (reading, deserializing, or thrown by the callback), after which the callback is not called
    * any more.
    */
  def replayMessages(persistenceId: String, fromSequenceNr: Long, toSequenceNr: Long, max: Long)(
      recoveryCallback: PersistentRepr => Unit
  ): Future[Unit]
}
