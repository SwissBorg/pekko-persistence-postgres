package org.apache.pekko.persistence.postgres.db

import io.circe.Json
import org.apache.pekko.persistence.postgres.{JournalRow, SimpleSpec}

import java.sql.Connection

class JdbcSpec extends SimpleSpec {
  import TestDataSources.*

  override def beforeEach(): Unit = {
    super.beforeEach()
    executeSql("""drop table if exists jdbc_test;
        |create table jdbc_test (
        |  ordering bigserial,
        |  deleted boolean default false not null,
        |  persistence_id text not null,
        |  sequence_number bigint not null,
        |  message bytea not null,
        |  tags int[],
        |  metadata jsonb,
        |  primary key (persistence_id, sequence_number)
        |)""".stripMargin)
  }

  override def afterAll(): Unit = {
    executeSql("drop table if exists jdbc_test")
    super.afterAll()
  }

  private val insertSql =
    "insert into jdbc_test (deleted, persistence_id, sequence_number, message, tags, metadata) values (?,?,?,?,?,?)"
  private val selectAll =
    "select ordering, deleted, persistence_id, sequence_number, message, tags, metadata from jdbc_test order by ordering"
  private val insertBareSql = "insert into jdbc_test (persistence_id, sequence_number, message) values (?, ?, '\\x01')"

  private def row(seqNr: Long, tags: List[Int]): JournalRow =
    JournalRow(
      Long.MinValue,
      deleted = false,
      "pid",
      seqNr,
      Array[Byte](1, 2, seqNr.toByte),
      tags,
      Json.obj("sid" -> Json.fromInt(1), "wid" -> Json.fromString("w\"x"), "t" -> Json.fromLong(seqNr))
    )

  private def insert(c: Connection, row: JournalRow): Int =
    Jdbc.execute(c, insertSql)(RowCodecs.setJournalRowColumns(_, 1, row))

  private def insertBare(c: Connection, persistenceId: String, seqNr: Long): Int =
    Jdbc.execute(c, insertBareSql) { ps =>
      ps.setString(1, persistenceId)
      ps.setLong(2, seqNr)
    }

  private def readStrings(c: Connection, sql: String): Vector[String] =
    Jdbc.query(c, sql)(Jdbc.NoParameters)(_.getString(1))

  "Jdbc and the row codecs" should "write and read journal rows as 0.9.x did" in withConnection { c =>
    insert(c, row(1, List(3, 500, 70000))) shouldBe 1
    insert(c, row(2, Nil)) shouldBe 1
    val rows = Jdbc.query(c, selectAll)(Jdbc.NoParameters)(RowCodecs.readJournalRow)
    rows.map(r => (r.persistenceId, r.sequenceNumber, r.message.toList, r.tags, r.metadata)) shouldBe Vector(
      ("pid", 1L, List[Byte](1, 2, 1), List(3, 500, 70000), row(1, Nil).metadata),
      ("pid", 2L, List[Byte](1, 2, 2), Nil, row(2, Nil).metadata)
    )
    rows.map(_.ordering).sorted shouldBe rows.map(_.ordering)
    // stored as int[] and compact jsonb
    readStrings(c, "select tags::text from jdbc_test order by ordering") shouldBe Vector("{3,500,70000}", "{}")
    readStrings(c, "select jsonb_typeof(metadata) from jdbc_test where sequence_number = 1") shouldBe Vector("object")
    readStrings(c, "select metadata->>'wid' from jdbc_test where sequence_number = 1") shouldBe Vector("w\"x")
  }

  it should "read a NULL tags or metadata column as no tags and Json.Null" in withConnection { c =>
    insertBare(c, "pid", 1) shouldBe 1
    val read = Jdbc.option(c, selectAll)(Jdbc.NoParameters)(RowCodecs.readJournalRow).value
    read.tags shouldBe Nil
    read.metadata shouldBe Json.Null
  }

