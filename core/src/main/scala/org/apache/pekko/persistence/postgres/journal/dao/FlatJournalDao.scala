package org.apache.pekko.persistence.postgres
package journal.dao

import org.apache.pekko.persistence.postgres.config.JournalConfig
import org.apache.pekko.persistence.postgres.tag.{CachedTagIdResolver, SimpleTagDao}
import org.apache.pekko.serialization.Serialization
import org.apache.pekko.stream.Materializer
import slick.jdbc.JdbcBackend.*

import scala.collection.immutable.*
import scala.concurrent.{ExecutionContext, Future}

class FlatJournalDao(val db: Database, val journalConfig: JournalConfig, serialization: Serialization)(implicit
    val ec: ExecutionContext,
    val mat: Materializer
) extends BaseByteArrayJournalDao {
  val queries = new JournalQueries(FlatJournalTable(journalConfig.journalTableConfiguration))
  val tagDao = new SimpleTagDao(db, journalConfig.tagsTableConfiguration)
  val eventTagConverter: CachedTagIdResolver = new CachedTagIdResolver(tagDao, journalConfig.tagsConfig)
  val serializer: ByteArrayJournalSerializer = new ByteArrayJournalSerializer(serialization, eventTagConverter)

  private val rowsInsert = new JournalRowsInsert(journalConfig.journalTableConfiguration)

  // One INSERT statement is atomic on its own, so the rows go out in auto-commit mode: one round trip instead of an
  // INSERT followed by a COMMIT. A batch too large for one statement keeps the transactional write.
  override protected def writeJournalRows(xs: Seq[JournalRow]): Future[Unit] =
    if (xs.isEmpty) Future.unit
    else if (xs.size <= JournalRowsInsert.MaxRows) db.run(rowsInsert.insert(xs)).map(_ => ())
    else super.writeJournalRows(xs)
}
