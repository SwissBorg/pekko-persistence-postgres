package org.apache.pekko.persistence.postgres
package journal.dao

import io.circe.Json
import org.apache.pekko.persistence.postgres.config.JournalTableConfiguration
import slick.ast.TypedType
import slick.jdbc.JdbcType

import scala.collection.immutable.*

/** Inserts journal rows with a single multi-row INSERT statement.
  *
  * A single statement is atomic on its own, so it needs no explicit transaction: run in auto-commit mode it costs one
  * round trip to the database, where `++=` inside `.transactionally` costs two (the INSERT, then the COMMIT).
  *
  * The `ordering` column is left out, for the database to fill from its sequence: this suits the plain and nested
  * partitions layouts, not the partitioned one, which assigns `ordering` itself.
  */
private[dao] final class JournalRowsInsert(journalTableCfg: JournalTableConfiguration) {
  import org.apache.pekko.persistence.postgres.db.ExtendedPostgresProfile.api.*
  import JournalRowsInsert.*

  // The types the journal table's `column[...]` definitions resolve, so that a row is encoded exactly as `++=` encodes
  // it. With a JDBC profile every column type is a JdbcType.
  private def columnType[T](implicit tt: TypedType[T]): JdbcType[T] = tt.asInstanceOf[JdbcType[T]]
  private val deletedType: JdbcType[Boolean] = columnType[Boolean]
  private val persistenceIdType: JdbcType[String] = columnType[String]
  private val sequenceNumberType: JdbcType[Long] = columnType[Long]
  private val messageType: JdbcType[Array[Byte]] = columnType[Array[Byte]]
  private val tagsType: JdbcType[List[Int]] = columnType[List[Int]]
  private val metadataType: JdbcType[Json] = columnType[Json]

  private val statementPrefix: String = {
    val names = journalTableCfg.columnNames
    val table = (journalTableCfg.schemaName.toList :+ journalTableCfg.tableName).map(quote).mkString(".")
    val columns =
      List(names.deleted, names.persistenceId, names.sequenceNumber, names.message, names.tags, names.metadata)
    s"insert into $table ${columns.map(quote).mkString("(", ",", ")")} values "
  }
  private val singleRowStatement: String = statementPrefix + RowPlaceholders

  /** The statement inserting `rows` rows. Its text depends on the number of rows. */
  private[dao] def statement(rows: Int): String =
    if (rows == 1) singleRowStatement
    else Iterator.fill(rows)(RowPlaceholders).mkString(statementPrefix, ",", "")

  /** Inserts the rows, in sequence number order, with one statement. Run it without `.transactionally`. At most
    * [[JournalRowsInsert.MaxRows]] rows.
    */
  def insert(rows: Seq[JournalRow]): DBIO[Int] =
    SimpleDBIO { ctx =>
      val sorted = rows.sortBy(_.sequenceNumber)
      val ps = ctx.connection.prepareStatement(statement(sorted.size))
      try {
        var i = 1
        sorted.foreach { row =>
          deletedType.setValue(row.deleted, ps, i)
          persistenceIdType.setValue(row.persistenceId, ps, i + 1)
          sequenceNumberType.setValue(row.sequenceNumber, ps, i + 2)
          messageType.setValue(row.message, ps, i + 3)
          tagsType.setValue(row.tags, ps, i + 4)
          metadataType.setValue(row.metadata, ps, i + 5)
          i += ColumnCount
        }
        ps.executeUpdate()
      } finally ps.close()
    }
}

private[dao] object JournalRowsInsert {

  /** Most rows inserted by one statement. Postgres accepts at most 65535 bind parameters, 6 per row here. */
  val MaxRows = 1000

  private val ColumnCount = 6
  private val RowPlaceholders = "(?,?,?,?,?,?)"

  private def quote(identifier: String): String = "\"" + identifier.replace("\"", "\"\"") + "\""
}
