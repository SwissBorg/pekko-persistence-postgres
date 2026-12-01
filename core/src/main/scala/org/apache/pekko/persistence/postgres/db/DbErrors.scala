package org.apache.pekko.persistence.postgres.db

import java.sql.SQLException

object DbErrors {

  val PgDuplicateTable: String = "42P07"
  val PgUniqueViolation: String = "23505"

  /** Whether a `CREATE ... IF NOT EXISTS` failed because another session created the same object at the same time. */
  def isAlreadyExists(ex: SQLException): Boolean =
    ex.getSQLState == PgDuplicateTable || ex.getSQLState == PgUniqueViolation

  /** Whether a failure means the connection cannot be trusted any more, rather than that one statement failed: an
    * exception other than an `SQLException`, an `SQLException` without SQL state, or one of class 08 (connection
    * exception) or 57 (operator intervention: the server is shutting down, the backend was terminated).
    */
  def isConnectionFailure(e: Throwable): Boolean = e match {
    case sql: SQLException =>
      val state = sql.getSQLState
      state == null || state.startsWith("08") || state.startsWith("57")
    case _ => true
  }
}
