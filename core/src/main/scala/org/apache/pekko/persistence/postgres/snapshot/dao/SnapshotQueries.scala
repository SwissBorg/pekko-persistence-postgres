/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.snapshot.dao

import org.apache.pekko.persistence.postgres.config.SnapshotTableConfiguration

/** The statements of the snapshot store, as SQL texts built once from the table configuration.
  *
  * Each one is a single statement, run in auto-commit mode: one round trip to the database, no transaction. The DAO
  * runs them with plain JDBC on a reader thread (see [[org.apache.pekko.persistence.postgres.db.Jdbc]]), setting the
  * parameters each documents in its order, and reading the rows of the selects with
  * [[org.apache.pekko.persistence.postgres.db.RowCodecs.readSnapshotRow]].
  *
  * The selects find the most recent snapshot matching the criteria through the primary key
  * `(persistence_id, sequence_number)`, read backwards.
  */
class SnapshotQueries(val snapshotTableCfg: SnapshotTableConfiguration) {
  import SnapshotQueries.*

  private val names = snapshotTableCfg.columnNames
  private val table: String = (snapshotTableCfg.schemaName.toList :+ snapshotTableCfg.tableName).map(quote).mkString(".")
  private val persistenceId = quote(names.persistenceId)
  private val sequenceNumber = quote(names.sequenceNumber)
  private val created = quote(names.created)
  private val snapshot = quote(names.snapshot)
  private val metadata = quote(names.metadata)
  // The columns of RowCodecs.readSnapshotRow and setSnapshotRow, in their order
  private val columns = List(persistenceId, sequenceNumber, created, snapshot, metadata).mkString(", ")

  // Columns qualified with the table's name, as 0.9.x (Slick) wrote the WHERE clauses of its deletes: the same parse
  // tree, so the same fingerprint in pg_stat_statements and pganalyze as before
  private def inTable(column: String): String = s"${quote(snapshotTableCfg.tableName)}.${quote(column)}"

  private val select = s"select $columns from $table where $persistenceId = ?"
  private val delete = s"delete from $table where ${inTable(names.persistenceId)} = ?"
  private val latest = s"order by $sequenceNumber desc limit 1"

  /** `persistence_id, sequence_number, created, snapshot, metadata`: inserts a snapshot, or replaces the one saved
    * with the same persistence id and sequence number.
    */
  val insertOrUpdate: String =
    s"insert into $table ($columns) values (?, ?, ?, ?, ?) on conflict ($persistenceId, $sequenceNumber) " +
      s"do update set $created = excluded.$created, $snapshot = excluded.$snapshot, $metadata = excluded.$metadata"

  /** `persistence_id`: the most recent snapshot of a persistence id. */
  val selectLatestByPersistenceId: String = s"$select $latest"

  /** `persistence_id, max created`: the most recent snapshot of a persistence id created at or before a timestamp. */
  val selectOneByPersistenceIdAndMaxTimestamp: String = s"$select and $created <= ? $latest"

  /** `persistence_id, max sequence_number`: the most recent snapshot of a persistence id at or below a sequence
    * number.
    */
  val selectOneByPersistenceIdAndMaxSequenceNr: String = s"$select and $sequenceNumber <= ? $latest"

  /** `persistence_id, max sequence_number, max created`: the most recent snapshot of a persistence id at or below a
    * sequence number and created at or before a timestamp.
    */
  val selectOneByPersistenceIdAndMaxSequenceNrAndMaxTimestamp: String =
    s"$select and $sequenceNumber <= ? and $created <= ? $latest"

  /** `persistence_id`: deletes every snapshot of a persistence id. */
  val deleteAllByPersistenceId: String = delete

  /** `persistence_id, sequence_number`: deletes the snapshot of a persistence id at a sequence number. */
  val deleteByPersistenceIdAndSequenceNr: String = s"$delete and ${inTable(names.sequenceNumber)} = ?"

  /** `persistence_id, max created`: deletes the snapshots of a persistence id created at or before a timestamp. */
  val deleteByPersistenceIdUpToMaxTimestamp: String = s"$delete and ${inTable(names.created)} <= ?"

  /** `persistence_id, max sequence_number`: deletes the snapshots of a persistence id at or below a sequence number. */
  val deleteByPersistenceIdUpToMaxSequenceNr: String = s"$delete and ${inTable(names.sequenceNumber)} <= ?"

  /** `persistence_id, max sequence_number, max created`: deletes the snapshots of a persistence id at or below a
    * sequence number and created at or before a timestamp.
    */
  val deleteByPersistenceIdUpToMaxSequenceNrAndMaxTimestamp: String =
    s"$delete and ${inTable(names.sequenceNumber)} <= ? and ${inTable(names.created)} <= ?"
}

object SnapshotQueries {
  private def quote(identifier: String): String = "\"" + identifier.replace("\"", "\"\"") + "\""
}
