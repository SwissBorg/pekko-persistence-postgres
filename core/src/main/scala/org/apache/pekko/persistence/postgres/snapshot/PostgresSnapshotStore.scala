/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.snapshot

import com.typesafe.config.Config
import org.apache.pekko.actor.{ActorSystem, ExtendedActorSystem}
import org.apache.pekko.persistence.{SelectedSnapshot, SnapshotMetadata, SnapshotSelectionCriteria}
import org.apache.pekko.persistence.postgres.config.SnapshotConfig
import org.apache.pekko.persistence.postgres.db.{DatabaseExtension, PostgresDatabase}
import org.apache.pekko.persistence.postgres.snapshot.dao.SnapshotDao
import org.apache.pekko.persistence.postgres.util.PluginClasses
import org.apache.pekko.persistence.snapshot.SnapshotStore
import org.apache.pekko.serialization.{Serialization, SerializationExtension}
import org.apache.pekko.stream.{Materializer, SystemMaterializer}

import scala.collection.immutable.*
import scala.concurrent.{ExecutionContext, Future}

object PostgresSnapshotStore {
  def toSelectedSnapshot(tupled: (SnapshotMetadata, Any)): SelectedSnapshot = tupled match {
    case (meta: SnapshotMetadata, snapshot: Any) => SelectedSnapshot(meta, snapshot)
  }
}

class PostgresSnapshotStore(config: Config) extends SnapshotStore {
  import PostgresSnapshotStore.*

  implicit val ec: ExecutionContext = context.dispatcher
  implicit val system: ActorSystem = context.system
  implicit val mat: Materializer = SystemMaterializer(system).materializer
  val snapshotConfig = new SnapshotConfig(config)

  /** The snapshot store's database: its pool and reader threads, shared with the other plugins with `use-shared-db`. */
  val database: PostgresDatabase = DatabaseExtension(system).database(config)

  val snapshotDao: SnapshotDao = {
    val fqcn = snapshotConfig.pluginConfig.dao
    val args = Seq(
      (classOf[PostgresDatabase], database),
      (classOf[SnapshotConfig], snapshotConfig),
      (classOf[Serialization], SerializationExtension(system)),
      (classOf[ExecutionContext], ec),
      (classOf[Materializer], mat)
    )
    PluginClasses.create[SnapshotDao](
      system.asInstanceOf[ExtendedActorSystem],
      fqcn,
      args,
      "postgres-snapshot-store.dao"
    )
  }

  override def loadAsync(
      persistenceId: String,
      criteria: SnapshotSelectionCriteria
  ): Future[Option[SelectedSnapshot]] = {
    val result = criteria match {
      case _ if hasLowerBound(criteria) =>
        snapshotDao.snapshotForCriteria(persistenceId, criteria)
      case SnapshotSelectionCriteria(Long.MaxValue, Long.MaxValue, _, _) =>
        snapshotDao.latestSnapshot(persistenceId)
      case SnapshotSelectionCriteria(Long.MaxValue, maxTimestamp, _, _) =>
        snapshotDao.snapshotForMaxTimestamp(persistenceId, maxTimestamp)
      case SnapshotSelectionCriteria(maxSequenceNr, Long.MaxValue, _, _) =>
        snapshotDao.snapshotForMaxSequenceNr(persistenceId, maxSequenceNr)
      case SnapshotSelectionCriteria(maxSequenceNr, maxTimestamp, _, _) =>
        snapshotDao.snapshotForMaxSequenceNrAndMaxTimestamp(persistenceId, maxSequenceNr, maxTimestamp)
    }

    // A trivial map: no hop to the dispatcher on the way back to the recovering actor
    result.map(_.map(toSelectedSnapshot))(ExecutionContext.parasitic)
  }

  override def saveAsync(metadata: SnapshotMetadata, snapshot: Any): Future[Unit] =
    snapshotDao.save(metadata, snapshot)

  override def deleteAsync(metadata: SnapshotMetadata): Future[Unit] =
    snapshotDao.delete(metadata.persistenceId, metadata.sequenceNr)

  override def deleteAsync(persistenceId: String, criteria: SnapshotSelectionCriteria): Future[Unit] = criteria match {
    case _ if hasLowerBound(criteria) =>
      snapshotDao.deleteByCriteria(persistenceId, criteria)
    case SnapshotSelectionCriteria(Long.MaxValue, Long.MaxValue, _, _) =>
      snapshotDao.deleteAllSnapshots(persistenceId)
    case SnapshotSelectionCriteria(Long.MaxValue, maxTimestamp, _, _) =>
      snapshotDao.deleteUpToMaxTimestamp(persistenceId, maxTimestamp)
    case SnapshotSelectionCriteria(maxSequenceNr, Long.MaxValue, _, _) =>
      snapshotDao.deleteUpToMaxSequenceNr(persistenceId, maxSequenceNr)
    case SnapshotSelectionCriteria(maxSequenceNr, maxTimestamp, _, _) =>
      snapshotDao.deleteUpToMaxSequenceNrAndMaxTimestamp(persistenceId, maxSequenceNr, maxTimestamp)
  }

  // Criteria with a lower bound take the statements with all four bounds; the others keep 0.9.x's statements, and
  // their pganalyze series (0.9.x ignored the lower bounds)
  private def hasLowerBound(criteria: SnapshotSelectionCriteria): Boolean =
    criteria.minSequenceNr > 0L || criteria.minTimestamp > 0L

  override def postStop(): Unit = {
    if (database.allowShutdown) {
      // Since a (new) db is created when this actor (re)starts, we must close it when the actor stops
      database.close()
    }
    super.postStop()
  }
}
