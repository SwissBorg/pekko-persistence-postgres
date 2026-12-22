package org.apache.pekko.persistence.postgres.query.dao

import org.apache.pekko.persistence.postgres.JournalRow
import org.apache.pekko.persistence.postgres.config.ReadJournalConfig
import org.apache.pekko.persistence.postgres.db.{Jdbc, PostgresDatabase}
import org.apache.pekko.persistence.postgres.journal.dao.ByteArrayJournalSerializer
import org.apache.pekko.persistence.postgres.journal.dao.JournalStatements.JournalMetadata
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

  private val partitionSize: Long = readJournalConfig.partitionsConfig.size.toLong

  override protected val partitionWindows: Vector[Int] =
    if (readJournalConfig.useJournalMetadata && partitionSize > 0L) readJournalConfig.partitionWindows
    else Vector.empty

  // The window's bounds as parameters (see ReadJournalQueries.messagesInWindowQuery): from the start of the partition
  // of the persistence id's last event, `partitions` - 1 partitions back, not below its first event, up to its last
  override protected[dao] def readWindow(
      connection: Connection,
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      max: Long,
      metadata: JournalMetadata,
      partitions: Int
  ): Vector[JournalRow] = {
    val lowest =
      math.max(metadata.minOrdering, (metadata.maxOrdering / partitionSize - (partitions - 1)) * partitionSize)
    var next = fromSequenceNr
    customPlannedQueryWhile(connection, queries.messagesInWindowQuery) { ps =>
      ps.setString(1, persistenceId)
      ps.setLong(2, fromSequenceNr)
      ps.setLong(3, toSequenceNr)
      ps.setLong(4, lowest)
      ps.setLong(5, metadata.maxOrdering)
      ps.setLong(6, max)
    } { event =>
      val follows = event.sequenceNumber == next
      next += 1
      follows
    }
  }
}
