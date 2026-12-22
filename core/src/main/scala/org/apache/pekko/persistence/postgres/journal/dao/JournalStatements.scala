package org.apache.pekko.persistence.postgres
package journal.dao

import io.circe.Json
import org.apache.pekko.persistence.postgres.config.{JournalMetadataTableConfiguration, JournalTableConfiguration}
import org.apache.pekko.persistence.postgres.db.{Jdbc, RowCodecs, Sql}
import org.apache.pekko.persistence.postgres.db.Sql.{++, identifier as quote, qualified, sql}
import org.postgresql.PGStatement
import org.postgresql.jdbc.PgResultSet
import org.slf4j.LoggerFactory

import java.sql.{Connection, PreparedStatement, ResultSet}
import java.util.concurrent.atomic.AtomicBoolean
import scala.util.control.NonFatal

/** The journal's statements, other than its INSERT ([[JournalRowsInsert]]), as SQL texts over the configured tables,
  * and how the journal runs them on a connection.
  *
  * The texts are built once. Each statement runs synchronously, in one round trip, on the connection it is given (a
  * reader's), with no effect runtime and no transaction around a single statement: the parameters are set on the
  * prepared statement and the columns read from the result set by plain JDBC calls, with nothing allocated per row but
  * what the row hands on. Where 0.9.x took several round trips (the journal metadata lookup and its fallback, except in
  * the partitioned layout, the hard delete's transaction), one statement or one multi-statement text does the same work
  * in one.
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
  // A column qualified with the journal table's full name, schema included, as 0.9.x (Slick) wrote the WHERE clauses
  // of its updates: the same parse tree, so the same fingerprint in pg_stat_statements and pganalyze as before
  private def inJournal(column: String): Sql = sql"$journal.${quote(column)}"
  private val metadata = qualified(metadataTableCfg.schemaName, metadataTableCfg.tableName)
  private val persistenceId = quote(columns.persistenceId)
  private val sequenceNumber = quote(columns.sequenceNumber)
  private val deleted = quote(columns.deleted)

  // The columns of RowCodecs.readJournalRow, in its order
  private val selectedColumns = Sql.join(
    List(
      columns.ordering,
      columns.deleted,
      columns.persistenceId,
      columns.sequenceNumber,
      columns.message,
      columns.tags,
      columns.metadata
    ).map(quote),
    ", "
  )

  /** `persistence_id`: the highest sequence number of a persistence id (NULL without events). */
  val highestSequenceNrSql: Sql = sql"select max($sequenceNumber) from $journal where $persistenceId = ?"

  /** `persistence_id, persistence_id`: the highest sequence number of a persistence id from the journal metadata table,
    * or else from the journal: one statement, where 0.9.x ran the two lookups one after the other.
    */
  val highestSequenceNrFromMetadataSql: Sql =
    sql"select coalesce((select ${quote(metadataColumns.maxSequenceNumber)} from $metadata " ++
      sql"where ${quote(metadataColumns.persistenceId)} = ? limit 1), ($highestSequenceNrSql))"

  /** `persistence_id`: the persistence id's row in the journal metadata table: its highest sequence number, and the
    * lowest and highest `ordering` of its events (`min_ordering` may be lower, -1 when its first event was not 1).
    */
  val journalMetadataSql: Sql =
    sql"select ${quote(metadataColumns.maxSequenceNumber)}, ${quote(metadataColumns.minOrdering)}, " ++
      sql"${quote(metadataColumns.maxOrdering)} from $metadata " ++
      sql"where ${quote(metadataColumns.persistenceId)} = ? limit 1"

  /** `persistence_id, from sequence number, to sequence number, limit`: the events of a persistence id that are not
    * deleted, from a sequence number to another (both included), in sequence number order, at most a number of them.
    */
  val messagesSql: Sql =
    sql"select $selectedColumns from $journal where $persistenceId = ? and $deleted = false " ++
      sql"and $sequenceNumber >= ? and $sequenceNumber <= ? order by $sequenceNumber limit ?"

  /** `persistence_id, from sequence number, to sequence number, persistence_id, lowest ordering otherwise, limit`:
    * [[messagesSql]] with `ordering` bounded from below by the persistence id's `min_ordering` in the journal metadata
    * table, when it has a row for it (by the fifth parameter otherwise, `Long.MinValue`): one statement, where the 0.9
    * versions looked the bound up first and passed it as a parameter. Postgres only knows the subquery's value when it
    * runs the statement: it then skips the partitions below it, but planning opened and locked every partition and
    * index of the journal first. Only [[foreachMessage]] reads it; replays bind the bound
    * ([[replayedMessagesFromOrderingSql]]).
    */
  val messagesMinOrderingBoundedSql: Sql =
    sql"select $selectedColumns from $journal where $persistenceId = ? and $deleted = false " ++
      sql"and $sequenceNumber >= ? and $sequenceNumber <= ? and ${quote(columns.ordering)} >= coalesce((select " ++
      sql"${quote(metadataColumns.minOrdering)} from $metadata where ${quote(metadataColumns.persistenceId)} = ? " ++
      sql"limit 1), ?) order by $sequenceNumber limit ?"

  private val replayedColumns =
    Sql.join(List(columns.sequenceNumber, columns.message, columns.metadata).map(quote), ", ")

  /** [[messagesSql]] reduced to what a replay delivers: the sequence number, payload and metadata of each event. The
    * persistence id is known, the deleted events are filtered out, and neither `ordering` nor the tags are part of a
    * replayed event: fewer columns to send and decode (the tags' `int[]` costs the most to decode).
    */
  val replayedMessagesSql: Sql =
    sql"select $replayedColumns from $journal where $persistenceId = ? and $deleted = false " ++
      sql"and $sequenceNumber >= ? and $sequenceNumber <= ? order by $sequenceNumber limit ?"

  /** `persistence_id, from sequence number, to sequence number, lowest ordering, limit`: [[replayedMessagesSql]] with
    * `ordering` bounded from below by a parameter: a replay's bound from the journal metadata row it read, the
    * persistence id's `min_ordering`. Unlike the subquery of [[messagesMinOrderingBoundedSql]], a parameter is known
    * when Postgres plans a custom plan, so that the plan leaves out the partitions below it and the statement opens and
    * locks only the others (see [[BaseByteArrayJournalDao]]). It also selects `ordering`, which tells a replay whether
    * its next events are in a window.
    */
  val replayedMessagesFromOrderingSql: Sql =
    sql"select $replayedColumns, ${quote(columns.ordering)} from $journal " ++
      sql"where $persistenceId = ? and $deleted = false " ++
      sql"and $sequenceNumber >= ? and $sequenceNumber <= ? and ${quote(columns.ordering)} >= ? " ++
      sql"order by $sequenceNumber limit ?"

  /** `persistence_id, from sequence number, to sequence number, lowest ordering, highest ordering, limit`:
    * [[replayedMessagesSql]] with `ordering` bounded to a window of the partitions of the persistence id's last events:
    * from the start of the partition of its `max_ordering`, some partitions back (not below its `min_ordering`), up to
    * its `max_ordering`. The bounds are parameters, so that a custom plan leaves out the partitions outside the window,
    * however old the persistence id, and the statement opens and locks only those in it. Events below the window are
    * left out, which the replay checks for (see [[BaseByteArrayJournalDao]]).
    */
  val replayedMessagesInWindowSql: Sql = {
    val ordering = quote(columns.ordering)
    sql"select $replayedColumns from $journal where $persistenceId = ? and $deleted = false " ++
      sql"and $sequenceNumber >= ? and $sequenceNumber <= ? and $ordering >= ? and $ordering <= ? " ++
      sql"order by $sequenceNumber limit ?"
  }

  /** `persistence_id, to sequence number`: marks the events of a persistence id up to a sequence number as deleted
    * (logical deletion).
    */
  val markAsDeletedSql: Sql =
    sql"update $journal set $deleted = true where ${inJournal(columns.persistenceId)} = ? and " ++
      sql"${inJournal(columns.sequenceNumber)} <= ? and ${inJournal(columns.deleted)} = false"

  /** `persistence_id, to sequence number, persistence_id, persistence_id`: hard deletion. Marks the events up to a
    * sequence number as deleted, then deletes every event below the highest one marked, which is kept so that the
    * highest sequence number of the persistence id stays known (as [[org.apache.pekko.persistence.journal.JournalSpec]]
    * requires). Two statements sent together: Postgres runs them in one implicit transaction, so they apply atomically,
    * in one round trip where 0.9.x took four (an explicit transaction around an UPDATE, a SELECT and a DELETE).
    */
  val hardDeleteSql: Sql =
    sql"$markAsDeletedSql;\ndelete from $journal where $persistenceId = ? and $sequenceNumber < " ++
      sql"(select max($sequenceNumber) from $journal where $persistenceId = ? and $deleted = true)"

  /** `message, metadata, persistence_id, sequence number`: replaces the payload and metadata of one event; its tags
    * stay.
    */
  val updateSql: Sql =
    sql"update $journal set ${quote(columns.message)} = ?, ${quote(columns.metadata)} = ? " ++
      sql"where ${inJournal(columns.persistenceId)} = ? and ${inJournal(columns.sequenceNumber)} = ?"

  // The partitioned layout reads the journal metadata row on its own (see highestSequenceNr)
  private val highestSql =
    if (useJournalMetadata && !minOrderingFromMetadata) highestSequenceNrFromMetadataSql else highestSequenceNrSql
  private val foreachMessageSql = if (minOrderingFromMetadata) messagesMinOrderingBoundedSql else messagesSql

  /** The highest sequence number of a persistence id, 0 without events: from the journal metadata table first with
    * `use-journal-metadata`.
    *
    * The partitioned layout reads the journal metadata row with a statement of its own ([[journalMetadata]]), then
    * reads the journal only for a persistence id without one: two round trips then, where
    * [[highestSequenceNrFromMetadataSql]] takes one. But Postgres plans the journal subquery of that statement even
    * when the row answers, and planning it opens and locks every partition of the journal and their indexes, on every
    * recovery. A backend holding more than 16 locks takes the others in the shared lock table, where they contend
    * (`LWLock:LockManager` waits).
    */
  def highestSequenceNr(connection: Connection, persistenceId: String): Long =
    if (useJournalMetadata && minOrderingFromMetadata)
      journalMetadata(connection, persistenceId) match {
        case Some(row) => row.maxSequenceNr
        case None      => journalHighestSequenceNr(connection, persistenceId)
      }
    else {
      val ps = Jdbc.prepare(connection, highestSql)
      try {
        ps.setString(1, persistenceId)
        if (useJournalMetadata) ps.setString(2, persistenceId)
        readHighest(ps.executeQuery())
      } finally ps.close()
    }

  /** The highest sequence number of a persistence id from the journal alone ([[highestSequenceNrSql]]), 0 without
    * events.
    */
  def journalHighestSequenceNr(connection: Connection, persistenceId: String): Long = {
    val ps = Jdbc.prepare(connection, highestSequenceNrSql)
    try {
      ps.setString(1, persistenceId)
      readHighest(ps.executeQuery())
    } finally ps.close()
  }

  // A NULL max (no events) reads as 0, which getLong returns for a SQL NULL
  private def readHighest(rs: ResultSet): Long =
    try if (rs.next()) rs.getLong(1) else 0L
    finally rs.close()

  /** The persistence id's row in the journal metadata table ([[journalMetadataSql]]), if it has one. */
  def journalMetadata(connection: Connection, persistenceId: String): Option[JournalMetadata] = {
    val ps = prepareCustomPlanned(connection, journalMetadataSql)
    try {
      ps.setString(1, persistenceId)
      val rs = ps.executeQuery()
      try {
        val row = driverResultSet(rs)
        if (row.next()) Some(JournalMetadata(row.getLong(1), row.getLong(2), row.getLong(3))) else None
      } finally rs.close()
    } finally ps.close()
  }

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
    foreachRow(connection, replayedMessagesSql, persistenceId, fromSequenceNr, toSequenceNr, limit)(replayedRow(f))

  /** As [[foreachReplayed]], with `ordering` bounded from below by `lowestOrdering`
    * ([[replayedMessagesFromOrderingSql]]).
    *
    * @return
    *   the number of rows read and the `ordering` of the last one
    */
  def foreachReplayedFromOrdering(
      connection: Connection,
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      limit: Long,
      lowestOrdering: Long
  )(f: (Long, Array[Byte], String) => Unit): ReplayedRows = {
    val ps = prepareCustomPlanned(connection, replayedMessagesFromOrderingSql)
    try {
      ps.setString(1, persistenceId)
      ps.setLong(2, fromSequenceNr)
      ps.setLong(3, toSequenceNr)
      ps.setLong(4, lowestOrdering)
      ps.setLong(5, limit)
      val readReplayed = replayedRow(f)
      var lastOrdering = Long.MinValue
      val count = readRows(ps.executeQuery()) { rs =>
        readReplayed(rs)
        lastOrdering = rs.getLong(4)
      }
      ReplayedRows(count, lastOrdering)
    } finally ps.close()
  }

  /** As [[foreachReplayed]], with `ordering` from `lowestOrdering` to `highestOrdering`
    * ([[replayedMessagesInWindowSql]]). Hands the rows to `f` until it returns false, and leaves the rest unread.
    *
    * @return
    *   the number of rows `f` accepted
    */
  def foreachReplayedInWindow(
      connection: Connection,
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      limit: Long,
      lowestOrdering: Long,
      highestOrdering: Long
  )(f: (Long, Array[Byte], String) => Boolean): Int = {
    val ps = prepareCustomPlanned(connection, replayedMessagesInWindowSql)
    try {
      ps.setString(1, persistenceId)
      ps.setLong(2, fromSequenceNr)
      ps.setLong(3, toSequenceNr)
      ps.setLong(4, lowestOrdering)
      ps.setLong(5, highestOrdering)
      ps.setLong(6, limit)
      val rs = ps.executeQuery()
      try {
        val rows = driverResultSet(rs)
        var accepted = 0
        while (rows.next() && f(rows.getLong(1), rows.getBytes(2), rows.getString(3))) accepted += 1
        accepted
      } finally rs.close()
    } finally ps.close()
  }

  // Reads a row of the replayed messages statements and hands its columns to f
  private def replayedRow(f: (Long, Array[Byte], String) => Unit): ResultSet => Unit =
    rs => f(rs.getLong(1), rs.getBytes(2), rs.getString(3))

  private def foreachRow(
      connection: Connection,
      sql: Sql,
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      limit: Long
  )(readRow: ResultSet => Unit): Int = {
    val ps = Jdbc.prepare(connection, sql)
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

  private def execute(connection: Connection, sql: Sql)(setParameters: PreparedStatement => Unit): Unit = {
    val ps = Jdbc.prepare(connection, sql)
    try {
      setParameters(ps)
      // execute rather than executeUpdate: a multi-statement text reports one count per statement
      ps.execute()
      ()
    } finally ps.close()
  }
}

