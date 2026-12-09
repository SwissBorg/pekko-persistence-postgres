package org.apache.pekko.persistence.postgres.db

import Sql.{++, sql}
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
    sql"insert into jdbc_test (deleted, persistence_id, sequence_number, message, tags, metadata) values (?,?,?,?,?,?)"
  private val selectAll =
    sql"select ordering, deleted, persistence_id, sequence_number, message, tags, metadata from jdbc_test order by ordering"
  private val insertBareSql =
    sql"insert into jdbc_test (persistence_id, sequence_number, message) values (?, ?, '\\x01')"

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

  private def readStrings(c: Connection, statement: Sql): Vector[String] =
    Jdbc.query(c, statement)(Jdbc.NoParameters)(_.getString(1))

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
    readStrings(c, sql"select tags::text from jdbc_test order by ordering") shouldBe Vector("{3,500,70000}", "{}")
    readStrings(c, sql"select jsonb_typeof(metadata) from jdbc_test where sequence_number = 1") shouldBe Vector(
      "object"
    )
    readStrings(c, sql"select metadata->>'wid' from jdbc_test where sequence_number = 1") shouldBe Vector("w\"x")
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
      Jdbc.query(c, sql"select sequence_number from jdbc_test where tags @> ? order by sequence_number")(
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
      Jdbc.option(c, sql"select max(sequence_number) from jdbc_test where persistence_id = ?")(
        _.setString(1, persistenceId)
      ) { rs =>
        val max = rs.getLong(1)
        if (rs.wasNull()) None else Some(max)
      }
    max("a") shouldBe Some(Some(2L))
    max("b") shouldBe Some(None)
    Jdbc.option(c, sql"select sequence_number from jdbc_test where persistence_id = ?")(_.setString(1, "b"))(
      _.getLong(1)
    ) shouldBe None
    Jdbc.query(c, sql"select sequence_number from jdbc_test where persistence_id = ? and sequence_number >= ?") { ps =>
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
    readStrings(c, sql"select persistence_id from jdbc_test") shouldBe Vector("pid")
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

  "Sql.literal" should "escape quotes and backslashes into an escape string literal" in {
    Sql.literal("abc") shouldBe "E'abc'"
    Sql.literal("it's") shouldBe "E'it''s'"
    Sql.literal("a\\b") shouldBe "E'a\\\\b'"
  }

  it should "give back the exact string, with standard_conforming_strings on or off" in withConnection { c =>
    List("on", "off").foreach { setting =>
      Jdbc.execute(c, Sql.unsafe(s"set standard_conforming_strings = $setting"))(Jdbc.NoParameters)
      hostile.foreach { value =>
        Jdbc.option(c, sql"select ${Sql.literal(value)}")(Jdbc.NoParameters)(_.getString(1)) shouldBe Some(value)
      }
    }
    Jdbc.execute(c, sql"reset standard_conforming_strings")(Jdbc.NoParameters)
    // the table the payloads aim at is still there
    Jdbc.option(c, sql"select count(*) from jdbc_test")(Jdbc.NoParameters)(_.getLong(1)) shouldBe Some(0L)
  }

  it should "refuse a NUL character, which no SQL string can hold" in {
    a[java.sql.SQLException] should be thrownBy Sql.literal("nul\u0000byte")
  }

  "Sql" should "quote identifiers, doubling their quotes, and qualify table names" in {
    Sql.identifier("""we"ird""") shouldBe """"we""ird""""
    Sql.qualified(None, "journal") shouldBe """"journal""""
    Sql.qualified(Some("s"), "journal") shouldBe """"s"."journal""""
  }

  it should "only take a plain identifier where the DDL writes it unquoted" in {
    Sql.bareIdentifier("j_order_42") shouldBe "j_order_42"
    Sql.bareIdentifier("_Abc$1") shouldBe "_Abc$1"
    List("", "1abc", "a-b", "a b", "a;drop table journal", "a\"b", "a.b", "été").foreach { name =>
      an[IllegalArgumentException] should be thrownBy Sql.bareIdentifier(name)
    }
  }

  it should "keep the type through its interpolator, ++ and join, and refuse a String where it is expected" in {
    val table = Sql.identifier("journal")
    val statement: Sql = sql"select 1 from $table" ++ sql" where " ++ Sql.join(List(sql"a = ?", sql"b = ?"), " and ")
    statement shouldBe """select 1 from "journal" where a = ? and b = ?"""
    assertTypeError("""val persistenceId: String = "p"; val s: Sql = sql"select $persistenceId"""")
    assertTypeError("""val text: Sql = "select 1"""")
    assertTypeError("""val s: Sql = Sql.identifier("a") + Sql.identifier("b")""")
    assertTypeError("""withConnection(c => Jdbc.execute(c, "select 1")(Jdbc.NoParameters))""")
  }
}
