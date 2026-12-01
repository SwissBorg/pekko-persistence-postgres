package org.apache.pekko.persistence.postgres
package journal.dao

import org.apache.pekko.persistence.postgres.config.JournalConfig
import org.apache.pekko.persistence.postgres.db.PostgresDatabase
import org.apache.pekko.persistence.postgres.tag.{CachedTagIdResolver, SimpleTagDao, TagDao}
import org.apache.pekko.serialization.Serialization
import org.apache.pekko.stream.Materializer

import scala.collection.immutable.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/** The journal DAO of the plain layout.
  *
  * Writes go through the database's writer lanes: the rows of a persistence id are queued on its lane, which inserts
  * them with whatever is queued behind them, in one multi-row INSERT in auto-commit mode. Reads, deletes and updates
  * run on the database's reader threads.
  */
class FlatJournalDao(val database: PostgresDatabase, val journalConfig: JournalConfig, serialization: Serialization)(
    implicit
    val ec: ExecutionContext,
    val mat: Materializer
) extends BaseByteArrayJournalDao {

  val tagDao: TagDao = new SimpleTagDao(database, journalConfig.tagsTableConfiguration)
  val eventTagConverter: CachedTagIdResolver = new CachedTagIdResolver(tagDao, journalConfig.tagsConfig)
  val serializer: ByteArrayJournalSerializer = new ByteArrayJournalSerializer(serialization, eventTagConverter)

  /** Inserts the rows of a batch. */
  protected lazy val rowsInsert: JournalRowsInsert = new JournalRowsInsert(journalConfig.journalTableConfiguration)

  /** Writes the batches of this journal on its lanes. */
  protected def rowsWriter: JournalRowsWriter = flatRowsWriter
  private lazy val flatRowsWriter = new JournalRowsWriter(rowsInsert, journalConfig.daoConfig.batchSize)

  // The lanes start now, and borrow their connections, rather than on the first write
  database.writerLanes

  override protected def writeJournalRows(rows: Seq[JournalRow], result: Seq[Try[Unit]]): Future[Seq[Try[Unit]]] = {
    val persistenceId = rows.head.persistenceId
    if (rows.forall(_.persistenceId == persistenceId)) submit(persistenceId, rows, result)
    else {
      // Pekko never asks for this (a write comes from one persistent actor), but the writes of each persistence id
      // must stay on its own lane to stay in order
      val byPersistenceId = rows.groupBy(_.persistenceId)
      val written = rows.map(_.persistenceId).distinct.map(pid => submit(pid, byPersistenceId(pid), Nil))
      Future.sequence(written).map(_ => result)(ExecutionContext.parasitic)
    }
  }

  private def submit(persistenceId: String, rows: Seq[JournalRow], result: Seq[Try[Unit]]): Future[Seq[Try[Unit]]] = {
    val lanes = database.writerLanes
    val bufferSize = journalConfig.daoConfig.bufferSize
    if (lanes.queued(persistenceId) >= bufferSize)
      Future.failed(
        new Exception(
          s"Failed to enqueue journal row batch write, the queue buffer was full ($bufferSize elements) please check the postgres-journal.bufferSize setting"
        )
      )
    else {
      val job = new JournalWriteJob(rows, result, rowsWriter)
      lanes.submit(persistenceId, job)
      job.future
    }
  }
}
