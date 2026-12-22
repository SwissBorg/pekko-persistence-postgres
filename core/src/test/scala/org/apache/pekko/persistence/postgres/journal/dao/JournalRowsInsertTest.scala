package org.apache.pekko.persistence.postgres.journal.dao

import com.typesafe.config.ConfigFactory
import org.apache.pekko.persistence.postgres.config.JournalTableConfiguration
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class JournalRowsInsertTest extends AnyFlatSpec with Matchers {

  private val defaults = new JournalTableConfiguration(ConfigFactory.empty())

  "The journal INSERT" should "insert one row with one group of placeholders" in {
    new JournalRowsInsert(defaults).statement(1) shouldBe
      """insert into "journal" ("deleted","persistence_id","sequence_number","message","tags","metadata") values (?,?,?,?,?,?)"""
  }

  it should "insert several rows with one statement" in {
    new JournalRowsInsert(defaults).statement(3) shouldBe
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

  it should "take the ordering from the sequence and return it, for the partitioned layout" in {
    val insert = new JournalRowsInsert(defaults, Some("public.journal_ordering_seq"))
    insert.returnsOrdering shouldBe true
    insert.statement(1) shouldBe
      """insert into "journal" ("ordering","deleted","persistence_id","sequence_number","message","tags","metadata") """ +
      """values (nextval(E'public.journal_ordering_seq'),?,?,?,?,?,?) returning "ordering""""
    insert.statement(2) shouldBe
      """insert into "journal" ("ordering","deleted","persistence_id","sequence_number","message","tags","metadata") """ +
      """values (nextval(E'public.journal_ordering_seq'),?,?,?,?,?,?),(nextval(E'public.journal_ordering_seq'),?,?,?,?,?,?) returning "ordering""""
  }
}
