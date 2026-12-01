package org.apache.pekko.persistence.postgres.db

import io.circe.Json
import io.circe.parser.parse
import org.apache.pekko.persistence.postgres.JournalRow
import org.apache.pekko.persistence.postgres.snapshot.dao.SnapshotRow
import org.postgresql.util.PGobject

import java.sql.{PreparedStatement, ResultSet}

/** How the plugin's column and row types are set as statement parameters and read from result sets, in one place, so
  * that every statement encodes and decodes rows the same way, and the same way as 0.9.x did (other
  * services read these tables):
  *   - `metadata` is `jsonb`, written as a `PGobject` holding the compact JSON text and read back with circe; a SQL
  *     NULL reads as `Json.Null`;
  *   - `tags` is `int[]`, written as an `int[]` parameter (the driver binds it as an `int4[]` array) and read as
  *     `List[Int]`; a SQL NULL reads as `Nil`;
  *   - `message` and `snapshot` are `bytea`.
  *
  * The setters take the index of their first parameter (JDBC's indexes start at 1); the row readers read the current
  * row of a result set whose columns are in the order they document, from the first column, and do not move it.
  */
object RowCodecs {

  /** Sets a `jsonb` parameter: the compact JSON text in a `PGobject` of type `jsonb`. */
  def setJson(ps: PreparedStatement, index: Int, json: Json): Unit = {
    val pg = new PGobject
    pg.setType("jsonb")
    pg.setValue(json.noSpaces)
    ps.setObject(index, pg)
  }

  /** Reads a `jsonb` column; a SQL NULL reads as `Json.Null`. */
  def getJson(rs: ResultSet, index: Int): Json = {
    val text = rs.getString(index)
    if (text eq null) Json.Null
    else
      parse(text) match {
        case Right(json)   => json
        case Left(failure) => throw new IllegalArgumentException(s"Invalid JSON in column $index", failure)
      }
  }

  /** Sets an `int[]` parameter. The driver binds a Java `int[]` as an `int4[]` array, in binary, without the boxing and
    * the `java.sql.Array` that `createArrayOf` would cost.
    */
  def setTags(ps: PreparedStatement, index: Int, tags: List[Int]): Unit = {
    val ids = new Array[Int](tags.size)
    var rest = tags
    var i = 0
    while (rest.nonEmpty) {
      ids(i) = rest.head
      rest = rest.tail
      i += 1
    }
    ps.setObject(index, ids)
  }

  /** Reads an `int[]` column; a SQL NULL reads as `Nil`. */
  def getTags(rs: ResultSet, index: Int): List[Int] = {
    val array = rs.getArray(index)
    if (array eq null) Nil
    else
      array.getArray match {
        // What the PostgreSQL driver returns for an int4[]
        case boxed: Array[Integer] =>
          var tags: List[Int] = Nil
          var i = boxed.length - 1
          while (i >= 0) {
            tags = boxed(i).intValue :: tags
            i -= 1
          }
          tags
        case ints: Array[Int] => ints.toList
        case other            =>
          throw new IllegalArgumentException(s"Expected an int[] in column $index, got ${other.getClass.getName}")
      }
  }

  /** A journal row as `select ordering, deleted, persistence_id, sequence_number, message, tags, metadata` returns
    * it.
    */
  val readJournalRow: ResultSet => JournalRow = rs =>
    JournalRow(
      rs.getLong(1),
      rs.getBoolean(2),
      rs.getString(3),
      rs.getLong(4),
      rs.getBytes(5),
      getTags(rs, 6),
      getJson(rs, 7)
    )

  /** Sets the columns of a journal row the database does not fill itself, from `index` on, in this order:
    * `deleted, persistence_id, sequence_number, message, tags, metadata`. The plain and nested-partitions layouts leave
    * `ordering` to the column's sequence.
    */
  def setJournalRowColumns(ps: PreparedStatement, index: Int, row: JournalRow): Unit = {
    ps.setBoolean(index, row.deleted)
    ps.setString(index + 1, row.persistenceId)
    ps.setLong(index + 2, row.sequenceNumber)
    ps.setBytes(index + 3, row.message)
    setTags(ps, index + 4, row.tags)
    setJson(ps, index + 5, row.metadata)
  }

  /** A snapshot row as `select persistence_id, sequence_number, created, snapshot, metadata` returns it. */
  val readSnapshotRow: ResultSet => SnapshotRow = rs =>
    SnapshotRow(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getBytes(4), getJson(rs, 5))

  /** Sets the columns of a snapshot row from `index` on, in this order:
    * `persistence_id, sequence_number, created, snapshot, metadata`.
    */
  def setSnapshotRow(ps: PreparedStatement, index: Int, row: SnapshotRow): Unit = {
    ps.setString(index, row.persistenceId)
    ps.setLong(index + 1, row.sequenceNumber)
    ps.setLong(index + 2, row.created)
    ps.setBytes(index + 3, row.snapshot)
    setJson(ps, index + 4, row.metadata)
  }
}
