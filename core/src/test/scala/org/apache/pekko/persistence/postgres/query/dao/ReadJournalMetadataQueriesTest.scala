package org.apache.pekko.persistence.postgres.query.dao

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ReadJournalMetadataQueriesTest extends AnyFlatSpec with Matchers {
  import ReadJournalQueriesTest.readJournalConfig

  it should "create SQL query for minAndMaxOrderingForPersistenceId" in {
    val queries = new ReadJournalMetadataQueries(readJournalConfig().journalMetadataTableConfiguration)
    queries.minAndMaxOrderingForPersistenceId shouldBe
      """select "min_ordering", "max_ordering" from "journal_metadata" where "persistence_id" = ? limit 1"""
  }

  it should "use the configured schema, table and column names, quoted" in {
    val config = readJournalConfig("""
        |tables.journalMetadata {
        |  schemaName = "my_schema"
        |  tableName = "my_metadata"
        |  columnNames {
        |    persistenceId = "pid"
        |    minOrdering = "min_ord"
        |    maxOrdering = "max_ord"
        |  }
        |}""".stripMargin)
    val queries = new ReadJournalMetadataQueries(config.journalMetadataTableConfiguration)
    queries.minAndMaxOrderingForPersistenceId shouldBe
      """select "min_ord", "max_ord" from "my_schema"."my_metadata" where "pid" = ? limit 1"""
  }
}
