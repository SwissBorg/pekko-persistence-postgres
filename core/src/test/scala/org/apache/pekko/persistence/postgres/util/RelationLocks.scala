package org.apache.pekko.persistence.postgres.util

import org.apache.pekko.persistence.postgres.db.TestDataSources

import java.sql.Connection

/** What the statements on a partitioned journal lock. */
object RelationLocks {

  /** The relation locks (tables, partitions, indexes) a backend holds after `f`, in one transaction: Postgres keeps
    * them until it ends.
    */
  def heldAfter(f: Connection => Unit): Int =
    TestDataSources.withConnection { connection =>
      connection.setAutoCommit(false)
      try {
        f(connection)
        val rs = connection
          .createStatement()
          .executeQuery(
            "select count(*) from pg_locks where pid = pg_backend_pid() and locktype = 'relation' " +
              "and relation <> 'pg_locks'::regclass"
          )
        rs.next()
        rs.getInt(1)
      } finally connection.rollback()
    }

  def journalPartitions: Int =
    TestDataSources.withConnection { connection =>
      val rs = connection
        .createStatement()
        .executeQuery("select count(*) from pg_inherits where inhparent = 'journal'::regclass")
      rs.next()
      rs.getInt(1)
    }
}
