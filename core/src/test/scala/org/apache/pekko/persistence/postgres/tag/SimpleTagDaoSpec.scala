package org.apache.pekko.persistence.postgres.tag

import com.typesafe.config.ConfigFactory
import org.apache.pekko.persistence.postgres.SimpleSpec
import org.apache.pekko.persistence.postgres.config.TagsTableConfiguration
import org.apache.pekko.persistence.postgres.db.{PostgresDatabase, RecordingDataSource, TestDataSources}
import org.scalatest.time.{Millis, Seconds, Span}

import java.util.concurrent.ThreadLocalRandom
import scala.concurrent.{ExecutionContext, Future}

class SimpleTagDaoSpec extends SimpleSpec {
  import TestDataSources.*

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(Span(30, Seconds), Span(20, Millis))

  private lazy val dataSource = new RecordingDataSource(simple())
  private lazy val database =
    PostgresDatabase(
      dataSource,
      ConfigFactory.parseString("db { reader-threads = 4, maxConnections = 8 }"),
      allowShutdown = true,
      () => ()
    )
  lazy val tagTableConfig: TagsTableConfiguration = new TagsTableConfiguration(ConfigFactory.empty)
  private lazy val dao = new SimpleTagDao(database, tagTableConfig)

  override def beforeAll(): Unit = {
    super.beforeAll()
    executeSql(fromClasspathAsString("schema/postgres/plain-schema.sql"))
  }

  override def beforeEach(): Unit = {
    super.beforeEach()
    executeSql("TRUNCATE tags")
  }

  override def afterAll(): Unit = {
    database.close()
    super.afterAll()
  }

  private def tagIds(name: String): List[Long] = queryLongs(s"select id from tags where name = '$name'")

  it should "return id of existing tag" in {
    // given
    val tagName = "predefined"
    executeSql(s"INSERT INTO tags (name) VALUES ('$tagName')")

    // when
    val returnedTagId = dao.find(tagName).futureValue
    // then
    returnedTagId.map(_.toLong) shouldBe tagIds(tagName).headOption
    returnedTagId shouldBe defined
  }

  it should "return None if tag cannot be found" in {
    // given
    val tagName = "non-existing"

    // when
    val returnedTagId = dao.find(tagName).futureValue
    // then
    returnedTagId should not be defined
  }

  it should "return id of created tag" in {
    // given
    val tagName = generateTagName()
    val tagId = dao.insert(tagName).futureValue

    // when
    val returnedTagId = dao.find(tagName).futureValue
    // then
    returnedTagId.value should equal(tagId)
  }

  it should "insert a new tag on findOrInsert, then return its id" in {
    val tagName = generateTagName()
    val tagId = dao.findOrInsert(tagName).futureValue
    dao.find(tagName).futureValue.value shouldBe tagId
    dao.findOrInsert(tagName).futureValue shouldBe tagId
    tagIds(tagName) shouldBe List(tagId.toLong)
  }

  it should "return the id of an existing tag on findOrInsert" in {
    executeSql("INSERT INTO tags (name) VALUES ('existing')")
    dao.findOrInsert("existing").futureValue.toLong shouldBe tagIds("existing").head
    tagIds("existing").size shouldBe 1
  }

  it should "not take a number from the id sequence when findOrInsert finds the tag" in {
    val first = dao.findOrInsert("first").futureValue
    (1 to 5).foreach(_ => dao.findOrInsert("first").futureValue shouldBe first)
    dao.findOrInsert("second").futureValue shouldBe first + 1
  }

  it should "resolve a tag with one statement, outside any transaction, whether it exists or not" in {
    dao.find("warm-up").futureValue
    dataSource.clear()
    dao.findOrInsert("new-tag").futureValue
    dataSource.recorded shouldBe List("prepareStatement")
    dataSource.clear()
    dao.findOrInsert("new-tag").futureValue
    dataSource.recorded shouldBe List("prepareStatement")
  }

  it should "return the id inserted by a concurrent transaction that committed while findOrInsert waited for it" in {
    withConnection { other =>
      other.setAutoCommit(false)
      val st = other.createStatement()
      val otherId =
        try {
          val rs = st.executeQuery("INSERT INTO tags (name) VALUES ('raced') RETURNING id")
          rs.next()
          rs.getInt(1)
        } finally st.close()
      // Waits on the uncommitted row with the same name
      val resolved = dao.findOrInsert("raced")
      Thread.sleep(300)
      resolved.isCompleted shouldBe false
      other.commit()
      resolved.futureValue shouldBe otherId
    }
    tagIds("raced").size shouldBe 1
  }

  it should "insert the tag when a concurrent transaction inserting the same name rolls back" in {
    withConnection { other =>
      other.setAutoCommit(false)
      val st = other.createStatement()
      try st.executeUpdate("INSERT INTO tags (name) VALUES ('rolled-back')")
      finally st.close()
      val resolved = dao.findOrInsert("rolled-back")
      Thread.sleep(300)
      resolved.isCompleted shouldBe false
      other.rollback()
      resolved.futureValue.toLong shouldBe tagIds("rolled-back").head
    }
    tagIds("rolled-back").size shouldBe 1
  }

  it should "give every concurrent caller the same id for a new tag" in {
    implicit val ec: ExecutionContext = ExecutionContext.global
    (1 to 10).foreach { round =>
      val tagName = s"concurrent-$round"
      val ids = Future.sequence((1 to 8).map(_ => dao.findOrInsert(tagName))).futureValue
      ids.distinct should have size 1
      tagIds(tagName) shouldBe List(ids.head.toLong)
    }
  }

  it should "quote the configured schema, table and column names" in {
    executeSql(
      """DROP SCHEMA IF EXISTS "Tag Schema" CASCADE;
        |CREATE SCHEMA "Tag Schema";
        |CREATE TABLE "Tag Schema"."Event Tags" ("Tag Id" BIGSERIAL PRIMARY KEY, "Tag Name" TEXT NOT NULL UNIQUE);""".stripMargin
    )
    val customDao = new SimpleTagDao(
      database,
      new TagsTableConfiguration(ConfigFactory.parseString("""
          |tables.tags {
          |  tableName = "Event Tags"
          |  schemaName = "Tag Schema"
          |  columnNames { id = "Tag Id", name = "Tag Name" }
          |}""".stripMargin))
    )
    try {
      val id = customDao.findOrInsert("custom").futureValue
      customDao.find("custom").futureValue.value shouldBe id
      customDao.insert("other").futureValue should not be id
      customDao.findOrInsert("other").futureValue should not be id
    } finally executeSql("""DROP SCHEMA "Tag Schema" CASCADE""")
  }

  it should "work with a tags table without a unique index on the name" in {
    executeSql("""DROP TABLE IF EXISTS tags_without_index;
        |CREATE TABLE tags_without_index (id BIGSERIAL PRIMARY KEY, name TEXT NOT NULL);""".stripMargin)
    val customDao = new SimpleTagDao(
      database,
      new TagsTableConfiguration(ConfigFactory.parseString("tables.tags.tableName = tags_without_index"))
    )
    try {
      val id = customDao.findOrInsert("tag").futureValue
      customDao.findOrInsert("tag").futureValue shouldBe id
      customDao.find("tag").futureValue.value shouldBe id
      queryLongs("select count(*) from tags_without_index") shouldBe List(1L)
    } finally executeSql("DROP TABLE tags_without_index")
  }

  private def generateTagName()(implicit position: org.scalactic.source.Position): String =
    s"dao-spec-${position.lineNumber}-${ThreadLocalRandom.current().nextInt()}"
}
