package org.apache.pekko.persistence.postgres.journal.dao

import com.typesafe.config.ConfigFactory
import org.apache.pekko.persistence.postgres.config.JournalTableConfiguration
import org.apache.pekko.persistence.postgres.util.BaseQueryTest

class JournalRowsInsertTest extends BaseQueryTest {

  it should "insert one row with one group of placeholders" in withActorSystem { _ =>
    new JournalRowsInsert(journalConfig.journalTableConfiguration).statement(1) shouldBe
      """insert into "journal" ("deleted","persistence_id","sequence_number","message","tags","metadata") values (?,?,?,?,?,?)"""
  }

  it should "insert several rows with one statement" in withActorSystem { _ =>
    new JournalRowsInsert(journalConfig.journalTableConfiguration).statement(3) shouldBe
      """insert into "journal" ("deleted","persistence_id","sequence_number","message","tags","metadata") values (?,?,?,?,?,?),(?,?,?,?,?,?),(?,?,?,?,?,?)"""
  }

  it should "use the configured schema, table and column names" in {
    val cfg = new JournalTableConfiguration(ConfigFactory.parseString("""
        |tables.journal {
        |  schemaName = "my_schema"
        |  tableName = "my_journal"
        |  columnNames.sequenceNumber = "seq_nr"
        |}
        |""".stripMargin))

    new JournalRowsInsert(cfg).statement(1) shouldBe
      """insert into "my_schema"."my_journal" ("deleted","persistence_id","seq_nr","message","tags","metadata") values (?,?,?,?,?,?)"""
  }
}
