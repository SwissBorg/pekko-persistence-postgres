/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres
package query.dao

import org.apache.pekko.NotUsed
import org.apache.pekko.persistence.PersistentRepr
import org.apache.pekko.persistence.postgres.journal.dao.JournalDaoWithReadMessages
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{Sink, Source}

import scala.collection.immutable.Seq
import scala.concurrent.Future
import scala.util.Try

trait ReadJournalDao extends JournalDaoWithReadMessages {

  /** Returns distinct stream of persistenceIds
    */
  def allPersistenceIdsSource(max: Long): Source[String, NotUsed]

  /** Returns a Source of deserialized data for certain tag from an offset. The result is sorted by the global ordering
    * of the events. Each element with be a try with a PersistentRepr, set of tags, and a Long representing the global
    * ordering of events
    */
  def eventsByTag(tag: String, offset: Long, maxOffset: Long, max: Long): Source[Try[(PersistentRepr, Long)], NotUsed]

  /** The elements of [[eventsByTag]] in one collection: what the read journal's tag queries run on each poll. The
    * default runs the Source; the plugin's DAOs read them without materializing a stream.
    */
  def eventsByTagBatch(tag: String, offset: Long, maxOffset: Long, max: Long)(implicit
      mat: Materializer
  ): Future[Seq[Try[(PersistentRepr, Long)]]] =
    eventsByTag(tag, offset, maxOffset, max).runWith(Sink.seq)

  /** @param offset
    *   Minimum value to retrieve
    * @param limit
    *   Maximum number of values to retrieve
    * @return
    *   A Source of journal event sequence numbers (corresponding to the Ordering column)
    */
  def journalSequence(offset: Long, limit: Long): Source[Long, NotUsed]

  /** The elements of [[journalSequence]] in one collection: what the
    * [[org.apache.pekko.persistence.postgres.query.JournalSequenceActor JournalSequenceActor]] runs. The default runs
    * the Source; the plugin's DAOs read them without materializing a stream.
    */
  def journalSequenceBatch(offset: Long, limit: Long)(implicit mat: Materializer): Future[Seq[Long]] =
    journalSequence(offset, limit).runWith(Sink.seq)

  /** @return
    *   The value of the maximum (ordering) id in the journal
    */
  def maxJournalSequence(): Future[Long]

  /** The highest sequence number of a persistence id, as the journal knows it when a persistent actor recovers: from
    * the journal metadata table first with `use-journal-metadata`, and including deleted events. `None` for a
    * persistence id without events. What `currentLastSequenceNumberByPersistenceId` returns.
    *
    * The default fails with an `UnsupportedOperationException`: a custom DAO implements it to serve that query.
    */
  def lastSequenceNumber(persistenceId: String): Future[Option[Long]] =
    Future.failed(
      new UnsupportedOperationException(s"${getClass.getName} does not implement ReadJournalDao.lastSequenceNumber")
    )
}
