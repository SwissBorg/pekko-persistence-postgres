package org.apache.pekko.persistence.postgres.query.dao

import com.typesafe.config.ConfigFactory
import org.apache.pekko.persistence.postgres.config.ReadJournalConfig
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

object ReadJournalQueriesTest {

  /** The read journal configuration of the tests, with `overrides` (HOCON relative to `postgres-read-journal`). */
  def readJournalConfig(overrides: String = ""): ReadJournalConfig =
    new ReadJournalConfig(
      ConfigFactory
        .parseString(overrides)
        .withFallback(ConfigFactory.load("plain-application.conf").getConfig("postgres-read-journal"))
    )
}

class ReadJournalQueriesTest extends AnyFlatSpec with Matchers {
  import ReadJournalQueriesTest.readJournalConfig

  private val rowColumns =
    """"ordering", "deleted", "persistence_id", "sequence_number", "message", "tags", "metadata""""

  private def queries(includeDeleted: Boolean = true, overrides: String = ""): ReadJournalQueries = {
    val config = readJournalConfig(overrides)
    new ReadJournalQueries(config.journalTableConfiguration, includeDeleted)
  }

  it should "create SQL query for allPersistenceIdsDistinct" in {
    queries().allPersistenceIdsDistinct shouldBe """select distinct "persistence_id" from "journal" limit ?"""
  }

  it should "create SQL query for messagesQuery" in {
    queries().messagesQuery shouldBe
      s"""select $rowColumns from "journal" where "persistence_id" = ? and "sequence_number" >= ? and "sequence_number" <= ? order by "sequence_number" limit ?"""
  }

  it should "create SQL query for messagesMinOrderingBoundedQuery" in {
    queries().messagesMinOrderingBoundedQuery shouldBe
      s"""select $rowColumns from "journal" where "persistence_id" = ? and "sequence_number" >= ? and "sequence_number" <= ? and "ordering" >= ? order by "sequence_number" limit ?"""
  }

  it should "create SQL query for messagesInWindowQuery" in {
    val config = readJournalConfig()
    queries().messagesInWindowQuery(config.journalMetadataTableConfiguration) shouldBe
      """select w."ordering", w."deleted", w."persistence_id", w."sequence_number", w."message", w."tags", w."metadata", """ +
      """m."max_sequence_number", m."min_ordering" from (select "min_ordering", "max_ordering", "max_sequence_number" """ +
      """from "journal_metadata" where "persistence_id" = ? limit 1) m left join lateral (select """ +
      s"""$rowColumns from "journal" where "persistence_id" = ? and "sequence_number" >= ? and "sequence_number" <= ? """ +
      """and "ordering" >= greatest(m."min_ordering", (m."max_ordering" / ? - ?) * ?) and "ordering" <= m."max_ordering" """ +
      """order by "sequence_number" limit ?) w on true order by w."sequence_number""""
    queries(includeDeleted = false).messagesInWindowQuery(config.journalMetadataTableConfiguration) should include(
      """from "journal" where "deleted" = false and "persistence_id" = ? and"""
    )
  }

  it should "create SQL query for eventsByTag" in {
    queries().eventsByTag shouldBe
      // the ordering window in parentheses, as 0.9.x (Slick) wrote it: the statement keeps its pganalyze fingerprint
      s"""select $rowColumns from "journal" where "tags" @> ? and ("ordering" > ? and "ordering" <= ?) order by "ordering""""
  }

  it should "create SQL query for journalSequenceQuery" in {
    queries().orderingByOrdering shouldBe
      """select "ordering" from "journal" where "ordering" > ? order by "ordering" limit ?"""
  }

  it should "create SQL query for maxJournalSequenceQuery" in {
    queries().maxOrdering shouldBe """select max("ordering") from "journal""""
  }

