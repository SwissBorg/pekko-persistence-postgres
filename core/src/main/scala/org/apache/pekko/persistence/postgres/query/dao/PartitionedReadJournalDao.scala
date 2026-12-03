package org.apache.pekko.persistence.postgres.query.dao

import org.apache.pekko.persistence.postgres.JournalRow
import org.apache.pekko.persistence.postgres.config.ReadJournalConfig
import org.apache.pekko.persistence.postgres.db.{Jdbc, PostgresDatabase, RowCodecs}
import org.apache.pekko.persistence.postgres.journal.dao.ByteArrayJournalSerializer
import org.apache.pekko.persistence.postgres.query.dao.BaseByteArrayReadJournalDao.WindowRead
import org.apache.pekko.persistence.postgres.tag.TagIdResolver
import org.apache.pekko.serialization.Serialization
import org.apache.pekko.stream.Materializer

import java.sql.Connection
import scala.concurrent.ExecutionContext

class PartitionedReadJournalDao(
    val database: PostgresDatabase,
    val readJournalConfig: ReadJournalConfig,
    serialization: Serialization,
    val tagIdResolver: TagIdResolver
)(implicit val ec: ExecutionContext, val mat: Materializer)
    extends BaseByteArrayReadJournalDao {

  val queries = new ReadJournalQueries(readJournalConfig.journalTableConfiguration, readJournalConfig.includeDeleted)
  private val metadataQueries: ReadJournalMetadataQueries = new ReadJournalMetadataQueries(
    readJournalConfig.journalMetadataTableConfiguration
  )

  // Only deserializes: the tag resolver serves serialization
  val serializer: ByteArrayJournalSerializer = new ByteArrayJournalSerializer(serialization, tagIdResolver)

  // The highest sequence number from the journal metadata row alone, then the journal for a persistence id without
  // one, as the partitioned journal's recoveries read it: one statement reading both would lock every partition
  override protected def readsJournalMetadataApart: Boolean = readJournalConfig.useJournalMetadata

  // This behaviour override is only applied here, because it is only useful on the PartitionedJournal strategy.
  // If journal_metadata knows the min ordering of a persistenceId, the queries of its events use it to help the query
  // planner to avoid scanning unnecessary partitions; otherwise they fall back to the standard behaviour.
  override protected[dao] def lookupMinOrdering(connection: Connection, persistenceId: String): Option[Long] =
    if (!readJournalConfig.useJournalMetadata) None
    else
      Jdbc.option(connection, metadataQueries.minAndMaxOrderingForPersistenceId)(_.setString(1, persistenceId))(
        _.getLong(1)
      )

  override protected val partitionWindows: Vector[Int] =
    if (readJournalConfig.useJournalMetadata) readJournalConfig.partitionWindows else Vector.empty

  private val messagesInWindowQuery =
    queries.messagesInWindowQuery(readJournalConfig.journalMetadataTableConfiguration)
  private val partitionSize: Long = readJournalConfig.partitionsConfig.size.toLong

  override protected def readWindow(
      connection: Connection,
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      max: Long,
      partitions: Int
  ): Option[WindowRead] = {
    val rows = Jdbc.query(connection, messagesInWindowQuery) { ps =>
      ps.setString(1, persistenceId)
      ps.setString(2, persistenceId)
      ps.setLong(3, fromSequenceNr)
      ps.setLong(4, toSequenceNr)
      ps.setLong(5, partitionSize)
      ps.setLong(6, partitions - 1L)
      ps.setLong(7, partitionSize)
      ps.setLong(8, max)
    } { rs =>
      // NULL journal columns: the journal metadata row alone, the window holding no event
      rs.getLong(1)
      val row: Option[JournalRow] = if (rs.wasNull()) None else Some(RowCodecs.readJournalRow(rs))
      (row, rs.getLong(8), rs.getLong(9))
    }
    rows.headOption.map { case (_, highestSequenceNr, minOrdering) =>
      WindowRead(rows.flatMap(_._1), highestSequenceNr, minOrdering)
    }
  }
}
