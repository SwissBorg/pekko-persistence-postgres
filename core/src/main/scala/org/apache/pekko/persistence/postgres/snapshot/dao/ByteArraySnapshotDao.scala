/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.snapshot.dao

import org.apache.pekko.persistence.{SnapshotMetadata, SnapshotSelectionCriteria}
import org.apache.pekko.persistence.postgres.config.SnapshotConfig
import org.apache.pekko.persistence.postgres.db.{Jdbc, PostgresDatabase, RowCodecs, Sql}
import org.apache.pekko.serialization.Serialization
import org.apache.pekko.stream.Materializer

import java.sql.PreparedStatement
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}

/** The snapshot DAO: every operation is one statement, run in auto-commit mode on one of the database's reader threads,
  * with the connection pinned to that thread (no pool borrow, so no validity check after an idle period).
  *
  *   - Loading a snapshot is one round trip; the row is deserialized on the reader thread, which completes the future
  *     with the snapshot, so it reaches the snapshot store without another thread hop.
  *   - Saving a snapshot serializes it on the calling thread, then upserts the row: one round trip.
  *   - Deletes are one round trip each.
  *
  * @param ec
  *   unused, kept for the constructor the snapshot store looks up by reflection
  */
class ByteArraySnapshotDao(database: PostgresDatabase, snapshotConfig: SnapshotConfig, serialization: Serialization)(
    implicit
    ec: ExecutionContext,
    val mat: Materializer
) extends SnapshotDao {

  val queries = new SnapshotQueries(snapshotConfig.snapshotTableConfiguration)

  val serializer = new ByteArraySnapshotSerializer(serialization)

  def toSnapshotData(row: SnapshotRow): (SnapshotMetadata, Any) =
    serializer.deserialize(row) match {
      case Success(deserialized) => deserialized
      case Failure(cause)        => throw cause
    }

  override def latestSnapshot(persistenceId: String): Future[Option[(SnapshotMetadata, Any)]] =
    selectOne(queries.selectLatestByPersistenceId)(_.setString(1, persistenceId))

  override def snapshotForMaxTimestamp(
      persistenceId: String,
      maxTimestamp: Long
  ): Future[Option[(SnapshotMetadata, Any)]] =
    selectOne(queries.selectOneByPersistenceIdAndMaxTimestamp)(setPersistenceIdAnd(_, persistenceId, maxTimestamp))

  override def snapshotForMaxSequenceNr(
      persistenceId: String,
      maxSequenceNr: Long
  ): Future[Option[(SnapshotMetadata, Any)]] =
    selectOne(queries.selectOneByPersistenceIdAndMaxSequenceNr)(setPersistenceIdAnd(_, persistenceId, maxSequenceNr))

  override def snapshotForMaxSequenceNrAndMaxTimestamp(
      persistenceId: String,
      maxSequenceNr: Long,
      maxTimestamp: Long
  ): Future[Option[(SnapshotMetadata, Any)]] =
    selectOne(queries.selectOneByPersistenceIdAndMaxSequenceNrAndMaxTimestamp) { ps =>
      setPersistenceIdAnd(ps, persistenceId, maxSequenceNr)
      ps.setLong(3, maxTimestamp)
    }

  override def snapshotForCriteria(
      persistenceId: String,
      criteria: SnapshotSelectionCriteria
  ): Future[Option[(SnapshotMetadata, Any)]] =
    selectOne(queries.selectOneByCriteria)(setCriteria(_, persistenceId, criteria))

  override def save(snapshotMetadata: SnapshotMetadata, snapshot: Any): Future[Unit] =
    serializer.serialize(snapshotMetadata, snapshot) match {
      case Success(row)   => execute(queries.insertOrUpdate)(RowCodecs.setSnapshotRow(_, 1, row))
      case Failure(cause) => Future.failed(cause)
    }

  override def delete(persistenceId: String, sequenceNr: Long): Future[Unit] =
    execute(queries.deleteByPersistenceIdAndSequenceNr)(setPersistenceIdAnd(_, persistenceId, sequenceNr))

  override def deleteAllSnapshots(persistenceId: String): Future[Unit] =
    execute(queries.deleteAllByPersistenceId)(_.setString(1, persistenceId))

  override def deleteUpToMaxSequenceNr(persistenceId: String, maxSequenceNr: Long): Future[Unit] =
    execute(queries.deleteByPersistenceIdUpToMaxSequenceNr)(setPersistenceIdAnd(_, persistenceId, maxSequenceNr))

  override def deleteUpToMaxTimestamp(persistenceId: String, maxTimestamp: Long): Future[Unit] =
    execute(queries.deleteByPersistenceIdUpToMaxTimestamp)(setPersistenceIdAnd(_, persistenceId, maxTimestamp))

  override def deleteUpToMaxSequenceNrAndMaxTimestamp(
      persistenceId: String,
      maxSequenceNr: Long,
      maxTimestamp: Long
  ): Future[Unit] =
    execute(queries.deleteByPersistenceIdUpToMaxSequenceNrAndMaxTimestamp) { ps =>
      setPersistenceIdAnd(ps, persistenceId, maxSequenceNr)
      ps.setLong(3, maxTimestamp)
    }

  override def deleteByCriteria(persistenceId: String, criteria: SnapshotSelectionCriteria): Future[Unit] =
    execute(queries.deleteByCriteria)(setCriteria(_, persistenceId, criteria))

  // The parameters of the statements taking all four bounds of the criteria
  private def setCriteria(ps: PreparedStatement, persistenceId: String, criteria: SnapshotSelectionCriteria): Unit = {
    setPersistenceIdAnd(ps, persistenceId, criteria.maxSequenceNr)
    ps.setLong(3, criteria.maxTimestamp)
    ps.setLong(4, criteria.minSequenceNr)
    ps.setLong(5, criteria.minTimestamp)
  }

  // The parameters of the statements taking a persistence id, then a sequence number or a timestamp
  private def setPersistenceIdAnd(ps: PreparedStatement, persistenceId: String, value: Long): Unit = {
    ps.setString(1, persistenceId)
    ps.setLong(2, value)
  }

  private def selectOne(sql: Sql)(
      setParameters: PreparedStatement => Unit
  ): Future[Option[(SnapshotMetadata, Any)]] =
    database.readers.run { connection =>
      Jdbc.option(connection, sql)(setParameters)(RowCodecs.readSnapshotRow).map(toSnapshotData)
    }

  private def execute(sql: Sql)(setParameters: PreparedStatement => Unit): Future[Unit] =
    database.readers.run { connection =>
      Jdbc.execute(connection, sql)(setParameters)
      ()
    }
}
