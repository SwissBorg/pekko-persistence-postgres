package org.apache.pekko.persistence.postgres.snapshot.dao

import com.typesafe.config.ConfigFactory
import io.circe.parser.parse
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.persistence.{SnapshotMetadata, SnapshotSelectionCriteria}
import org.apache.pekko.persistence.postgres.SimpleSpec
import org.apache.pekko.persistence.postgres.config.SnapshotConfig
import org.apache.pekko.persistence.postgres.db.{PostgresDatabase, RecordingDataSource, TestDataSources}
import org.apache.pekko.serialization.SerializationExtension
import org.apache.pekko.stream.SystemMaterializer
import org.scalatest.time.{Millis, Seconds, Span}

class ByteArraySnapshotDaoSpec extends SimpleSpec {
  import TestDataSources.*

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(Span(30, Seconds), Span(20, Millis))

  private lazy val system: ActorSystem = ActorSystem("snapshot-dao-spec")
  private lazy val dataSource = new RecordingDataSource(simple())
  // One reader pinning its connection: every operation runs on the same connection (the plugin pins connections of a
  // data source whose size it knows, when asked to)
  private lazy val database =
    PostgresDatabase(
      dataSource,
      ConfigFactory.parseString("db { reader-threads = 1, maxConnections = 2, pin-connections = on }"),
      allowShutdown = true,
      () => ()
    )
  private lazy val dao = new ByteArraySnapshotDao(
    database,
    new SnapshotConfig(ConfigFactory.empty),
    SerializationExtension(system)
  )(system.dispatcher, SystemMaterializer(system).materializer)

  override def beforeAll(): Unit = {
    super.beforeAll()
    executeSql(fromClasspathAsString("schema/postgres/plain-schema.sql"))
  }

  override def beforeEach(): Unit = {
    super.beforeEach()
    executeSql("truncate snapshot")
  }

  override def afterAll(): Unit = {
    database.close()
    system.terminate().futureValue
    super.afterAll()
  }

  private def save(pid: String, seqNr: Long, created: Long, snapshot: String = "snapshot"): Unit =
    dao.save(SnapshotMetadata(pid, seqNr, created), s"$snapshot-$seqNr").futureValue

  private def sequenceNumbers(pid: String): List[Long] =
    queryLongs(s"select sequence_number from snapshot where persistence_id = '$pid' order by sequence_number")

  /** The statements and transaction controls an operation sent, once its connection is pinned. */
  private def recordedBy[A](operation: => A): List[String] = {
    dao.latestSnapshot("warm-up").futureValue
    dataSource.clear()
    operation
    dataSource.recorded
  }

  "ByteArraySnapshotDao" should "save a snapshot and load it back" in {
    save("p1", 1, 1000)
    val (metadata, snapshot) = dao.latestSnapshot("p1").futureValue.value
    metadata shouldBe SnapshotMetadata("p1", 1, 1000)
    snapshot shouldBe "snapshot-1"
  }

  it should "load no snapshot for a persistence id without any" in {
    save("p1", 1, 1000)
    dao.latestSnapshot("p2").futureValue shouldBe None
    dao.snapshotForMaxSequenceNr("p2", 10).futureValue shouldBe None
    dao.snapshotForMaxTimestamp("p2", 10000).futureValue shouldBe None
    dao.snapshotForMaxSequenceNrAndMaxTimestamp("p2", 10, 10000).futureValue shouldBe None
  }

