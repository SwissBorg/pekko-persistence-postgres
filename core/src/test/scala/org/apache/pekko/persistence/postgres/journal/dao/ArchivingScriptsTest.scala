package org.apache.pekko.persistence.postgres
package journal.dao

import io.circe.Json
import org.apache.pekko.persistence.postgres.db.{Jdbc, TestDataSources}
import org.apache.pekko.persistence.postgres.db.Sql.sql
import org.apache.pekko.persistence.postgres.util.Schema.NestedPartitions as NestedPartitionsSchema
import org.scalatest.BeforeAndAfterEach

import java.nio.file.{Files, Path, Paths}
import scala.collection.immutable.Seq

/** Runs the archiving scripts (`scripts/archivisation`) on a journal with nested partitions: they build SQL from what
  * the journal holds, so a persistence id must not be able to change it.
  */
class ArchivingScriptsTest
    extends SharedActorSystemTestSpec("nested-partitions-application.conf")
    with BeforeAndAfterEach {

  // sbt runs the tests from the build's root; a forked run would run them from the module's directory
  private def script(name: String): String = {
    val paths = List("scripts/archivisation", "../scripts/archivisation").map(Paths.get(_, name))
    Files.readString(paths.find(path => Files.isRegularFile(path)).getOrElse(fail(s"No script $name in $paths")))
  }

  override def beforeEach(): Unit = {
    super.beforeEach()
    dropCreate(NestedPartitionsSchema)
    dropArchivingTables()
    TestDataSources.executeSql("create table injected (id int)")
    TestDataSources.executeSql(script("1-create-archivisation-table.sql"))
    TestDataSources.executeSql(script("2-select-partitions-to-detach.sql"))
    TestDataSources.executeSql("call create_archivisation_table('public', 'archive')")
  }

  override def afterEach(): Unit = {
    dropArchivingTables()
    super.afterEach()
  }

  private def dropArchivingTables(): Unit =
    TestDataSources.executeSql("drop table if exists archive; drop table if exists injected")

  private lazy val partitionSize: Long = journalConfig.partitionsConfig.size.toLong

  /** One event in each of the first two partitions of `persistenceId`, and a snapshot of the second one: the first
    * partition can be archived.
    */
  private def writeArchivable(persistenceId: String): Unit = {
    val rows = Seq(1L, partitionSize).map { sequenceNr =>
      JournalRow(Long.MinValue, false, persistenceId, sequenceNr, Array[Byte](1), Nil, Json.obj())
    }
    val jobs = Vector(new JournalWriteJob(rows, Nil, null))
    TestDataSources.withConnection { connection =>
      val partitions = new NestedPartitions(journalConfig, org.slf4j.LoggerFactory.getLogger(getClass))
      partitions.attach(connection, jobs) shouldBe jobs
      new JournalRowsInsert(journalConfig.journalTableConfiguration).insert(connection, jobs)
      Jdbc.execute(
        connection,
        sql"insert into snapshot (persistence_id, sequence_number, created, snapshot, metadata) values (?, ?, 0, '', '{}')"
      ) { ps =>
        ps.setString(1, persistenceId)
        ps.setLong(2, partitionSize)
      } shouldBe 1
    }
  }

  private def selectPartitions(): Unit =
    TestDataSources.executeSql(
      "call find_and_mark_journal_nested_partitions_as_detached('public', 'journal', 'snapshot', 'archive')"
    )

  // persistence id, sequence numbers, partition, its parent and status of the partitions selected
  private def selected(): Set[(String, Long, Long, String, String, String)] =
    TestDataSources.withConnection { connection =>
      Jdbc
        .query(
          connection,
          sql"select persistence_id, min_sequence_number, max_sequence_number, schemaname || '.' || tablename, parent_schemaname || '.' || parent_tablename, status from archive"
        )(Jdbc.NoParameters) { rs =>
          (rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getString(4), rs.getString(5), rs.getString(6))
        }
        .toSet
    }

  "The script selecting the partitions to archive" should "not run SQL that a persistence id holds" in {
    // Ends the script's own insert, runs another one, and comments out the rest of the line. Short enough for its
    // partitions' names not to be truncated
    val hostile = "x',0,0,'','','','','');insert into injected select 1--"
    writeArchivable(hostile)
    selectPartitions()
    TestDataSources.queryLongs("select count(*) from injected") shouldBe List(0L)
    selected().map(_._1) shouldBe Set(hostile)
  }

  it should "select the partitions of any persistence id" in {
    writeArchivable("plain")
    writeArchivable("it's")
    writeArchivable("back\\slash")
    selectPartitions()
    // a second run finds them already selected
    selectPartitions()
    selected() shouldBe Set(
      ("plain", 1L, 1L, "public.j_plain_0", "public.j_plain", "NEW"),
      ("it's", 1L, 1L, "public.j_it_s_0", "public.j_it_s", "NEW"),
      ("back\\slash", 1L, 1L, "public.j_back_slash_0", "public.j_back_slash", "NEW")
    )
  }
}
