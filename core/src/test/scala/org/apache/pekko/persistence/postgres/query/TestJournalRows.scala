package org.apache.pekko.persistence.postgres.query

import org.apache.pekko.persistence.postgres.JournalRow
import org.apache.pekko.persistence.postgres.config.JournalTableConfiguration
import org.apache.pekko.persistence.postgres.db.{RowCodecs, TestDataSources}
import org.apache.pekko.persistence.postgres.query.dao.ReadJournalQueries.{qualifiedName, quote}

/** Writes journal rows straight into the test database, with the ordering they carry: journals with gaps, or written
  * by another layout.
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
    val sql =
      s"insert into ${qualifiedName(journalTableCfg.schemaName, journalTableCfg.tableName)} " +
        s"${columns.mkString("(", ", ", ")")} values ${columns.map(_ => "?").mkString("(", ", ", ")")}"
    TestDataSources.withConnection { connection =>
      val ps = connection.prepareStatement(sql)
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
