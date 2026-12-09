package org.apache.pekko.persistence.postgres.tag

import com.typesafe.config.ConfigFactory
import org.apache.pekko.persistence.postgres.config.TagsTableConfiguration
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class EventTagQueriesTest extends AnyFlatSpec with Matchers {

  private val queries = new EventTagQueries(new TagsTableConfiguration(ConfigFactory.empty))

  "EventTagQueries" should "create SQL query for selectIdByName" in {
    queries.selectIdByName shouldBe """select "id" from "tags" where "name" = ?"""
  }

  it should "create SQL query for insert" in {
    queries.insert shouldBe """insert into "tags" ("name") values (?) returning "id""""
  }

  it should "create SQL query for findOrInsert" in {
    queries.findOrInsert shouldBe
      """with existing as (select "id" from "tags" where "name" = ?), inserted as (insert into "tags" ("name") select ? where not exists (select 1 from existing) on conflict do nothing returning "id") select "id" from existing union all select "id" from inserted"""
  }

  it should "qualify the table with its schema and quote every identifier" in {
    val custom = new EventTagQueries(new TagsTableConfiguration(ConfigFactory.parseString("""
        |tables.tags {
        |  tableName = "Event Tags"
        |  schemaName = "dev"
        |  columnNames { id = "tagId", name = "tag\"name" }
        |}""".stripMargin)))
    custom.selectIdByName shouldBe "select \"tagId\" from \"dev\".\"Event Tags\" where \"tag\"\"name\" = ?"
  }
}
