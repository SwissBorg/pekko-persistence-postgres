package org.apache.pekko.persistence.postgres.journal.dao

import org.apache.pekko.persistence.postgres.config.JournalConfig
import org.apache.pekko.persistence.postgres.db.{DbErrors, Jdbc, PostgresDatabase, Sql}
import org.apache.pekko.persistence.postgres.db.Sql.{++, sql}
import org.apache.pekko.serialization.Serialization
import org.apache.pekko.stream.Materializer
import org.slf4j.Logger

import java.sql.{Connection, SQLException}
import java.util.concurrent.atomic.AtomicLong
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal

/** The journal DAO of the partitioned layout: range partitions by `ordering`, which the journal assigns itself from the
  * table's sequence (the column has no default).
  *
  * Writes go through the writer lanes like those of [[FlatJournalDao]], in one round trip: each row takes `nextval` of
  * the sequence inside the INSERT, which returns the values (see [[JournalRowsInsert]]). The partitions are created
  * ahead of the sequence, after a write once the known ones end within a margin of the highest ordering written, so
  * that a write normally finds its partitions and the INSERT is all it sends (see [[OrderingPartitions]]).
  *
  * With `use-journal-metadata`, reading events bounds `ordering` with the persistence id's `min_ordering` in the
  * journal metadata table, in the same statement (see [[JournalStatements]]), and a replay reads the last partitions of
  * the persistence id's events first (`replayPartitionWindows`, see [[BaseByteArrayJournalDao]]).
  */
class PartitionedJournalDao(database: PostgresDatabase, journalConfig: JournalConfig, serialization: Serialization)(
    implicit
    ec: ExecutionContext,
    mat: Materializer
) extends FlatJournalDao(database, journalConfig, serialization) {

  override protected def minOrderingFromMetadata: Boolean = journalConfig.useJournalMetadata

  override protected def replayPartitionWindows: Vector[Int] =
    if (journalConfig.useJournalMetadata) journalConfig.daoConfig.replayPartitionWindows else Vector.empty

  override protected def replayPartitionSize: Long = journalConfig.partitionsConfig.size.toLong

  private val partitions = new OrderingPartitions(journalConfig, database.writerLaneCount, logger)

  override protected lazy val rowsInsert: JournalRowsInsert =
    new JournalRowsInsert(journalConfig.journalTableConfiguration, Some(partitions.sequenceName))

  override protected def rowsWriter: JournalRowsWriter = partitionedRowsWriter
  private lazy val partitionedRowsWriter: JournalRowsWriter =
    new JournalRowsWriter(rowsInsert, journalConfig.daoConfig.batchSize) {
      override def write(connection: Connection, jobs: scala.collection.IndexedSeq[JournalWriteJob]): Unit = {
        var rows = 0
        var i = 0
        while (i < jobs.length) {
          rows += jobs(i).weight
          i += 1
        }
        var highestOrdering = -1L
        partitions.reserve(rows)
        try {
          partitions.beforeInsert(connection)
          highestOrdering =
            try rowsInsert.insert(connection, jobs)
            catch {
              case e: SQLException if OrderingPartitions.isMissingPartition(e) =>
                // Nothing was inserted (the statement, or the transaction of several, failed as a whole): with the
                // partitions created, the same rows can be inserted again. The orderings taken by the failed INSERT
                // are lost, a gap in `ordering`; this only happens when the sequence went past the partitions
                // created ahead, e.g. when other nodes wrote that many rows meanwhile.
                logger.debug("Journal partition missing for a write, creating it", e)
                partitions.afterMissingPartition(connection)
                rowsInsert.insert(connection, jobs)
            }
        } finally partitions.release(rows, highestOrdering)
        // The rows are written: the persistent actors need not wait for the partitions created ahead of the next writes
        i = 0
        while (i < jobs.length) {
          jobs(i).succeed()
          i += 1
        }
        partitions.afterInsert(connection)
      }
    }
}