  it should "leave the logically deleted events out of the queries of events and persistence ids when they are excluded" in {
    val q = queries(includeDeleted = false)
    q.allPersistenceIdsDistinct shouldBe
      """select distinct "persistence_id" from "journal" where "deleted" = false limit ?"""
    q.messagesQuery shouldBe
      s"""select $rowColumns from "journal" where "deleted" = false and "persistence_id" = ? and "sequence_number" >= ? and "sequence_number" <= ? order by "sequence_number" limit ?"""
    q.messagesMinOrderingBoundedQuery shouldBe
      s"""select $rowColumns from "journal" where "deleted" = false and "persistence_id" = ? and "sequence_number" >= ? and "sequence_number" <= ? and "ordering" >= ? order by "sequence_number" limit ?"""
    q.eventsByTag shouldBe
      s"""select $rowColumns from "journal" where "deleted" = false and "tags" @> ? and ("ordering" > ? and "ordering" <= ?) order by "ordering""""
    // The journal sequence covers every row
    q.orderingByOrdering shouldBe
      """select "ordering" from "journal" where "ordering" > ? order by "ordering" limit ?"""
    q.maxOrdering shouldBe """select max("ordering") from "journal""""
  }

  it should "use the configured schema, table and column names, quoted" in {
    val q = queries(overrides = """
        |tables.journal {
        |  schemaName = "my_schema"
        |  tableName = "my_journal"
        |  columnNames {
        |    ordering = "ord"
        |    deleted = "del"
        |    persistenceId = "pid"
        |    sequenceNumber = "seq_nr"
        |    tags = "my_tags"
        |    message = "msg"
        |    metadata = "meta"
        |  }
        |}""".stripMargin)
    val columns = """"ord", "del", "pid", "seq_nr", "msg", "my_tags", "meta""""
    q.allPersistenceIdsDistinct shouldBe """select distinct "pid" from "my_schema"."my_journal" limit ?"""
    q.messagesQuery shouldBe
      s"""select $columns from "my_schema"."my_journal" where "pid" = ? and "seq_nr" >= ? and "seq_nr" <= ? order by "seq_nr" limit ?"""
    q.messagesMinOrderingBoundedQuery shouldBe
      s"""select $columns from "my_schema"."my_journal" where "pid" = ? and "seq_nr" >= ? and "seq_nr" <= ? and "ord" >= ? order by "seq_nr" limit ?"""
    q.eventsByTag shouldBe
      s"""select $columns from "my_schema"."my_journal" where "my_tags" @> ? and ("ord" > ? and "ord" <= ?) order by "ord""""
    q.orderingByOrdering shouldBe
      """select "ord" from "my_schema"."my_journal" where "ord" > ? order by "ord" limit ?"""
    q.maxOrdering shouldBe """select max("ord") from "my_schema"."my_journal""""
    val metadata = readJournalConfig("""
        |tables.journalMetadata {
        |  schemaName = "my_schema"
        |  tableName = "my_metadata"
        |  columnNames {
        |    persistenceId = "m_pid"
        |    maxSequenceNumber = "max_seq"
        |    minOrdering = "min_ord"
        |    maxOrdering = "max_ord"
        |  }
        |}""".stripMargin).journalMetadataTableConfiguration
    q.messagesInWindowQuery(metadata) shouldBe
      """select w."ord", w."del", w."pid", w."seq_nr", w."msg", w."my_tags", w."meta", m."max_seq", m."min_ord" from """ +
      """(select "min_ord", "max_ord", "max_seq" from "my_schema"."my_metadata" where "m_pid" = ? limit 1) m left join """ +
      s"""lateral (select $columns from "my_schema"."my_journal" where "pid" = ? and "seq_nr" >= ? and "seq_nr" <= ? """ +
      """and "ord" >= greatest(m."min_ord", (m."max_ord" / ? - ?) * ?) and "ord" <= m."max_ord" order by "seq_nr" """ +
      """limit ?) w on true order by w."seq_nr""""
  }
}
