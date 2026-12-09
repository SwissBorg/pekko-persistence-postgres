package org.apache.pekko.persistence.postgres.journal.dao

import org.apache.pekko.persistence.postgres.JournalRow
import org.apache.pekko.persistence.postgres.config.JournalConfig
import org.apache.pekko.persistence.postgres.db.{DbErrors, Jdbc, PostgresDatabase, Sql}
import org.apache.pekko.persistence.postgres.db.Sql.{++, sql}
import org.apache.pekko.serialization.Serialization
import org.apache.pekko.stream.Materializer
import org.slf4j.Logger

import java.sql.{Connection, SQLException}
import java.util.concurrent.ConcurrentHashMap
import scala.collection.immutable.{List, Nil}
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal

/** The journal DAO of the nested partitions layout: a list partition per persistence id, itself range partitioned by
  * sequence number.
  *
  * Writes go through the writer lanes like those of [[FlatJournalDao]]. Before inserting, the lane checks a cache of
  * the partitions known to exist and creates the missing ones, on its own connection; with every partition cached, the
  * write is the INSERT alone.
  */
class NestedPartitionsJournalDao(
    database: PostgresDatabase,
    journalConfig: JournalConfig,
    serialization: Serialization
)(implicit
    ec: ExecutionContext,
    mat: Materializer
) extends FlatJournalDao(database, journalConfig, serialization) {
  private val partitions = new NestedPartitions(journalConfig, logger)

  override protected def rowsWriter: JournalRowsWriter = nestedRowsWriter
  private lazy val nestedRowsWriter: JournalRowsWriter =
    new JournalRowsWriter(rowsInsert, journalConfig.daoConfig.batchSize) {
      override def write(connection: Connection, jobs: scala.collection.IndexedSeq[JournalWriteJob]): Unit = {
        val writable = partitions.attach(connection, jobs)
        if (writable.nonEmpty) super.write(connection, writable)
      }
    }
}