private[postgres] object JournalStatements {

  /** A persistence id's row in the journal metadata table. */
  final case class JournalMetadata(maxSequenceNr: Long, minOrdering: Long, maxOrdering: Long)

  /** The number of rows a replay statement read, and the `ordering` of the last one (`Long.MinValue` without rows). */
  final case class ReplayedRows(count: Int, lastOrdering: Long)

  /** Prepares a statement that the driver sends unnamed, so that Postgres plans it on every execution with the values
    * of its parameters (a custom plan). Once the driver prepares a statement on the server (after its
    * `prepareThreshold` executions, 5 by default), Postgres may switch to a generic plan, planned without the values:
    * for a statement whose parameters bound `ordering`, the partition key, a generic plan holds every partition and
    * Postgres opens and locks them all on every execution before leaving out those outside the bounds. Parsing the
    * statement on every execution costs little next to planning it, which a custom plan does anyway. Postgres still
    * uses a generic plan when `plan_cache_mode` forces it.
    *
    * A connection whose statements do not unwrap to the driver's keeps the driver's default: the results are the same,
    * the locks are not, so the first such statement logs a warning.
    */
  def prepareCustomPlanned(connection: Connection, sql: Sql): PreparedStatement = {
    val ps = Jdbc.prepare(connection, sql)
    try ps.unwrap(classOf[PGStatement]).setPrepareThreshold(0)
    catch {
      case NonFatal(e) =>
        if (notUnwrappedLogged.compareAndSet(false, true))
          log.warn(
            "The statements of this connection ({}) do not unwrap to org.postgresql.PGStatement, so prepareThreshold " +
              "cannot be set to 0 on those that read the partitions of a persistence id: Postgres may plan them " +
              "generically and lock every partition of the journal on each execution. Set prepareThreshold=0 on the " +
              "connection to avoid it. Logged once.",
            connection.getClass.getName,
            e
          )
    }
    ps
  }

  private val log = LoggerFactory.getLogger(classOf[JournalStatements])

  // Whether the warning of prepareCustomPlanned was logged
  private[dao] val notUnwrappedLogged = new AtomicBoolean(false)

  /** The driver's own result set under the proxies of the pool and of a JDBC wrapper, to read the rows of a result the
    * driver has fetched whole (no fetch size, auto-commit): reading them involves no round trip, so nothing the proxies
    * add applies, while their cost is per column and row. The AWS JDBC wrapper, through which a pool may connect to
    * Aurora, runs every `getBytes` through its plugin pipeline, which formats an event message each time: a third of a
    * replay's time on the reader thread. Closing the proxy closes it.
    */
  def driverResultSet(rs: ResultSet): ResultSet =
    try rs.unwrap(classOf[PgResultSet])
    catch { case NonFatal(_) => rs }

  /** The driver's own statement under the proxies of the pool and of a JDBC wrapper, to set the parameters of a
    * statement, which involves no round trip either: through the AWS JDBC wrapper, `setBytes`, `setObject` and the like
    * run its plugin pipeline. The statement is still executed through the proxies, which see the execution (failure
    * detection, the pool's bookkeeping) with the parameters set.
    */
  def driverStatement(ps: PreparedStatement): PreparedStatement =
    try
      ps.unwrap(classOf[PGStatement]) match {
        case driver: PreparedStatement => driver
        case _                         => ps
      }
    catch { case NonFatal(_) => ps }
}
