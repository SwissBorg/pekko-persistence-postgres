package org.apache.pekko.persistence.postgres.query.dao

import org.apache.pekko.persistence.postgres.config.JournalMetadataTableConfiguration

/** The read journal's queries on the journal metadata table (see [[ReadJournalQueries]] for how they run). */
class ReadJournalMetadataQueries(journalMetadataTableCfg: JournalMetadataTableConfiguration) {
  import ReadJournalQueries.{qualifiedName, quote}

  private val names = journalMetadataTableCfg.columnNames
  private val table = qualifiedName(journalMetadataTableCfg.schemaName, journalMetadataTableCfg.tableName)

  /** `persistence_id`: the lowest and highest ordering of the events of a persistence id, if the table knows them. */
  val minAndMaxOrderingForPersistenceId: String =
    s"select ${quote(names.minOrdering)}, ${quote(names.maxOrdering)} from $table " +
      s"where ${quote(names.persistenceId)} = ? limit 1"
}
