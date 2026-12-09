/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.query.dao

import org.apache.pekko.persistence.postgres.TablesTestSpec

/** The read journal's statements name the journal table and its columns as configured, for every journal layout (the
  * plain, partitioned and nested partitions layouts share the read journal's queries).
  */
class ReadJournalTablesTest extends TablesTestSpec {
  val readJournalTableConfiguration = readJournalConfig.journalTableConfiguration
  private val queries = new ReadJournalQueries(readJournalTableConfiguration, includeDeleted = true)
  private def quoted(name: String): String = "\"" + name + "\""

  "Read journal queries" should "be configured without a schema name when it is empty" in {
    readJournalTableConfiguration.schemaName shouldBe None
    queries.maxOrdering should endWith(s"from ${quoted(readJournalTableConfiguration.tableName)}")
  }

  it should "be configured with a table name" in {
    val table = quoted(readJournalTableConfiguration.tableName)
    List(
      queries.allPersistenceIdsDistinct,
      queries.messagesQuery,
      queries.messagesMinOrderingBoundedQuery,
      queries.eventsByTag,
      queries.orderingByOrdering,
      queries.maxOrdering
    ).foreach(_ should include(s"from $table"))
  }

  it should "be configured with column names" in {
    val names = readJournalTableConfiguration.columnNames
    queries.messagesQuery should include(s"where ${quoted(names.persistenceId)} = ?")
    queries.messagesQuery should include(s"order by ${quoted(names.sequenceNumber)}")
    queries.eventsByTag should include(s"${quoted(names.tags)} @> ?")
  }
}
