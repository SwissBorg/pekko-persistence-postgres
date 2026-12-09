package org.apache.pekko.persistence.postgres.db

import java.sql.{Connection, PreparedStatement, ResultSet, Statement}

/** Runs a statement synchronously on a JDBC connection, without an effect runtime: its SQL text (an [[Sql]]), a
  * function setting its parameters on the prepared statement and, for a query, a function reading the current row of
  * the result set. This is how the plugin runs the statements that are not on a hot path on the connection of a reader
  * thread, and how a custom DAO can run its own:
  * {{{
  * import Sql.sql
  * val highest = sql"select max(sequence_number) from ${Sql.identifier(table)} where persistence_id = ?"
  * database.readers.run { connection =>
  *   Jdbc.option(connection, highest)(_.setString(1, persistenceId))(_.getLong(1))
  * }
  * }}}
  * Every call is one round trip, in the connection's current mode (auto-commit unless the caller opened a transaction).
  * Build the SQL text once and keep it: the driver prepares a statement on the server once the same text ran a few
  * times on a connection. The row functions of the plugin's tables are in [[RowCodecs]]. The hot paths (the journal's
  * INSERT, replay and highest sequence number) set their parameters and read their rows inline instead, see
  * `JournalStatements` and `JournalRowsInsert`.
  */
object Jdbc {

  /** Prepares `sql` on `connection`. With [[executeText]], the only place the plugin hands a statement's text to JDBC,
    * which takes any `String`: a test checks that no other code of the plugin does, so that every text is an [[Sql]].
    */
  def prepare(connection: Connection, sql: Sql): PreparedStatement = connection.prepareStatement(sql)

  /** Runs `sql`, one statement or several, without parameters (the partitions' DDL), on `statement`. */
  def executeText(statement: Statement, sql: Sql): Unit = statement.execute(sql): Unit

  /** Sets no parameter: for a statement that has none. */
  val NoParameters: PreparedStatement => Unit = _ => ()

  /** Runs a statement that returns no rows (an update), returns the number of rows changed. */
  def execute(connection: Connection, sql: Sql)(setParameters: PreparedStatement => Unit): Int = {
    val ps = prepare(connection, sql)
    try {
      setParameters(ps)
      ps.executeUpdate()
    } finally ps.close()
  }

  /** Every row of a query, in order, each read by `readRow`. */
  def query[A](connection: Connection, sql: Sql)(setParameters: PreparedStatement => Unit)(
      readRow: ResultSet => A
  ): Vector[A] = {
    val ps = prepare(connection, sql)
    try {
      setParameters(ps)
      val rs = ps.executeQuery()
      try {
        val rows = Vector.newBuilder[A]
        while (rs.next()) rows += readRow(rs)
        rows.result()
      } finally rs.close()
    } finally ps.close()
  }

  /** The first row of a query, read by `readRow`, if there is one. */
  def option[A](connection: Connection, sql: Sql)(setParameters: PreparedStatement => Unit)(
      readRow: ResultSet => A
  ): Option[A] = {
    val ps = prepare(connection, sql)
    try {
      setParameters(ps)
      val rs = ps.executeQuery()
      try if (rs.next()) Some(readRow(rs)) else None
      finally rs.close()
    } finally ps.close()
  }
}
