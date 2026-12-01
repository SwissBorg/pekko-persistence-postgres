package org.apache.pekko.persistence.postgres.tag

import org.apache.pekko.persistence.postgres.config.TagsTableConfiguration

/** The statements of the tags table, as SQL texts built once from its configuration. Each one is a single statement,
  * run in auto-commit mode: one round trip, no transaction. [[SimpleTagDao]] runs them with plain JDBC, setting the
  * parameters each documents and reading the tag id from the first column.
  */
class EventTagQueries(val tagsTableCfg: TagsTableConfiguration) {
  import EventTagQueries.*

  private val table: String = (tagsTableCfg.schemaName.toList :+ tagsTableCfg.tableName).map(quote).mkString(".")
  private val id = quote(tagsTableCfg.columnNames.id)
  private val name = quote(tagsTableCfg.columnNames.name)

  /** `name`: the id of the tag with a name. */
  val selectIdByName: String = s"select $id from $table where $name = ?"

  /** `name`: inserts a tag, returns its id. */
  val insert: String = s"insert into $table ($name) values (?) returning $id"

  /** `name, name`: the id of a tag, inserted first if no row has its name: one statement, so one round trip whether the
    * tag exists or not.
    *
    * The insert runs only when the select finds nothing, so a lookup of an existing tag does not take a number from the
    * id sequence. When a concurrent statement inserts the same name first, `on conflict do nothing` waits for it and
    * skips the row, and the statement returns no row (its snapshot predates the other insert): the name is then found
    * by [[selectIdByName]]. Without a unique index on the name, two concurrent inserts both succeed, as the separate
    * find and insert always did.
    */
  val findOrInsert: String =
    s"with existing as (select $id from $table where $name = ?), " +
      s"inserted as (insert into $table ($name) select ? where not exists (select 1 from existing) " +
      s"on conflict do nothing returning $id) " +
      s"select $id from existing union all select $id from inserted"
}

object EventTagQueries {
  private def quote(identifier: String): String = "\"" + identifier.replace("\"", "\"\"") + "\""
}
