/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.snapshot

import com.typesafe.config.ConfigFactory
import org.apache.pekko.persistence.{
  DeleteSnapshotsSuccess,
  SaveSnapshotSuccess,
  SnapshotMetadata,
  SnapshotSelectionCriteria
}
import org.apache.pekko.persistence.SnapshotProtocol.*
import org.apache.pekko.persistence.postgres.db.TestDataSources
import org.apache.pekko.persistence.postgres.util.ClasspathResources
import org.apache.pekko.persistence.snapshot.SnapshotStoreSpec
import org.apache.pekko.testkit.TestProbe

abstract class PostgresSnapshotStoreSpec(configName: String)
    extends SnapshotStoreSpec(ConfigFactory.load(configName))
    with ClasspathResources {

  override def beforeAll(): Unit = {
    TestDataSources.executeSql(fromClasspathAsString("schema/postgres/plain-schema.sql"))
    super.beforeAll()
  }

  // Five snapshots of a persistence id of these tests (the TCK keeps its own private), in sequence number order
  private def saveSnapshots(persistenceId: String, probe: TestProbe): Seq[SnapshotMetadata] =
    (1 to 5).map { i =>
      snapshotStore.tell(SaveSnapshot(SnapshotMetadata(persistenceId, i * 10L), s"s-$i"), probe.ref)
      probe.expectMsgType[SaveSnapshotSuccess].metadata
    }

  private def load(persistenceId: String, probe: TestProbe, criteria: SnapshotSelectionCriteria): Option[Long] = {
    snapshotStore.tell(LoadSnapshot(persistenceId, criteria, Long.MaxValue), probe.ref)
    probe.expectMsgType[LoadSnapshotResult].snapshot.map(_.metadata.sequenceNr)
  }

  "A Postgres snapshot store" must {
    "honour the lower bounds of the selection criteria when loading" in {
      val probe = TestProbe()(system)
      val metadata = saveSnapshots("lower-bounds-load", probe)
      val seqNrs = metadata.map(_.sequenceNr)
      def loaded(criteria: SnapshotSelectionCriteria) = load("lower-bounds-load", probe, criteria)
      loaded(new SnapshotSelectionCriteria(maxSequenceNr = seqNrs(3), minSequenceNr = seqNrs(2))) shouldBe
        Some(seqNrs(3))
      loaded(new SnapshotSelectionCriteria(maxSequenceNr = seqNrs(1), minSequenceNr = seqNrs(2))) shouldBe None
      loaded(new SnapshotSelectionCriteria(minTimestamp = metadata.map(_.timestamp).max + 1)) shouldBe None
    }

    "honour the lower bounds of the selection criteria when deleting" in {
      val probe = TestProbe()(system)
      val seqNrs = saveSnapshots("lower-bounds-delete", probe).map(_.sequenceNr)
      val criteria = new SnapshotSelectionCriteria(maxSequenceNr = seqNrs(3), minSequenceNr = seqNrs(1))
      snapshotStore.tell(DeleteSnapshots("lower-bounds-delete", criteria), probe.ref)
      probe.expectMsg(DeleteSnapshotsSuccess(criteria))
      // Only the snapshots from the second to the fourth are gone: the first is left
      load("lower-bounds-delete", probe, new SnapshotSelectionCriteria(maxSequenceNr = seqNrs(3))) shouldBe
        Some(seqNrs(0))
      load("lower-bounds-delete", probe, SnapshotSelectionCriteria.Latest) shouldBe Some(seqNrs(4))
    }
  }
}

class PlainSnapshotStoreSpec extends PostgresSnapshotStoreSpec("plain-application.conf")

/** The snapshot store on a database shared with the other plugins (`use-shared-db`), which it must not close. */
class PlainSharedDbSnapshotStoreSpec extends PostgresSnapshotStoreSpec("plain-shared-db-application.conf")