/** The range partitions by `ordering` of the partitioned layout, created ahead of the journal's sequence.
  *
  * The journal follows the highest `ordering` it has written (each INSERT returns them) and the rows its lanes are
  * inserting, which together bound the sequence's value as long as nothing else takes values from it. Before an INSERT,
  * the lane creates partitions only if that bound might go past the partitions known to exist: on the first write
  * (starting from the sequence's last value), or when the partitions created ahead fell behind. After an INSERT, once
  * the bound comes within `margin` of the end of the known partitions, the lane creates the next ones, after completing
  * the write. The margin is half a partition, and at least two batches of every lane, so that a write normally finds
  * its partitions created and the INSERT is all it sends.
  *
  * When the sequence went past the partitions anyway (other journals writing to the same table), the INSERT fails for
  * want of a partition: the lane creates the partitions from the sequence's last value and inserts again.
  *
  * Every partition comes with its unique index on `(persistence_id, sequence_number)`, as with 0.9.x. Shared by the
  * lanes: the checks read atomic and volatile fields, the creations are serialized.
  */
final private[dao] class OrderingPartitions(journalConfig: JournalConfig, laneCount: Int, logger: Logger) {
  private val journalTableCfg = journalConfig.journalTableConfiguration
  private val partitionSize: Long = journalConfig.partitionsConfig.size.toLong
  private val partitionPrefix = journalConfig.partitionsConfig.prefix
  private val schemaPrefix = journalTableCfg.schemaName.map(_ + ".").getOrElse("")
  // The partitions' DDL writes its identifiers unquoted, as 0.9.x did: each one is checked to be a plain identifier
  private val schema: Sql = journalTableCfg.schemaName.map(name => Sql.bareIdentifier(name) ++ sql".").getOrElse(sql"")

  /** The sequence `ordering` is taken from, as 0.9.x named it: a value, passed as a parameter or an escaped literal. */
  val sequenceName: String = s"$schemaPrefix${journalTableCfg.tableName}_${journalTableCfg.columnNames.ordering}_seq"

  /** How far beyond the highest ordering the journal may reach the partitions are kept created. */
  val margin: Long =
    math.max(partitionSize / 2, 2L * math.max(1, laneCount) * math.max(1, journalConfig.daoConfig.batchSize))

  // The highest ordering written by this journal, or the sequence's last value; -1 before the first write
  private val highestOrdering = new AtomicLong(-1L)
  // The rows of the INSERTs running (reserved, not released yet)
  private val inFlight = new AtomicLong(0L)
  // The end (exclusive) of the partitions known to exist, from the one of the first write up
  @volatile private var createdUpTo = Long.MinValue
  // After a failure to create partitions ahead, the next attempt waits until aheadBackoffUntil (System.nanoTime)
  @volatile private var aheadBackoff = false
  @volatile private var aheadBackoffUntil = 0L

  // The highest ordering the INSERTs running may reach
  private def reach: Long = highestOrdering.get() + inFlight.get()

  /** Counts `rows` rows about to be inserted. Every reserve is followed by a [[release]]. */
  def reserve(rows: Int): Unit = {
    inFlight.addAndGet(rows.toLong)
    ()
  }

  /** After the INSERT of `rows` rows, which gave orderings up to `writtenOrdering` (-1 if it failed). */
  def release(rows: Int, writtenOrdering: Long): Unit = {
    // highest ordering first, so that the reach never drops below the sequence's value meanwhile
    advance(writtenOrdering)
    inFlight.addAndGet(-rows.toLong)
    ()
  }

  /** Before an INSERT (its rows reserved): creates the partitions it may need when the known ones might not be enough.
    */
  def beforeInsert(connection: Connection): Unit =
    if (highestOrdering.get() < 0L || reach >= createdUpTo) synchronized {
      if (highestOrdering.get() < 0L) advance(lastSequenceValue(connection))
      ensureUpTo(connection, reach + margin)
    }

  /** After an INSERT (the write is complete): creates the next partitions when the known ones end within the margin. A
    * failure (a statement timeout included) is logged and retried after a while (the next writes create what they need
    * themselves), unless the connection failed: that is rethrown, for the lane to replace the connection.
    */
  def afterInsert(connection: Connection): Unit =
    if (reach + margin >= createdUpTo && !(aheadBackoff && System.nanoTime() - aheadBackoffUntil < 0L))
      synchronized {
        try {
          ensureUpTo(connection, reach + margin)
          aheadBackoff = false
        } catch {
          case NonFatal(e) =>
            logger.warn("Failed to create journal partitions ahead of the next writes", e)
            aheadBackoffUntil = System.nanoTime() + OrderingPartitions.AheadRetryNanos
            aheadBackoff = true
            if (DbErrors.isConnectionFailure(e)) throw e
        }
      }

  /** After an INSERT failed for want of a partition (its rows still reserved): creates the partitions from the
    * sequence's last value.
    */
  def afterMissingPartition(connection: Connection): Unit = synchronized {
    advance(lastSequenceValue(connection))
    ensureUpTo(connection, reach + margin)
  }

  private def advance(ordering: Long): Unit = {
    highestOrdering.accumulateAndGet(ordering, (a, b) => math.max(a, b))
    ()
  }

  // The sequence's last value, 0 when it never gave one. pg_sequence_last_value needs USAGE or SELECT on the sequence,
  // where nextval accepts USAGE or UPDATE: a role granted only UPDATE needs USAGE too.
  private def lastSequenceValue(connection: Connection): Long = {
    val ps = Jdbc.prepare(connection, OrderingPartitions.LastSequenceValueSql)
    try {
      ps.setString(1, sequenceName)
      val rs = ps.executeQuery()
      try {
        rs.next()
        val value = rs.getLong(1)
        if (rs.wasNull()) 0L else value
      } finally rs.close()
    } finally ps.close()
  }

  // Creates the partitions from the one of the highest ordering to the one of `ordering`, those not known to exist
  private def ensureUpTo(connection: Connection, ordering: Long): Unit = {
    val first = math.max(0L, highestOrdering.get()) / partitionSize
    val last = ordering / partitionSize
    val firstMissing = if (createdUpTo == Long.MinValue) first else math.max(first, createdUpTo / partitionSize)
    if (firstMissing <= last) {
      createPartitions(connection, firstMissing to last)
      createdUpTo = (last + 1) * partitionSize
    }
  }

  private val journalTable: Sql = schema ++ Sql.bareIdentifier(journalTableCfg.tableName)
  private val indexedColumns: Sql =
    sql"${Sql.bareIdentifier(journalTableCfg.columnNames.persistenceId)}, " ++
      Sql.bareIdentifier(journalTableCfg.columnNames.sequenceNumber)

  // The partitions and their unique indexes, as 0.9.x created them
  private def createPartitions(connection: Connection, partitionNumbers: Seq[Long]): Unit = {
    val ddl = partitionNumbers.toList.flatMap { partitionNumber =>
      val name = s"${partitionPrefix}_$partitionNumber"
      val minRange = partitionNumber * partitionSize
      val maxRange = minRange + partitionSize
      val partitionName: Sql = schema ++ Sql.bareIdentifier(name)
      val indexName: Sql = Sql.bareIdentifier(s"${name}_persistence_sequence_idx")
      val table: Sql =
        sql"CREATE TABLE IF NOT EXISTS $partitionName PARTITION OF $journalTable " ++
          sql"FOR VALUES FROM (${Sql.literal(minRange)}) TO (${Sql.literal(maxRange)})"
      val index: Sql = sql"CREATE UNIQUE INDEX IF NOT EXISTS $indexName ON $partitionName USING BTREE ($indexedColumns)"
      List(
        table -> s"$partitionName (ordering between $minRange and $maxRange)",
        index -> s"$indexName for partition $partitionName"
      )
    }
    logger.debug(s"Creating journal partitions ${partitionNumbers.mkString(", ")}")
    val statement = connection.createStatement()
    // One statement per round trip, each its own transaction, as 0.9.x did. Sent as one text, they ran in one
    // transaction: `create index if not exists` keeps its partition locked even when the index exists, and the next
    // `create table` then waits for the journal behind INSERTs that hold it and wait for that partition (deadlock).
    try ddl.foreach { case (sql, details) => executeDdl(statement, sql, details) }
    finally statement.close()
  }

  private def executeDdl(statement: java.sql.Statement, ddl: Sql, details: String): Unit =
    try {
      Jdbc.executeText(statement, ddl)
      logger.debug(s"Created $details")
    } catch {
      case ex: SQLException if DbErrors.isAlreadyExists(ex) =>
        logger.debug(s"$details already exists")
      case NonFatal(ex) =>
        logger.error(s"Cannot create $details", ex)
        throw ex
    }
}

private[dao] object OrderingPartitions {

  private[dao] val LastSequenceValueSql: Sql = sql"select pg_sequence_last_value(?::regclass)"

  private val AheadRetryNanos: Long = 10L * 1000 * 1000 * 1000

  /** Whether an INSERT failed because no partition accepts one of its rows ("no partition of relation ... found for
    * row"; the SQL state alone, check_violation, since the message may be translated). The journal table has no CHECK
    * constraint of its own: should one fail, the INSERT retried after creating the partitions fails again.
    */
  def isMissingPartition(e: SQLException): Boolean = e.getSQLState == "23514"
}
