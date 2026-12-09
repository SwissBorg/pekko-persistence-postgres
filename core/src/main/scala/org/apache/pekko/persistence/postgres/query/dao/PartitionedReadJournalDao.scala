package org.apache.pekko.persistence.postgres.query.dao

import org.apache.pekko.persistence.postgres.config.ReadJournalConfig
import org.apache.pekko.persistence.postgres.db.{Jdbc, PostgresDatabase}
import org.apache.pekko.persistence.postgres.journal.dao.ByteArrayJournalSerializer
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
}
