package org.apache.pekko.persistence.postgres
package journal.dao

import io.circe.Json
import org.apache.pekko.persistence.postgres.config.{JournalMetadataTableConfiguration, JournalTableConfiguration}
import org.apache.pekko.persistence.postgres.db.RowCodecs
import org.postgresql.PGStatement
import org.postgresql.jdbc.PgResultSet

import java.sql.{Connection, PreparedStatement, ResultSet}
import scala.util.control.NonFatal

/** The journal's statements, other than its INSERT ([[JournalRowsInsert]]), as SQL texts over the configured tables,
  * and how the journal runs them on a connection.
  *
  * The texts are built once. Each statement runs synchronously, in one round trip, on the connection it is given (a
  * reader's), with no effect runtime and no transaction around a single statement: the parameters are set on the
  * prepared statement and the columns read from the result set by plain JDBC calls, with nothing allocated per row but
  * what the row hands on. Where 0.9.x took several round trips (the journal metadata lookup and its
  * fallback, the hard delete's transaction), one statement or one multi-statement text does the same work in one.
  *
  * @param useJournalMetadata
  *   whether the highest sequence number comes from the journal metadata table first (`use-journal-metadata`)
  * @param minOrderingFromMetadata
  *   whether reading events bounds `ordering` from below with the persistence id's `min_ordering` in the journal
  *   metadata table: the partitioned layout does this with `use-journal-metadata`, so that Postgres skips the
  *   partitions below the persistence id's first event
  */
