package org.apache.pekko.persistence.postgres.query.dao

import org.apache.pekko.persistence.postgres.config.ReadJournalConfig
import org.apache.pekko.persistence.postgres.db.PostgresDatabase
import org.apache.pekko.persistence.postgres.journal.dao.ByteArrayJournalSerializer
import org.apache.pekko.persistence.postgres.tag.TagIdResolver
import org.apache.pekko.serialization.Serialization
import org.apache.pekko.stream.Materializer

import scala.concurrent.ExecutionContext

class FlatReadJournalDao(
    val database: PostgresDatabase,
    val readJournalConfig: ReadJournalConfig,
    serialization: Serialization,
    val tagIdResolver: TagIdResolver
)(implicit val ec: ExecutionContext, val mat: Materializer)
    extends BaseByteArrayReadJournalDao {
  val queries = new ReadJournalQueries(readJournalConfig.journalTableConfiguration, readJournalConfig.includeDeleted)
  // Only deserializes: the tag resolver serves serialization
  val serializer: ByteArrayJournalSerializer = new ByteArrayJournalSerializer(serialization, tagIdResolver)
}
