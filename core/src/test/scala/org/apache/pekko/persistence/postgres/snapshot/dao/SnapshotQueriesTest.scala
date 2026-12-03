package org.apache.pekko.persistence.postgres.snapshot.dao

import com.typesafe.config.ConfigFactory
import org.apache.pekko.persistence.postgres.TablesTestSpec
import org.apache.pekko.persistence.postgres.config.SnapshotConfig

class SnapshotQueriesTest extends TablesTestSpec {

  private val queries = new SnapshotQueries(new SnapshotConfig(ConfigFactory.empty).snapshotTableConfiguration)

  private val columns = """"persistence_id", "sequence_number", "created", "snapshot", "metadata""""
  private val select = s"""select $columns from "snapshot" where "persistence_id" = ?"""

  "SnapshotQueries" should "create SQL query for insertOrUpdate" in {
    queries.insertOrUpdate shouldBe
      s"""insert into "snapshot" ($columns) values (?, ?, ?, ?, ?) on conflict ("persistence_id", "sequence_number") do update set "created" = excluded."created", "snapshot" = excluded."snapshot", "metadata" = excluded."metadata""""
  }

  it should "create SQL query for selectLatestByPersistenceId" in {
    queries.selectLatestByPersistenceId shouldBe s"""$select order by "sequence_number" desc limit 1"""
  }

  it should "create SQL query for selectOneByPersistenceIdAndMaxTimestamp" in {
    queries.selectOneByPersistenceIdAndMaxTimestamp shouldBe
      s"""$select and "created" <= ? order by "sequence_number" desc limit 1"""
  }

  it should "create SQL query for selectOneByPersistenceIdAndMaxSequenceNr" in {
    queries.selectOneByPersistenceIdAndMaxSequenceNr shouldBe
      s"""$select and "sequence_number" <= ? order by "sequence_number" desc limit 1"""
  }

  it should "create SQL query for selectOneByPersistenceIdAndMaxSequenceNrAndMaxTimestamp" in {
    queries.selectOneByPersistenceIdAndMaxSequenceNrAndMaxTimestamp shouldBe
      s"""$select and "sequence_number" <= ? and "created" <= ? order by "sequence_number" desc limit 1"""
  }

  it should "create SQL query for selectOneByCriteria" in {
    queries.selectOneByCriteria shouldBe
      s"""$select and "sequence_number" <= ? and "created" <= ? and "sequence_number" >= ? and "created" >= ? """ +
      """order by "sequence_number" desc limit 1"""
  }

  it should "create SQL query for deleteAllByPersistenceId" in {
    // the WHERE columns qualified as 0.9.x (Slick) wrote them: the deletes keep their pganalyze fingerprints
    queries.deleteAllByPersistenceId shouldBe """delete from "snapshot" where "snapshot"."persistence_id" = ?"""
  }

  it should "create SQL query for deleteByPersistenceIdAndSequenceNr" in {
    queries.deleteByPersistenceIdAndSequenceNr shouldBe
      """delete from "snapshot" where "snapshot"."persistence_id" = ? and "snapshot"."sequence_number" = ?"""
  }

  it should "create SQL query for deleteByPersistenceIdUpToMaxTimestamp" in {
    queries.deleteByPersistenceIdUpToMaxTimestamp shouldBe
      """delete from "snapshot" where "snapshot"."persistence_id" = ? and "snapshot"."created" <= ?"""
  }

  it should "create SQL query for deleteByPersistenceIdUpToMaxSequenceNr" in {
    queries.deleteByPersistenceIdUpToMaxSequenceNr shouldBe
      """delete from "snapshot" where "snapshot"."persistence_id" = ? and "snapshot"."sequence_number" <= ?"""
  }