final class JournalStatements(
    journalTableCfg: JournalTableConfiguration,
    metadataTableCfg: JournalMetadataTableConfiguration,
    useJournalMetadata: Boolean,
    minOrderingFromMetadata: Boolean
) {
  import JournalStatements.*

  private val columns = journalTableCfg.columnNames
  private val metadataColumns = metadataTableCfg.columnNames
  private val journal = qualified(journalTableCfg.schemaName, journalTableCfg.tableName)
  // A column qualified with the journal table's name, as 0.9.x (Slick) wrote the WHERE clauses of its updates: the
  // same parse tree, so the same fingerprint in pg_stat_statements and pganalyze as before
  private def inJournal(column: String): String = s"${quote(journalTableCfg.tableName)}.${quote(column)}"
  private val metadata = qualified(metadataTableCfg.schemaName, metadataTableCfg.tableName)
  private val persistenceId = quote(columns.persistenceId)
  private val sequenceNumber = quote(columns.sequenceNumber)
  private val deleted = quote(columns.deleted)

  // The columns of RowCodecs.readJournalRow, in its order
  private val selectedColumns = List(
    columns.ordering,
    columns.deleted,
    columns.persistenceId,
    columns.sequenceNumber,
    columns.message,
    columns.tags,
    columns.metadata
  ).map(quote).mkString(", ")

  /** `persistence_id`: the highest sequence number of a persistence id (NULL without events). */
  val highestSequenceNrSql: String = s"select max($sequenceNumber) from $journal where $persistenceId = ?"

  /** `persistence_id, persistence_id`: the highest sequence number of a persistence id from the journal metadata table,
    * or else from the journal: one statement, where 0.9.x ran the two lookups one after the other.
    */
  val highestSequenceNrFromMetadataSql: String =
    s"select coalesce((select ${quote(metadataColumns.maxSequenceNumber)} from $metadata " +
      s"where ${quote(metadataColumns.persistenceId)} = ? limit 1), ($highestSequenceNrSql))"

  /** `persistence_id, from sequence number, to sequence number, limit`: the events of a persistence id that are not
    * deleted, from a sequence number to another (both included), in sequence number order, at most a number of them.
    */
  val messagesSql: String =
    s"select $selectedColumns from $journal where $persistenceId = ? and $deleted = false " +
      s"and $sequenceNumber >= ? and $sequenceNumber <= ? order by $sequenceNumber limit ?"

  /** `persistence_id, from sequence number, to sequence number, persistence_id, lowest ordering otherwise, limit`:
    * [[messagesSql]] with `ordering` bounded from below by the persistence id's `min_ordering` in the journal metadata
    * table, when it has a row for it (by the fifth parameter otherwise, `Long.MinValue`): one statement, where the
    * 0.9 versions looked the bound up first. The subquery's value is known when the plan starts, early enough
    * for Postgres to skip the partitions below it.
    */
  val messagesMinOrderingBoundedSql: String =
    s"select $selectedColumns from $journal where $persistenceId = ? and $deleted = false " +
      s"and $sequenceNumber >= ? and $sequenceNumber <= ? and ${quote(columns.ordering)} >= coalesce((select " +
      s"${quote(metadataColumns.minOrdering)} from $metadata where ${quote(metadataColumns.persistenceId)} = ? " +
      s"limit 1), ?) order by $sequenceNumber limit ?"

  private val replayedColumns =
    List(columns.sequenceNumber, columns.message, columns.metadata).map(quote).mkString(", ")

  /** [[messagesSql]] reduced to what a replay delivers: the sequence number, payload and metadata of each event. The
    * persistence id is known, the deleted events are filtered out, and neither `ordering` nor the tags are part of a
    * replayed event: fewer columns to send and decode (the tags' `int[]` costs the most to decode).
    */
  val replayedMessagesSql: String =
    s"select $replayedColumns from $journal where $persistenceId = ? and $deleted = false " +
      s"and $sequenceNumber >= ? and $sequenceNumber <= ? order by $sequenceNumber limit ?"

  /** [[replayedMessagesSql]] with `ordering` bounded as in [[messagesMinOrderingBoundedSql]]. */
  val replayedMessagesMinOrderingBoundedSql: String =
    s"select $replayedColumns from $journal where $persistenceId = ? and $deleted = false " +
      s"and $sequenceNumber >= ? and $sequenceNumber <= ? and ${quote(columns.ordering)} >= coalesce((select " +
      s"${quote(metadataColumns.minOrdering)} from $metadata where ${quote(metadataColumns.persistenceId)} = ? " +
      s"limit 1), ?) order by $sequenceNumber limit ?"

  /** `persistence_id, to sequence number`: marks the events of a persistence id up to a sequence number as deleted
    * (logical deletion).
    */
  val markAsDeletedSql: String =
    s"update $journal set $deleted = true where ${inJournal(columns.persistenceId)} = ? and " +
      s"${inJournal(columns.sequenceNumber)} <= ? and ${inJournal(columns.deleted)} = false"

  /** `persistence_id, to sequence number, persistence_id, persistence_id`: hard deletion. Marks the events up to a
    * sequence number as deleted, then deletes every event below the highest one marked, which is kept so that the
    * highest sequence number of the persistence id stays known (as
    * [[org.apache.pekko.persistence.journal.JournalSpec]] requires). Two statements sent together: Postgres runs them
    * in one implicit transaction, so they apply atomically, in one round trip where 0.9.x took four
    * (an explicit transaction around an UPDATE, a SELECT and a DELETE).
    */
  val hardDeleteSql: String =
    s"$markAsDeletedSql;\ndelete from $journal where $persistenceId = ? and $sequenceNumber < " +
      s"(select max($sequenceNumber) from $journal where $persistenceId = ? and $deleted = true)"

  /** `message, metadata, persistence_id, sequence number`: replaces the payload and metadata of one event; its tags
    * stay.
    */
  val updateSql: String =
    s"update $journal set ${quote(columns.message)} = ?, ${quote(columns.metadata)} = ? " +
      s"where ${inJournal(columns.persistenceId)} = ? and ${inJournal(columns.sequenceNumber)} = ?"

  private val highestSql = if (useJournalMetadata) highestSequenceNrFromMetadataSql else highestSequenceNrSql
  private val foreachMessageSql = if (minOrderingFromMetadata) messagesMinOrderingBoundedSql else messagesSql
  private val replayedSql =
    if (minOrderingFromMetadata) replayedMessagesMinOrderingBoundedSql else replayedMessagesSql

  /** The highest sequence number of a persistence id, 0 without events: from the journal metadata table first with
    * `use-journal-metadata`.
    */
  def highestSequenceNr(connection: Connection, persistenceId: String): Long = {
    val ps = connection.prepareStatement(highestSql)
    try {
      setHighestParameters(ps, persistenceId)
      readHighest(ps.executeQuery())
    } finally ps.close()
  }

  /** The highest sequence number statement followed by the replayed messages one: sent together, they take one round
    * trip.
    */
  val highestSequenceNrAndReplayedSql: String = s"$highestSql;\n$replayedSql"

  /** The highest sequence number of a persistence id, as [[highestSequenceNr]], and, in the same round trip, the first
    * `limit` events from `fromSequenceNr` on as [[foreachReplayed]] reads them (handed to `f`): the start of the replay
    * that follows the highest sequence number in a recovery.
    */
  def highestSequenceNrAndReplayed(connection: Connection, persistenceId: String, fromSequenceNr: Long, limit: Long)(
      f: (Long, Array[Byte], String) => Unit
  ): Long = {
    val ps = connection.prepareStatement(highestSequenceNrAndReplayedSql)
    try {
      val next = setHighestParameters(ps, persistenceId)
      setMessagesParameters(ps, next, persistenceId, fromSequenceNr, Long.MaxValue, limit)
      ps.execute()
      val highest = readHighest(ps.getResultSet)
      if (!ps.getMoreResults()) throw new IllegalStateException(s"No result for: $replayedSql")
      readRows(ps.getResultSet)(replayedRow(f))
      highest
    } finally ps.close()
  }

  // Sets the parameters of the highest sequence number statement; returns the index of the next parameter
  private def setHighestParameters(ps: PreparedStatement, persistenceId: String): Int = {
    ps.setString(1, persistenceId)
    if (useJournalMetadata) {
      ps.setString(2, persistenceId)
      3
    } else 2
  }

  // A NULL max (no events) reads as 0, which getLong returns for a SQL NULL
  private def readHighest(rs: ResultSet): Long =
    try if (rs.next()) rs.getLong(1) else 0L
    finally rs.close()

  /** Reads the events of a persistence id that are not deleted, from `fromSequenceNr` to `toSequenceNr` (both
    * included), in sequence number order, at most `limit` of them, and hands each row to `f` as it is read.
    *
    * @return
    *   the number of rows read
    */
  def foreachMessage(
      connection: Connection,
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      limit: Long
  )(f: JournalRow => Unit): Int =
    foreachRow(connection, foreachMessageSql, persistenceId, fromSequenceNr, toSequenceNr, limit) { rs =>
      f(RowCodecs.readJournalRow(rs))
    }

  /** As [[foreachMessage]], with only the columns of [[replayedMessagesSql]]: hands `f` the sequence number, payload
    * and metadata text (null for a SQL NULL) of each event.
    */
  def foreachReplayed(
      connection: Connection,
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      limit: Long
  )(f: (Long, Array[Byte], String) => Unit): Int =
    foreachRow(connection, replayedSql, persistenceId, fromSequenceNr, toSequenceNr, limit)(replayedRow(f))

  // Reads a row of the replayed messages statements and hands its columns to f
  private def replayedRow(f: (Long, Array[Byte], String) => Unit): ResultSet => Unit =
    rs => f(rs.getLong(1), rs.getBytes(2), rs.getString(3))

  private def foreachRow(
      connection: Connection,
      sql: String,
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      limit: Long
  )(readRow: ResultSet => Unit): Int = {
    val ps = connection.prepareStatement(sql)
    try {
      setMessagesParameters(ps, 1, persistenceId, fromSequenceNr, toSequenceNr, limit)
      readRows(ps.executeQuery())(readRow)
    } finally ps.close()
  }

  private def setMessagesParameters(
      ps: PreparedStatement,
      index: Int,
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      limit: Long
  ): Unit = {
    ps.setString(index, persistenceId)
    ps.setLong(index + 1, fromSequenceNr)
    ps.setLong(index + 2, toSequenceNr)
    if (minOrderingFromMetadata) {
      ps.setString(index + 3, persistenceId)
      ps.setLong(index + 4, Long.MinValue)
      ps.setLong(index + 5, limit)
    } else ps.setLong(index + 3, limit)
  }

  // Calls readRow on every row, through the driver's own result set; returns the number of rows
  private def readRows(rs: ResultSet)(readRow: ResultSet => Unit): Int =
    try {
      val rows = driverResultSet(rs)
      var count = 0
      while (rows.next()) {
        readRow(rows)
        count += 1
      }
      count
    } finally rs.close()

  /** Logical deletion of the events of a persistence id up to `toSequenceNr`. */
  def markAsDeleted(connection: Connection, persistenceId: String, toSequenceNr: Long): Unit =
    execute(connection, markAsDeletedSql) { ps =>
      ps.setString(1, persistenceId)
      ps.setLong(2, toSequenceNr)
    }

  /** Hard deletion of the events of a persistence id up to `toSequenceNr`, the highest one marked deleted excepted. */
  def hardDelete(connection: Connection, persistenceId: String, toSequenceNr: Long): Unit =
    execute(connection, hardDeleteSql) { ps =>
      ps.setString(1, persistenceId)
      ps.setLong(2, toSequenceNr)
      ps.setString(3, persistenceId)
      ps.setString(4, persistenceId)
    }

  /** Replaces the payload and metadata of one event. */
  def update(connection: Connection, persistenceId: String, sequenceNr: Long, message: Array[Byte], meta: Json): Unit =
    execute(connection, updateSql) { ps =>
      ps.setBytes(1, message)
      RowCodecs.setJson(ps, 2, meta)
      ps.setString(3, persistenceId)
      ps.setLong(4, sequenceNr)
    }

  private def execute(connection: Connection, sql: String)(setParameters: PreparedStatement => Unit): Unit = {
    val ps = connection.prepareStatement(sql)
    try {
      setParameters(ps)
      // execute rather than executeUpdate: a multi-statement text reports one count per statement
      ps.execute()
      ()
    } finally ps.close()
  }
}