  it should "set tags as an int[] parameter" in withConnection { c =>
    insert(c, row(1, List(3, 5)))
    insert(c, row(2, List(5)))
    insert(c, row(3, Nil))
    def tagged(tags: List[Int]): Vector[Long] =
      Jdbc.query(c, "select sequence_number from jdbc_test where tags @> ? order by sequence_number")(
        RowCodecs.setTags(_, 1, tags)
      )(_.getLong(1))
    tagged(List(5)) shouldBe Vector(1L, 2L)
    tagged(List(3, 5)) shouldBe Vector(1L)
    tagged(Nil) shouldBe Vector(1L, 2L, 3L)
  }

  it should "run queries with parameters, and return no row as None" in withConnection { c =>
    insertBare(c, "a", 1)
    insertBare(c, "a", 2)
    def max(persistenceId: String): Option[Option[Long]] =
      Jdbc.option(c, "select max(sequence_number) from jdbc_test where persistence_id = ?")(
        _.setString(1, persistenceId)
      ) { rs =>
        val max = rs.getLong(1)
        if (rs.wasNull()) None else Some(max)
      }
    max("a") shouldBe Some(Some(2L))
    max("b") shouldBe Some(None)
    Jdbc.option(c, "select sequence_number from jdbc_test where persistence_id = ?")(_.setString(1, "b"))(
      _.getLong(1)
    ) shouldBe None
    Jdbc.query(c, "select sequence_number from jdbc_test where persistence_id = ? and sequence_number >= ?") { ps =>
      ps.setString(1, "a")
      ps.setLong(2, 2)
    }(_.getLong(1)) shouldBe Vector(2L)
  }

  it should "leave the connection usable when setting a parameter or reading a row fails" in withConnection { c =>
    an[IllegalStateException] should be thrownBy
      Jdbc.query(c, selectAll)(_ => throw new IllegalStateException("parameters"))(RowCodecs.readJournalRow)
    insert(c, row(1, Nil))
    an[IllegalStateException] should be thrownBy
      Jdbc.query(c, selectAll)(Jdbc.NoParameters)(_ => throw new IllegalStateException("row"))
    c.getAutoCommit shouldBe true
    readStrings(c, "select persistence_id from jdbc_test") shouldBe Vector("pid")
  }

  // Strings an attacker could try to break out of a string literal with
  private val hostile = List(
    "plain",
    "it's",
    "two '' quotes",
    "back\\slash",
    "\\'); drop table jdbc_test; --",
    "\\\\'' or 1=1 --",
    "x'); select pg_sleep(10); --",
    "semi;colon\nnew line \u00e9t\u00e9 \u2603",
    "$$dollar$$ quotes"
  )

  "Jdbc.stringLiteral" should "escape quotes and backslashes into an escape string literal" in {
    Jdbc.stringLiteral("abc") shouldBe "E'abc'"
    Jdbc.stringLiteral("it's") shouldBe "E'it''s'"
    Jdbc.stringLiteral("a\\b") shouldBe "E'a\\\\b'"
  }

  it should "give back the exact string, with standard_conforming_strings on or off" in withConnection { c =>
    List("on", "off").foreach { setting =>
      Jdbc.execute(c, s"set standard_conforming_strings = $setting")(Jdbc.NoParameters)
      hostile.foreach { value =>
        Jdbc.option(c, s"select ${Jdbc.stringLiteral(value)}")(Jdbc.NoParameters)(_.getString(1)) shouldBe Some(value)
      }
    }
    Jdbc.execute(c, "reset standard_conforming_strings")(Jdbc.NoParameters)
    // the table the payloads aim at is still there
    Jdbc.option(c, "select count(*) from jdbc_test")(Jdbc.NoParameters)(_.getLong(1)) shouldBe Some(0L)
  }

  it should "refuse a NUL character, which no SQL string can hold" in {
    a[java.sql.SQLException] should be thrownBy Jdbc.stringLiteral("nul\u0000byte")
  }
}
