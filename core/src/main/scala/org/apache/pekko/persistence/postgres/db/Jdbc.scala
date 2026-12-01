package org.apache.pekko.persistence.postgres.db

import java.sql.{Connection, PreparedStatement, ResultSet}

/** Runs a statement synchronously on a JDBC connection, without an effect runtime: its SQL text, a function setting its
  * parameters on the prepared statement and, for a query, a function reading the current row of the result set. This
  * is how the plugin runs the statements that are not on a hot path on the connection of a reader thread, and how a
  * custom DAO can run its own:
  * {{{
  * database.readers.run { connection =>
  *   Jdbc.option(connection, "select max(sequence_number) from journal where persistence_id = ?")(
  *     _.setString(1, persistenceId)
  *   )(_.getLong(1))
  * }
  * }}}
  * Every call is one round trip, in the connection's current mode (auto-commit unless the caller opened a transaction).
  * Build the SQL text once and keep it: the driver prepares a statement on the server once the same text ran a few
  * times on a connection. The row functions of the plugin's tables are in [[RowCodecs]]. The hot paths (the journal's
  * INSERT, replay and highest sequence number) set their parameters and read their rows inline instead, see
  * `JournalStatements` and `JournalRowsInsert`.
  */
object Jdbc {

  /** Sets no parameter: for a statement that has none. */
  val NoParameters: PreparedStatement => Unit = _ => ()

  /** Runs a statement that returns no rows (an update), returns the number of rows changed. */
  def execute(connection: Connection, sql: String)(setParameters: PreparedStatement => Unit): Int = {
    val ps = connection.prepareStatement(sql)
    try {
      setParameters(ps)
      ps.executeUpdate()
    } finally ps.close()
  }

  /** Every row of a query, in order, each read by `readRow`. */
  def query[A](connection: Connection, sql: String)(setParameters: PreparedStatement => Unit)(
      readRow: ResultSet => A
  ): Vector[A] = {
    val ps = connection.prepareStatement(sql)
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
  def option[A](connection: Connection, sql: String)(setParameters: PreparedStatement => Unit)(
      readRow: ResultSet => A
  ): Option[A] = {
    val ps = connection.prepareStatement(sql)
    try {
      setParameters(ps)
      val rs = ps.executeQuery()
      try if (rs.next()) Some(readRow(rs)) else None
      finally rs.close()
    } finally ps.close()
  }

  /** `value` as an SQL string literal, for the few statements that cannot take it as a parameter (DDL such as the
    * bounds of a partition): an escape string, `E'...'`, with its quotes and backslashes escaped by the PostgreSQL
    * driver. Postgres reads backslashes as escapes in an escape string whatever `standard_conforming_strings` says, so
    * the literal cannot be broken out of, unlike a plain `'...'` literal with only its quotes doubled, which a
    * backslash breaks out of when `standard_conforming_strings` is off. Fails with an `SQLException` when `value`
    * contains a NUL character, which no SQL string can hold.
    */
  def stringLiteral(value: String): String =
    org.postgresql.core.Utils.escapeLiteral(new java.lang.StringBuilder("E'"), value, false).append('\'').toString
}