/** The partitions of the nested partitions layout, and the cache of those known to exist. */
final private[dao] class NestedPartitions(journalConfig: JournalConfig, logger: Logger) {
  private val journalTableCfg = journalConfig.journalTableConfiguration
  private val partitionSize: Long = journalConfig.partitionsConfig.size.toLong
  private val partitionPrefix = journalConfig.partitionsConfig.prefix
  // The partitions' DDL writes its identifiers unquoted, as 0.9.x did: each one is checked to be a plain identifier
  private val schema: Sql = journalTableCfg.schemaName.map(name => Sql.bareIdentifier(name) ++ sql".").getOrElse(sql"")
  private val journalTable: Sql = schema ++ Sql.bareIdentifier(journalTableCfg.tableName)
  private val sequenceNumberColumn: Sql = Sql.bareIdentifier(journalTableCfg.columnNames.sequenceNumber)

  // Persistence id -> the numbers of its sequence number partitions known to exist. Only the lane of a persistence id
  // updates its entry.
  private val createdPartitions = new ConcurrentHashMap[String, List[Long]]()

  /** Creates, with `connection`, the partitions that the rows of the jobs need and that are not known to exist. A job
    * whose partitions cannot be created fails and is left out of the jobs returned. A failure of the connection itself
    * is thrown instead: the lane then fails the whole batch and replaces the connection, rather than keep failing the
    * writes of new persistence ids on a dead one.
    *
    * After a statement timeout or cancel (DDL waiting on a lock of the journal, typically), the jobs after it that need
    * partitions too fail with it without trying, rather than wait as long again each; the jobs whose partitions are
    * known to exist are kept and written, on the same connection.
    */
  def attach(
      connection: Connection,
      jobs: scala.collection.IndexedSeq[JournalWriteJob]
  ): scala.collection.IndexedSeq[JournalWriteJob] = {
    var failed: List[JournalWriteJob] = Nil
    // The first statement timeout or cancel of the batch, if any
    var canceled: Throwable = null
    var i = 0
    while (i < jobs.length) {
      val job = jobs(i)
      try attachRows(connection, job.rows, canceled)
      catch {
        case NonFatal(e) if !DbErrors.isConnectionFailure(e) =>
          if ((canceled eq null) && DbErrors.isQueryCanceled(e)) canceled = e
          job.fail(e)
          failed = job :: failed
      }
      i += 1
    }
    if (failed.isEmpty) jobs else jobs.filterNot(job => failed.exists(_ eq job))
  }

  // With `canceled`, partitions to create are not created: `canceled` is thrown instead
  private def attachRows(
      connection: Connection,
      rows: scala.collection.immutable.Seq[JournalRow],
      canceled: Throwable
  ): Unit = {
    val first = rows.head
    if (rows.forall(_.persistenceId == first.persistenceId)) {
      var minSeqNr = first.sequenceNumber
      var maxSeqNr = first.sequenceNumber
      rows.foreach { row =>
        if (row.sequenceNumber < minSeqNr) minSeqNr = row.sequenceNumber
        if (row.sequenceNumber > maxSeqNr) maxSeqNr = row.sequenceNumber
      }
      attachPersistenceId(connection, first.persistenceId, minSeqNr, maxSeqNr, canceled)
    } else
      rows.groupBy(_.persistenceId).foreach { case (persistenceId, pidRows) =>
        val seqNrs = pidRows.map(_.sequenceNumber)
        attachPersistenceId(connection, persistenceId, seqNrs.min, seqNrs.max, canceled)
      }
  }

  private def attachPersistenceId(
      connection: Connection,
      persistenceId: String,
      minSeqNr: Long,
      maxSeqNr: Long,
      canceled: Throwable
  ): Unit = {
    val existing = createdPartitions.getOrDefault(persistenceId, Nil)
    var missing: List[Long] = Nil
    var partition = maxSeqNr / partitionSize
    while (partition >= minSeqNr / partitionSize) {
      if (!existing.contains(partition)) missing = partition :: missing
      partition -= 1
    }
    if (missing.nonEmpty) {
      if (canceled ne null) throw canceled
      logger.debug(s"Adding missing journal partition for persistenceId = '$persistenceId'...")
      createPartitions(connection, persistenceId, missing)
      createdPartitions.put(persistenceId, existing ::: missing)
    }
  }

  private def createPartitions(connection: Connection, persistenceId: String, partitionNumbers: List[Long]): Unit = {
    // tableName can contain only digits, letters and _ (underscore), all other characters will be replaced with _
    val sanitizedPersistenceId = persistenceId.replaceAll("\\W", "_")
    val tableName = s"${partitionPrefix}_$sanitizedPersistenceId"
    val partitionTable: Sql = schema ++ Sql.bareIdentifier(tableName)
    // The partition bound cannot be a parameter of the DDL: an escaped literal
    val persistenceIdPartition: Sql =
      sql"CREATE TABLE IF NOT EXISTS $partitionTable PARTITION OF $journalTable " ++
        sql"FOR VALUES IN (${Sql.literal(persistenceId)}) PARTITION BY RANGE ($sequenceNumberColumn)"
    val sequenceNumberPartitions = partitionNumbers.map { partitionNumber =>
      val name = schema ++ Sql.bareIdentifier(s"${tableName}_$partitionNumber")
      val minRange = partitionNumber * partitionSize
      val maxRange = minRange + partitionSize
      val ddl: Sql =
        sql"CREATE TABLE IF NOT EXISTS $name PARTITION OF $partitionTable " ++
          sql"FOR VALUES FROM (${Sql.literal(minRange)}) TO (${Sql.literal(maxRange)})"
      (ddl, s"persistenceId = '$persistenceId' and sequenceNr between $minRange and $maxRange")
    }
    val statement = connection.createStatement()
    try {
      // All of them in one round trip; if any fails (another writer created one at the same time), one by one. Not
      // after a connection failure or a statement timeout: the statements one by one would fail, or wait, as long again
      try Jdbc.executeText(statement, Sql.join(persistenceIdPartition :: sequenceNumberPartitions.map(_._1), ";\n"))
      catch {
        case NonFatal(e) if !DbErrors.isConnectionFailure(e) && !DbErrors.isQueryCanceled(e) =>
          executePartitionDdl(statement, persistenceIdPartition, s"persistenceId = '$persistenceId'")
          sequenceNumberPartitions.foreach { case (ddl, details) => executePartitionDdl(statement, ddl, details) }
      }
    } finally statement.close()
  }

  private def executePartitionDdl(statement: java.sql.Statement, ddl: Sql, partitionDetails: String): Unit =
    try {
      Jdbc.executeText(statement, ddl)
      logger.debug(s"Created missing journal partition for $partitionDetails")
    } catch {
      case ex: SQLException if DbErrors.isAlreadyExists(ex) =>
        logger.debug(s"Partition for $partitionDetails already exists")
      case NonFatal(ex) =>
        logger.error(s"Cannot create partition for $partitionDetails", ex)
        throw ex
    }
}
