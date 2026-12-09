package org.apache.pekko.persistence.postgres.db

import java.sql.SQLException

object DbErrors {

  val PgDuplicateTable: String = "42P07"
  val PgUniqueViolation: String = "23505"

  /** A statement cancelled by its `statement_timeout` or by `pg_cancel_backend`. */
  val PgQueryCanceled: String = "57014"

  /** Whether a `CREATE ... IF NOT EXISTS` failed because another session created the same object at the same time. */
  def isAlreadyExists(ex: SQLException): Boolean =
    ex.getSQLState == PgDuplicateTable || ex.getSQLState == PgUniqueViolation

  /** Whether a failure means the connection cannot be trusted any more, rather than that one statement failed: an
    * exception other than an `SQLException`, an `SQLException` without SQL state, or one of class 08 (connection
    * exception) or 57 (operator intervention: the server is shutting down, the backend was terminated), except 57014
    * (query_canceled): a statement timeout or a cancel ends that statement only, and leaves the connection usable.
    */
  def isConnectionFailure(e: Throwable): Boolean = e match {
    case sql: SQLException =>
      val state = sql.getSQLState
      state == null || state.startsWith("08") || (state.startsWith("57") && state != PgQueryCanceled)
    case _ => true
  }

  /** Whether a statement was cancelled by its `statement_timeout` or by `pg_cancel_backend` (SQLSTATE 57014): the
    * connection stays usable, but the next statement may well wait as long, behind the same lock.
    */
  def isQueryCanceled(e: Throwable): Boolean = e match {
    case sql: SQLException => sql.getSQLState == PgQueryCanceled
    case _                 => false
  }

  /** Whether a plugin thread must replace its connection after `e` failed an operation on it: a fatal error, or an
    * `SQLException` that [[isConnectionFailure]] classifies as such. A statement that failed on its own (a unique
    * violation, a serialization error, a bad row) leaves the connection usable, as long as no transaction was left
    * open, which the caller checks.
    */
  def mustReplaceConnection(e: Throwable): Boolean = e match {
    case sql: SQLException => isConnectionFailure(sql)
    case _                 => !scala.util.control.NonFatal(e)
  }
}