  it should "load the most recent snapshot matching the criteria" in {
    save("p1", 1, 1000)
    save("p1", 2, 2000)
    save("p1", 3, 3000)
    save("p2", 4, 4000)
    dao.latestSnapshot("p1").futureValue.value._1.sequenceNr shouldBe 3
    dao.snapshotForMaxSequenceNr("p1", 2).futureValue.value._1.sequenceNr shouldBe 2
    dao.snapshotForMaxSequenceNr("p1", 0).futureValue shouldBe None
    dao.snapshotForMaxTimestamp("p1", 2500).futureValue.value._1.sequenceNr shouldBe 2
    dao.snapshotForMaxTimestamp("p1", 999).futureValue shouldBe None
    dao.snapshotForMaxSequenceNrAndMaxTimestamp("p1", 3, 1500).futureValue.value._1.sequenceNr shouldBe 1
    dao.snapshotForMaxSequenceNrAndMaxTimestamp("p1", 2, 3000).futureValue.value._1.sequenceNr shouldBe 2
    dao.snapshotForMaxSequenceNrAndMaxTimestamp("p1", 1, 500).futureValue shouldBe None
  }

  it should "load the most recent snapshot within all four bounds of the criteria" in {
    (1L to 5L).foreach(n => save("p1", n, n * 1000))
    save("p2", 3, 3000)
    def loaded(criteria: SnapshotSelectionCriteria): Option[Long] =
      dao.snapshotForCriteria("p1", criteria).futureValue.map(_._1.sequenceNr)
    loaded(new SnapshotSelectionCriteria(maxSequenceNr = 4, minSequenceNr = 2)) shouldBe Some(4L)
    loaded(new SnapshotSelectionCriteria(maxSequenceNr = 4, maxTimestamp = 3000, minSequenceNr = 2)) shouldBe Some(3L)
    loaded(new SnapshotSelectionCriteria(maxSequenceNr = 4, minSequenceNr = 4)) shouldBe Some(4L)
    withClue("a lower bound above the most recent snapshot below the upper bounds: none") {
      loaded(new SnapshotSelectionCriteria(maxSequenceNr = 2, minSequenceNr = 3)) shouldBe None
      loaded(new SnapshotSelectionCriteria(maxTimestamp = 2000, minTimestamp = 2500)) shouldBe None
    }
    loaded(new SnapshotSelectionCriteria(minTimestamp = 5000)) shouldBe Some(5L)
    loaded(new SnapshotSelectionCriteria(minTimestamp = 5001)) shouldBe None
  }

  it should "replace a snapshot saved again with the same sequence number" in {
    save("p1", 1, 1000, "first")
    save("p1", 1, 2000, "second")
    val (metadata, snapshot) = dao.latestSnapshot("p1").futureValue.value
    metadata shouldBe SnapshotMetadata("p1", 1, 2000)
    snapshot shouldBe "second-1"
    sequenceNumbers("p1") shouldBe List(1L)
  }

  it should "write the row format of the snapshot table" in {
    save("p1", 7, 1234, "row")
    val serializerId = SerializationExtension(system).findSerializerFor("row-7").identifier
    withConnection { c =>
      val st = c.createStatement()
      try {
        val rs = st.executeQuery("select created, snapshot, metadata::text from snapshot where persistence_id = 'p1'")
        rs.next() shouldBe true
        rs.getLong(1) shouldBe 1234L
        SerializationExtension(system).deserialize(rs.getBytes(2), classOf[String]).get shouldBe "row-7"
        // The manifest of a String is empty, so the metadata only holds the serializer id
        parse(rs.getString(3)) shouldBe parse(s"""{"sid":$serializerId}""")
      } finally st.close()
    }
  }

  it should "delete one snapshot" in {
    (1L to 3L).foreach(n => save("p1", n, n * 1000))
    save("p2", 2, 2000)
    dao.delete("p1", 2).futureValue
    sequenceNumbers("p1") shouldBe List(1L, 3L)
    sequenceNumbers("p2") shouldBe List(2L)
  }

  it should "delete every snapshot of a persistence id" in {
    (1L to 3L).foreach(n => save("p1", n, n * 1000))
    save("p2", 2, 2000)
    dao.deleteAllSnapshots("p1").futureValue
    sequenceNumbers("p1") shouldBe Nil
    sequenceNumbers("p2") shouldBe List(2L)
  }

