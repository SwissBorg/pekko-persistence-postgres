package org.apache.pekko.persistence.postgres.journal.dao

import com.typesafe.config.ConfigFactory
import org.apache.pekko.persistence.postgres.config.JournalConfig
import org.apache.pekko.persistence.postgres.db.Sql.sql
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.sql.{Connection, PreparedStatement, SQLException}

class JournalStatementsTest extends AnyFlatSpec with Matchers {

  private val defaults = new JournalConfig(ConfigFactory.empty())

  private def statements(cfg: JournalConfig = defaults): JournalStatements =
    new JournalStatements(cfg.journalTableConfiguration, cfg.journalMetadataTableConfiguration, false, false)

  private val columns = """"ordering", "deleted", "persistence_id", "sequence_number", "message", "tags", "metadata""""

  // A connection whose statements hide the driver's
  private def opaqueConnection(): Connection = {
    def proxy[A](interface: Class[A])(call: Method => AnyRef): A =
      interface.cast(
        Proxy.newProxyInstance(
          getClass.getClassLoader,
          Array[Class[?]](interface),
          new InvocationHandler {
            override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = call(method)
          }
        )
      )
    val statement = proxy(classOf[PreparedStatement])(_ => throw new SQLException("not a wrapper"))
    proxy(classOf[Connection])(_ => statement)
  }