private[dao] object JournalStatements {

  /** The driver's own result set under the proxies of the pool and of a JDBC wrapper, to read the rows of a result the
    * driver has fetched whole (no fetch size, auto-commit): reading them involves no round trip, so nothing the
    * proxies add applies, while their cost is per column and row. The AWS JDBC wrapper, through which a pool may
    * connect to Aurora, runs every `getBytes` through its plugin pipeline, which formats an event message each time:
    * a third of a replay's time on the reader thread. Closing the proxy closes it.
    */
  def driverResultSet(rs: ResultSet): ResultSet =
    try rs.unwrap(classOf[PgResultSet])
    catch { case NonFatal(_) => rs }

  /** The driver's own statement under the proxies of the pool and of a JDBC wrapper, to set the parameters of a
    * statement, which involves no round trip either: through the AWS JDBC wrapper, `setBytes`, `setObject` and the
    * like run its plugin pipeline. The statement is still executed through the proxies, which see the execution
    * (failure detection, the pool's bookkeeping) with the parameters set.
    */
  def driverStatement(ps: PreparedStatement): PreparedStatement =
    try
      ps.unwrap(classOf[PGStatement]) match {
        case driver: PreparedStatement => driver
        case _                         => ps
      }
    catch { case NonFatal(_) => ps }

  def quote(identifier: String): String = "\"" + identifier.replace("\"", "\"\"") + "\""

  def qualified(schemaName: Option[String], tableName: String): String =
    (schemaName.toList :+ tableName).map(quote).mkString(".")
}