  it should "create SQL query for deleteByPersistenceIdUpToMaxSequenceNrAndMaxTimestamp" in {
    queries.deleteByPersistenceIdUpToMaxSequenceNrAndMaxTimestamp shouldBe
      """delete from "snapshot" where "snapshot"."persistence_id" = ? and "snapshot"."sequence_number" <= ? and """ +
      """"snapshot"."created" <= ?"""
  }

  it should "create SQL query for deleteByCriteria" in {
    queries.deleteByCriteria shouldBe
      """delete from "snapshot" where "snapshot"."persistence_id" = ? and "snapshot"."sequence_number" <= ? and """ +
      """"snapshot"."created" <= ? and "snapshot"."sequence_number" >= ? and "snapshot"."created" >= ?"""
  }

  it should "use the table and column names of the snapshot store configuration" in {
    val configured = new SnapshotQueries(snapshotConfig.snapshotTableConfiguration)
    // TablesTestSpec configures no schema and no metadata column name: the defaults apply
    configured.selectLatestByPersistenceId shouldBe s"""$select order by "sequence_number" desc limit 1"""
  }

  it should "qualify the table with its schema and quote every identifier" in {
    val custom = new SnapshotQueries(new SnapshotConfig(ConfigFactory.parseString("""
        |tables.snapshot {
        |  tableName = "Snapshot V2"
        |  schemaName = "My Schema"
        |  columnNames {
        |    persistenceId = "pid"
        |    sequenceNumber = "seqNr"
        |    created = "createdAt"
        |    snapshot = "payload"
        |    metadata = "meta"
        |  }
        |}""".stripMargin)).snapshotTableConfiguration)
    custom.selectOneByPersistenceIdAndMaxSequenceNr shouldBe
      """select "pid", "seqNr", "createdAt", "payload", "meta" from "My Schema"."Snapshot V2" where "pid" = ? and "seqNr" <= ? order by "seqNr" desc limit 1"""
    custom.insertOrUpdate shouldBe
      """insert into "My Schema"."Snapshot V2" ("pid", "seqNr", "createdAt", "payload", "meta") values (?, ?, ?, ?, ?) on conflict ("pid", "seqNr") do update set "createdAt" = excluded."createdAt", "payload" = excluded."payload", "meta" = excluded."meta""""
    // With a schema, 0.9.x (Slick) qualified the WHERE columns of its deletes with the schema too: same fingerprint
    val qualified = "\"My Schema\".\"Snapshot V2\""
    custom.deleteAllByPersistenceId shouldBe s"""delete from $qualified where $qualified."pid" = ?"""
    custom.deleteByPersistenceIdAndSequenceNr shouldBe
      s"""delete from $qualified where $qualified."pid" = ? and $qualified."seqNr" = ?"""
    custom.deleteByPersistenceIdUpToMaxTimestamp shouldBe
      s"""delete from $qualified where $qualified."pid" = ? and $qualified."createdAt" <= ?"""
    custom.deleteByPersistenceIdUpToMaxSequenceNr shouldBe
      s"""delete from $qualified where $qualified."pid" = ? and $qualified."seqNr" <= ?"""
    custom.deleteByPersistenceIdUpToMaxSequenceNrAndMaxTimestamp shouldBe
      s"""delete from $qualified where $qualified."pid" = ? and $qualified."seqNr" <= ? and $qualified."createdAt" <= ?"""
    custom.deleteByCriteria shouldBe
      s"""delete from $qualified where $qualified."pid" = ? and $qualified."seqNr" <= ? and $qualified."createdAt" """ +
      s"""<= ? and $qualified."seqNr" >= ? and $qualified."createdAt" >= ?"""
  }

  it should "double the quotes inside an identifier" in {
    val custom = new SnapshotQueries(
      new SnapshotConfig(
        ConfigFactory.parseString("tables.snapshot.tableName = \"snap\\\"shot\"")
      ).snapshotTableConfiguration
    )
    custom.deleteAllByPersistenceId shouldBe
      "delete from \"snap\"\"shot\" where \"snap\"\"shot\".\"persistence_id\" = ?"
  }
}
