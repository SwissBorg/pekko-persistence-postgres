package org.apache.pekko.persistence.postgres.query

import org.apache.pekko.persistence.postgres.JournalRow
import org.apache.pekko.persistence.postgres.config.JournalTableConfiguration
import org.apache.pekko.persistence.postgres.db.{RowCodecs, Sql, TestDataSources}
import org.apache.pekko.persistence.postgres.db.Sql.{++, identifier as quote, qualified, sql}

/** Writes journal rows straight into the test database, with the ordering they carry: journals with gaps, or written by
  * another layout.
  */
object TestJournalRows {

  /** Inserts the rows, `batchSize` per JDBC batch, each with its own `ordering`. */
  def insertWithOrdering(
      journalTableCfg: JournalTableConfiguration,
      rows: Iterator[JournalRow],
      batchSize: Int = 10000
  ): Unit = {
    val names = journalTableCfg.columnNames
    // `ordering`, then the columns of RowCodecs.setJournalRowColumns, in its order
    val columns = List(
      names.ordering,
      names.deleted,
      names.persistenceId,
      names.sequenceNumber,
      names.message,
      names.tags,
      names.metadata
    ).map(quote)
    val insert: Sql =
      sql"insert into ${qualified(journalTableCfg.schemaName, journalTableCfg.tableName)} " ++
        sql"(${Sql.join(columns, ", ")}) values (${Sql.join(columns.map(_ => sql"?"), ", ")})"
    TestDataSources.withConnection { connection =>
      val ps = connection.prepareStatement(insert)
      try {
        rows.grouped(batchSize).foreach { batch =>
          batch.foreach { row =>
            ps.setLong(1, row.ordering)
            RowCodecs.setJournalRowColumns(ps, 2, row)
            ps.addBatch()
          }
          ps.executeBatch()
        }
      } finally ps.close()
    }
  }
}
