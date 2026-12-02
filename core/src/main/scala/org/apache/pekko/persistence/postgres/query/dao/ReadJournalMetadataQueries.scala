package org.apache.pekko.persistence.postgres.query.dao

import org.apache.pekko.persistence.postgres.config.JournalMetadataTableConfiguration
import org.apache.pekko.persistence.postgres.db.Sql
import org.apache.pekko.persistence.postgres.db.Sql.{++, identifier => quote, qualified, sql}

/** The read journal's queries on the journal metadata table (see [[ReadJournalQueries]] for how they run). */
class ReadJournalMetadataQueries(journalMetadataTableCfg: JournalMetadataTableConfiguration) {
  private val names = journalMetadataTableCfg.columnNames
  private val table = qualified(journalMetadataTableCfg.schemaName, journalMetadataTableCfg.tableName)

  /** `persistence_id`: the lowest and highest ordering of the events of a persistence id, if the table knows them. */
  val minAndMaxOrderingForPersistenceId: Sql =
    sql"select ${quote(names.minOrdering)}, ${quote(names.maxOrdering)} from $table " ++
      sql"where ${quote(names.persistenceId)} = ? limit 1"
}
