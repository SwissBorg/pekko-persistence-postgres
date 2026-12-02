/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.snapshot.dao

import org.apache.pekko.persistence.{SnapshotMetadata, SnapshotSelectionCriteria}

import scala.concurrent.Future

trait SnapshotDao {
  def deleteAllSnapshots(persistenceId: String): Future[Unit]

  def deleteUpToMaxSequenceNr(persistenceId: String, maxSequenceNr: Long): Future[Unit]

  def deleteUpToMaxTimestamp(persistenceId: String, maxTimestamp: Long): Future[Unit]

  def deleteUpToMaxSequenceNrAndMaxTimestamp(
      persistenceId: String,
      maxSequenceNr: Long,
      maxTimestamp: Long
  ): Future[Unit]

  def latestSnapshot(persistenceId: String): Future[Option[(SnapshotMetadata, Any)]]

  def snapshotForMaxTimestamp(persistenceId: String, timestamp: Long): Future[Option[(SnapshotMetadata, Any)]]

  def snapshotForMaxSequenceNr(persistenceId: String, sequenceNr: Long): Future[Option[(SnapshotMetadata, Any)]]

  def snapshotForMaxSequenceNrAndMaxTimestamp(
      persistenceId: String,
      sequenceNr: Long,
      timestamp: Long
  ): Future[Option[(SnapshotMetadata, Any)]]

  /** The most recent snapshot within every bound of `criteria`, each inclusive. The snapshot store calls it only for
    * criteria with a lower bound (`minSequenceNr` or `minTimestamp` above 0); the others go to the methods above.
    *
    * The default ignores the lower bounds, as 0.9.x did, so that a DAO written for 0.9.x keeps working: it may return
    * a snapshot below them. Override it to honour them.
    */
  def snapshotForCriteria(
      persistenceId: String,
      criteria: SnapshotSelectionCriteria
  ): Future[Option[(SnapshotMetadata, Any)]] =
    snapshotForMaxSequenceNrAndMaxTimestamp(persistenceId, criteria.maxSequenceNr, criteria.maxTimestamp)

  /** Deletes the snapshots within every bound of `criteria`, each inclusive. The snapshot store calls it only for
    * criteria with a lower bound, as [[snapshotForCriteria]].
    *
    * The default ignores the lower bounds, as 0.9.x did: it also deletes the snapshots below them. Override it to
    * honour them.
    */
  def deleteByCriteria(persistenceId: String, criteria: SnapshotSelectionCriteria): Future[Unit] =
    deleteUpToMaxSequenceNrAndMaxTimestamp(persistenceId, criteria.maxSequenceNr, criteria.maxTimestamp)

  def delete(persistenceId: String, sequenceNr: Long): Future[Unit]

  def save(snapshotMetadata: SnapshotMetadata, snapshot: Any): Future[Unit]
}