  it should "delete only the snapshots within all four bounds of the criteria" in {
    (1L to 6L).foreach(n => save("p1", n, n * 1000))
    save("p2", 3, 3000)
    dao.deleteByCriteria("p1", SnapshotSelectionCriteria(maxSequenceNr = 4, minSequenceNr = 2)).futureValue
    sequenceNumbers("p1") shouldBe List(1L, 5L, 6L)
    dao.deleteByCriteria("p1", SnapshotSelectionCriteria(maxTimestamp = 5000, minTimestamp = 5000)).futureValue
    sequenceNumbers("p1") shouldBe List(1L, 6L)
    sequenceNumbers("p2") shouldBe List(3L)
  }

  it should "delete the snapshots up to a sequence number, a timestamp, or both" in {
    (1L to 6L).foreach(n => save("p1", n, n * 1000))
    save("p2", 1, 1000)
    dao.deleteUpToMaxSequenceNr("p1", 2).futureValue
    sequenceNumbers("p1") shouldBe List(3L, 4L, 5L, 6L)
    dao.deleteUpToMaxTimestamp("p1", 3500).futureValue
    sequenceNumbers("p1") shouldBe List(4L, 5L, 6L)
    dao.deleteUpToMaxSequenceNrAndMaxTimestamp("p1", 6, 4000).futureValue
    sequenceNumbers("p1") shouldBe List(5L, 6L)
    dao.deleteUpToMaxSequenceNrAndMaxTimestamp("p1", 5, 9000).futureValue
    sequenceNumbers("p1") shouldBe List(6L)
    sequenceNumbers("p2") shouldBe List(1L)
  }

  it should "load a snapshot with one statement, outside any transaction" in {
    save("p1", 1, 1000)
    recordedBy(dao.latestSnapshot("p1").futureValue) shouldBe List("prepareStatement")
    recordedBy(dao.snapshotForMaxSequenceNrAndMaxTimestamp("p1", 5, 5000).futureValue) shouldBe List(
      "prepareStatement"
    )
  }

  it should "save a snapshot with one statement, outside any transaction" in {
    recordedBy(save("p1", 1, 1000)) shouldBe List("prepareStatement")
    recordedBy(save("p1", 1, 2000)) shouldBe List("prepareStatement")
  }

  it should "delete snapshots with one statement, outside any transaction" in {
    save("p1", 1, 1000)
    recordedBy(dao.deleteUpToMaxSequenceNr("p1", 1).futureValue) shouldBe List("prepareStatement")
  }

  it should "run every operation on the reader's pinned connection" in {
    dao.latestSnapshot("p1").futureValue
    val borrowed = dataSource.borrowed.get
    save("p1", 1, 1000)
    dao.latestSnapshot("p1").futureValue
    dao.deleteAllSnapshots("p1").futureValue
    dataSource.borrowed.get shouldBe borrowed
  }

  it should "fail a load whose snapshot cannot be deserialized, and keep its connection" in {
    dao.latestSnapshot("p1").futureValue
    val borrowed = dataSource.borrowed.get
    executeSql(
      """insert into snapshot (persistence_id, sequence_number, created, snapshot, metadata)
        |values ('broken', 1, 1000, '\x00', '{"sid": 987654}')""".stripMargin
    )
    dao.latestSnapshot("broken").failed.futureValue should not be a[java.sql.SQLException]
    save("p1", 1, 1000)
    dao.latestSnapshot("p1").futureValue.value._2 shouldBe "snapshot-1"
    dataSource.borrowed.get shouldBe borrowed
  }

  it should "fail a save whose snapshot cannot be serialized, without touching the database" in {
    dao.latestSnapshot("p1").futureValue
    dataSource.clear()
    val notSerializable = new Object
    dao.save(SnapshotMetadata("p1", 1, 1000), notSerializable).failed.futureValue
    dataSource.recorded shouldBe Nil
    sequenceNumbers("p1") shouldBe Nil
  }
}
