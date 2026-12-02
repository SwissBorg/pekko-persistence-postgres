/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.snapshot.dao

import org.apache.pekko.persistence.postgres.config.SnapshotTableConfiguration
import org.apache.pekko.persistence.postgres.db.Sql
import org.apache.pekko.persistence.postgres.db.Sql.{++, identifier => quote, qualified, sql}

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
  private val names = snapshotTableCfg.columnNames
  private val table: Sql = qualified(snapshotTableCfg.schemaName, snapshotTableCfg.tableName)
  private val persistenceId = quote(names.persistenceId)
  private val sequenceNumber = quote(names.sequenceNumber)
  private val created = quote(names.created)
  private val snapshot = quote(names.snapshot)
  private val metadata = quote(names.metadata)
  // The columns of RowCodecs.readSnapshotRow and setSnapshotRow, in their order
  private val columns = Sql.join(List(persistenceId, sequenceNumber, created, snapshot, metadata), ", ")

  // Columns qualified with the table's name, as 0.9.x (Slick) wrote the WHERE clauses of its deletes: the same parse
  // tree, so the same fingerprint in pg_stat_statements and pganalyze as before
  private def inTable(column: String): Sql = sql"${quote(snapshotTableCfg.tableName)}.${quote(column)}"

  private val select = sql"select $columns from $table where $persistenceId = ?"
  private val delete = sql"delete from $table where ${inTable(names.persistenceId)} = ?"
  private val latest = sql"order by $sequenceNumber desc limit 1"

  /** `persistence_id, sequence_number, created, snapshot, metadata`: inserts a snapshot, or replaces the one saved
    * with the same persistence id and sequence number.
    */
  val insertOrUpdate: Sql =
    sql"insert into $table ($columns) values (?, ?, ?, ?, ?) on conflict ($persistenceId, $sequenceNumber) " ++
      sql"do update set $created = excluded.$created, $snapshot = excluded.$snapshot, $metadata = excluded.$metadata"

  /** `persistence_id`: the most recent snapshot of a persistence id. */
  val selectLatestByPersistenceId: Sql = sql"$select $latest"

  /** `persistence_id, max created`: the most recent snapshot of a persistence id created at or before a timestamp. */
  val selectOneByPersistenceIdAndMaxTimestamp: Sql = sql"$select and $created <= ? $latest"

  /** `persistence_id, max sequence_number`: the most recent snapshot of a persistence id at or below a sequence
    * number.
    */
  val selectOneByPersistenceIdAndMaxSequenceNr: Sql = sql"$select and $sequenceNumber <= ? $latest"

  /** `persistence_id, max sequence_number, max created`: the most recent snapshot of a persistence id at or below a
    * sequence number and created at or before a timestamp.
    */
  val selectOneByPersistenceIdAndMaxSequenceNrAndMaxTimestamp: Sql =
    sql"$select and $sequenceNumber <= ? and $created <= ? $latest"

  /** `persistence_id, max sequence_number, max created, min sequence_number, min created`: the most recent snapshot of
    * a persistence id within all four bounds, each inclusive. Only for criteria with a lower bound: the others keep
    * the statements above, and their pganalyze series.
    */
  val selectOneByCriteria: Sql =
    sql"$select and $sequenceNumber <= ? and $created <= ? and $sequenceNumber >= ? and $created >= ? $latest"

  /** `persistence_id`: deletes every snapshot of a persistence id. */
  val deleteAllByPersistenceId: Sql = delete

  /** `persistence_id, sequence_number`: deletes the snapshot of a persistence id at a sequence number. */
  val deleteByPersistenceIdAndSequenceNr: Sql = sql"$delete and ${inTable(names.sequenceNumber)} = ?"

  /** `persistence_id, max created`: deletes the snapshots of a persistence id created at or before a timestamp. */
  val deleteByPersistenceIdUpToMaxTimestamp: Sql = sql"$delete and ${inTable(names.created)} <= ?"

  /** `persistence_id, max sequence_number`: deletes the snapshots of a persistence id at or below a sequence number. */
  val deleteByPersistenceIdUpToMaxSequenceNr: Sql = sql"$delete and ${inTable(names.sequenceNumber)} <= ?"

  /** `persistence_id, max sequence_number, max created`: deletes the snapshots of a persistence id at or below a
    * sequence number and created at or before a timestamp.
    */
  val deleteByPersistenceIdUpToMaxSequenceNrAndMaxTimestamp: Sql =
    sql"$delete and ${inTable(names.sequenceNumber)} <= ? and ${inTable(names.created)} <= ?"

  /** `persistence_id, max sequence_number, max created, min sequence_number, min created`: deletes the snapshots of a
    * persistence id within all four bounds, each inclusive. Only for criteria with a lower bound, as
    * [[selectOneByCriteria]].
    */
  val deleteByCriteria: Sql =
    sql"$delete and ${inTable(names.sequenceNumber)} <= ? and ${inTable(names.created)} <= ? and " ++
      sql"${inTable(names.sequenceNumber)} >= ? and ${inTable(names.created)} >= ?"
}