  "Preparing a statement for custom plans" should "warn once when the statement does not unwrap to the driver's" in {
    import ch.qos.logback.classic.{Level, Logger as LogbackLogger}
    import ch.qos.logback.classic.spi.ILoggingEvent
    import ch.qos.logback.core.read.ListAppender
    val logger = org.slf4j.LoggerFactory.getLogger(classOf[JournalStatements]).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]
    appender.start()
    val level = logger.getLevel
    logger.setLevel(Level.WARN)
    logger.addAppender(appender)
    JournalStatements.notUnwrappedLogged.set(false)
    try {
      val connection = opaqueConnection()
      (1 to 3).foreach(_ => JournalStatements.prepareCustomPlanned(connection, sql"select 1") should not be null)
      appender.list.size shouldBe 1
      appender.list.get(0).getFormattedMessage should include("prepareThreshold")
    } finally {
      logger.detachAppender(appender)
      logger.setLevel(level)
    }
  }

  "The journal statements" should "read the highest sequence number of a persistence id" in {
    statements().highestSequenceNrSql shouldBe
      """select max("sequence_number") from "journal" where "persistence_id" = ?"""
  }

  it should "read the highest sequence number from the journal metadata first, the journal otherwise, in one statement" in {
    statements().highestSequenceNrFromMetadataSql shouldBe
      """select coalesce((select "max_sequence_number" from "journal_metadata" where "persistence_id" = ? limit 1), """ +
      """(select max("sequence_number") from "journal" where "persistence_id" = ?))"""
  }

  it should "read the events of a persistence id that are not deleted, in sequence number order" in {
    statements().messagesSql shouldBe
      s"""select $columns from "journal" where "persistence_id" = ? and "deleted" = false """ +
      """and "sequence_number" >= ? and "sequence_number" <= ? order by "sequence_number" limit ?"""
  }

  it should "bound the ordering of the events with the min_ordering of the journal metadata, in the same statement" in {
    statements().messagesMinOrderingBoundedSql shouldBe
      s"""select $columns from "journal" where "persistence_id" = ? and "deleted" = false """ +
      """and "sequence_number" >= ? and "sequence_number" <= ? and "ordering" >= coalesce((select "min_ordering" """ +
      """from "journal_metadata" where "persistence_id" = ? limit 1), ?) order by "sequence_number" limit ?"""
  }

  it should "read the journal metadata row of a persistence id" in {
    statements().journalMetadataSql shouldBe
      """select "max_sequence_number", "min_ordering", "max_ordering" from "journal_metadata" """ +
      """where "persistence_id" = ? limit 1"""
  }

  it should "bound the ordering of the replayed events with parameters" in {
    statements().replayedMessagesFromOrderingSql shouldBe
      """select "sequence_number", "message", "metadata", "ordering" from "journal" where "persistence_id" = ? and """ +
      """"deleted" = false and "sequence_number" >= ? and "sequence_number" <= ? and "ordering" >= ? """ +
      """order by "sequence_number" limit ?"""
  }

  it should "bound the ordering of the replayed events to a window of partitions up to the max_ordering" in {
    statements().replayedMessagesInWindowSql shouldBe
      """select "sequence_number", "message", "metadata" from "journal" where "persistence_id" = ? and "deleted" = """ +
      """false and "sequence_number" >= ? and "sequence_number" <= ? and "ordering" >= ? and "ordering" <= ? """ +
      """order by "sequence_number" limit ?"""
  }

  it should "mark events as deleted" in {
    statements().markAsDeletedSql shouldBe
      // the WHERE columns qualified as 0.9.x (Slick) wrote them: the statement keeps its pganalyze fingerprint
      """update "journal" set "deleted" = true where "journal"."persistence_id" = ? and "journal"."sequence_number" """ +
      """<= ? and "journal"."deleted" = false"""
  }

  it should "mark events as deleted and delete those below the highest one marked, in one round trip" in {
    statements().hardDeleteSql shouldBe
      """update "journal" set "deleted" = true where "journal"."persistence_id" = ? and "journal"."sequence_number" """ +
      """<= ? and "journal"."deleted" = false;""" +
      "\n" + """delete from "journal" where "persistence_id" = ? and "sequence_number" < """ +
      """(select max("sequence_number") from "journal" where "persistence_id" = ? and "deleted" = true)"""
  }

  it should "replace the payload and metadata of an event" in {
    statements().updateSql shouldBe
      """update "journal" set "message" = ?, "metadata" = ? where "journal"."persistence_id" = ? and """ +
      """"journal"."sequence_number" = ?"""
  }

  it should "use the configured schemas, tables and columns" in {
    val cfg = new JournalConfig(ConfigFactory.parseString("""
        |tables.journal {
        |  schemaName = "my_schema"
        |  tableName = "my_journal"
        |  columnNames.persistenceId = "pid"
        |  columnNames.sequenceNumber = "seq_nr"
        |  columnNames.ordering = "ord"
        |}
        |tables.journalMetadata {
        |  schemaName = "meta_schema"
        |  tableName = "my_metadata"
        |  columnNames.persistenceId = "meta_pid"
        |  columnNames.maxSequenceNumber = "max_seq"
        |  columnNames.minOrdering = "min_ord"
        |  columnNames.maxOrdering = "max_ord"
        |}
        |""".stripMargin))
    val s = statements(cfg)
    s.highestSequenceNrFromMetadataSql shouldBe
      """select coalesce((select "max_seq" from "meta_schema"."my_metadata" where "meta_pid" = ? limit 1), """ +
      """(select max("seq_nr") from "my_schema"."my_journal" where "pid" = ?))"""
    s.messagesMinOrderingBoundedSql shouldBe
      """select "ord", "deleted", "pid", "seq_nr", "message", "tags", "metadata" from "my_schema"."my_journal" """ +
      """where "pid" = ? and "deleted" = false and "seq_nr" >= ? and "seq_nr" <= ? and "ord" >= coalesce((select """ +
      """"min_ord" from "meta_schema"."my_metadata" where "meta_pid" = ? limit 1), ?) order by "seq_nr" limit ?"""
    s.journalMetadataSql shouldBe
      """select "max_seq", "min_ord", "max_ord" from "meta_schema"."my_metadata" where "meta_pid" = ? limit 1"""

    s.replayedMessagesInWindowSql shouldBe
      """select "seq_nr", "message", "metadata" from "my_schema"."my_journal" where "pid" = ? and "deleted" = false """ +
      """and "seq_nr" >= ? and "seq_nr" <= ? and "ord" >= ? and "ord" <= ? order by "seq_nr" limit ?"""
    s.hardDeleteSql should include("""delete from "my_schema"."my_journal" where "pid" = ? and "seq_nr" < """)
    // With a schema, 0.9.x (Slick) qualified the WHERE columns of its updates with the schema too: same fingerprint
    s.markAsDeletedSql shouldBe
      """update "my_schema"."my_journal" set "deleted" = true where "my_schema"."my_journal"."pid" = ? and """ +
      """"my_schema"."my_journal"."seq_nr" <= ? and "my_schema"."my_journal"."deleted" = false"""
    s.updateSql shouldBe
      """update "my_schema"."my_journal" set "message" = ?, "metadata" = ? where "my_schema"."my_journal"."pid" = ? """ +
      """and "my_schema"."my_journal"."seq_nr" = ?"""
  }
}
