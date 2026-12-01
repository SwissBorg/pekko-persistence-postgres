package org.apache.pekko.persistence.postgres
package journal.dao

import org.apache.pekko.persistence.postgres.config.JournalTableConfiguration
import org.apache.pekko.persistence.postgres.db.{Jdbc, RowCodecs}

import java.sql.Connection
import scala.util.control.NonFatal

/** Inserts journal rows with a single multi-row INSERT statement.
  *
  * A single statement is atomic on its own, so it needs no explicit transaction: run in auto-commit mode it costs one
  * round trip to the database, where an INSERT inside a transaction costs two (the INSERT, then the COMMIT). Rows that
  * do not fit in one statement (more than [[JournalRowsInsert.MaxRows]]) are inserted by several statements in one
  * transaction.
  *
  * Without `orderingSequence`, the `ordering` column is left out, for the database to fill from its default (the
  * column's sequence): this suits the plain and nested partitions layouts. With it (the partitioned layout, whose
  * `ordering` column has no default), each row takes `nextval` of that sequence inside the INSERT, which returns the
  * values: one round trip where 0.9.x took three (the `nextval` batch, the INSERT, the COMMIT). The
  * rows are inserted in the order given, so `ordering` grows with the sequence number of a persistence id.
  *
  * @param orderingSequence
  *   the sequence `ordering` is taken from, as `nextval` names it, when the INSERT must take it itself
  */
private[dao] final class JournalRowsInsert(
    journalTableCfg: JournalTableConfiguration,
    orderingSequence: Option[String]
) {
  import JournalRowsInsert.*

  def this(journalTableCfg: JournalTableConfiguration) = this(journalTableCfg, None)

  private val names = journalTableCfg.columnNames

  /** Whether the statements return the `ordering` of the rows they insert. */
  val returnsOrdering: Boolean = orderingSequence.isDefined

  private val rowPlaceholders: String = orderingSequence match {
    case Some(sequence) => s"(nextval(${Jdbc.stringLiteral(sequence)}),$Placeholders)"
    case None           => s"($Placeholders)"
  }

  private val returning: String = if (returnsOrdering) s" returning ${quote(names.ordering)}" else ""

  private val statementPrefix: String = {
    val table = (journalTableCfg.schemaName.toList :+ journalTableCfg.tableName).map(quote).mkString(".")
    val columns = orderingSequence.map(_ => names.ordering).toList ++
      List(names.deleted, names.persistenceId, names.sequenceNumber, names.message, names.tags, names.metadata)
    s"insert into $table ${columns.map(quote).mkString("(", ",", ")")} values "
  }

  // The texts of the statements of up to CachedStatements rows, built once
  private val statements: Array[String] = Array.tabulate(CachedStatements + 1)(buildStatement)

  // A group of placeholders per row (RowCodecs.setJournalRowColumns sets them), after nextval when it takes one
  private def buildStatement(rows: Int): String =
    Iterator.fill(rows)(rowPlaceholders).mkString(statementPrefix, ",", returning)

  /** The statement inserting `rows` rows. Its text depends on the number of rows. */
  private[dao] def statement(rows: Int): String =
    if (rows <= CachedStatements) statements(rows) else buildStatement(rows)

  /** Inserts the rows of the jobs, in order, with `connection` in auto-commit mode: one statement for up to
    * [[JournalRowsInsert.MaxRows]] rows, several in one transaction beyond that.
    *
    * @return
    *   the highest `ordering` given to the rows when the statements return it ([[returnsOrdering]]), -1 otherwise
    */
  def insert(connection: Connection, jobs: scala.collection.IndexedSeq[JournalWriteJob]): Long = {
    var count = 0
    var j = 0
    while (j < jobs.length) {
      count += jobs(j).weight
      j += 1
    }
    val rows = jobs.iterator.flatMap(_.rows.iterator)
    if (count <= MaxRows) insertStatement(connection, rows, count)
    else {
      var highestOrdering = -1L
      connection.setAutoCommit(false)
      try {
        var left = count
        while (left > 0) {
          val n = math.min(left, MaxRows)
          highestOrdering = math.max(highestOrdering, insertStatement(connection, rows, n))
          left -= n
        }
        connection.commit()
      } catch {
        case NonFatal(e) =>
          try connection.rollback()
          catch { case NonFatal(rollbackFailure) => e.addSuppressed(rollbackFailure) }
          try connection.setAutoCommit(true)
          catch { case NonFatal(restoreFailure) => e.addSuppressed(restoreFailure) }
          throw e
      }
      // After a commit no transaction is open: this sends nothing to the database
      connection.setAutoCommit(true)
      highestOrdering
    }
  }

  // Inserts the next `count` rows with one statement; returns the highest ordering it returned, -1 if none
  private def insertStatement(connection: Connection, rows: Iterator[JournalRow], count: Int): Long = {
    val ps = connection.prepareStatement(statement(count))
    try {
      val parameters = JournalStatements.driverStatement(ps)
      var index = 1
      var i = 0
      while (i < count) {
        RowCodecs.setJournalRowColumns(parameters, index, rows.next())
        index += ColumnCount
        i += 1
      }
      if (returnsOrdering) {
        val rs = ps.executeQuery()
        try {
          val orderings = JournalStatements.driverResultSet(rs)
          var highest = -1L
          while (orderings.next()) highest = math.max(highest, orderings.getLong(1))
          highest
        } finally rs.close()
      } else {
        ps.executeUpdate()
        -1L
      }
    } finally ps.close()
  }
}

private[dao] object JournalRowsInsert {

  /** Most rows inserted by one statement. Postgres accepts at most 65535 bind parameters, 6 per row here. */
  val MaxRows = 1000

  private val ColumnCount = 6
  private val Placeholders = "?,?,?,?,?,?"
  private val CachedStatements = 64

  private def quote(identifier: String): String = "\"" + identifier.replace("\"", "\"\"") + "\""
}
