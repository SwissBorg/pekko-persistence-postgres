/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres
package query.dao

import org.apache.pekko.persistence.postgres.config.JournalTableConfiguration
import org.apache.pekko.persistence.postgres.db.Sql
import org.apache.pekko.persistence.postgres.db.Sql.{++, identifier as quote, qualified, sql}

/** The read journal's queries on the journal table, as SQL texts built once from the table configuration.
  *
  * The read journal runs each one on the connection of a reader thread with plain JDBC (see
  * [[org.apache.pekko.persistence.postgres.db.Jdbc]]), setting the parameters each documents in its order: one round
  * trip per query, in auto-commit mode (no transaction around a single statement). The journal rows are read with
  * [[org.apache.pekko.persistence.postgres.db.RowCodecs.readJournalRow]]. The JDBC driver prepares a statement on the
  * server once the same text ran a few times on a connection, which is why the text of a query never changes from one
  * call to the next.
  *
  * @param includeDeleted
  *   whether the queries of events and persistence ids return the logically deleted events
  */
class ReadJournalQueries(journalTableCfg: JournalTableConfiguration, includeDeleted: Boolean) {
  private val names = journalTableCfg.columnNames
  private val table = qualified(journalTableCfg.schemaName, journalTableCfg.tableName)
  private val ordering = quote(names.ordering)
  private val persistenceId = quote(names.persistenceId)
  private val sequenceNumber = quote(names.sequenceNumber)
  // The columns of a journal row, in the order of RowCodecs.readJournalRow
  private val rowColumns = Sql.join(
    List(
      names.ordering,
      names.deleted,
      names.persistenceId,
      names.sequenceNumber,
      names.message,
      names.tags,
      names.metadata
    ).map(quote),
    ", "
  )
  // The condition leaving out the logically deleted events, followed by "and", when they are not included
  private val notDeletedAnd: Sql = if (includeDeleted) sql"" else sql"${quote(names.deleted)} = false and "

  /** `limit`: the distinct persistence ids. */
  val allPersistenceIdsDistinct: Sql = {
    val where: Sql = if (includeDeleted) sql"" else sql" where ${quote(names.deleted)} = false"
    sql"select distinct $persistenceId from $table$where limit ?"
  }

  /** `persistence_id, from sequence number, to sequence number (both inclusive), limit`: the events of a persistence
    * id, by sequence number.
    */
  val messagesQuery: Sql =
    sql"select $rowColumns from $table where $notDeletedAnd$persistenceId = ? and $sequenceNumber >= ? and " ++
      sql"$sequenceNumber <= ? order by $sequenceNumber limit ?"

  /** `persistence_id, from sequence number, to sequence number (both inclusive), lowest ordering, limit`: as
    * [[messagesQuery]], with a lowest `ordering`: lets the planner skip the partitions of the partitioned layout that
    * only hold lower orderings.
    */
  val messagesMinOrderingBoundedQuery: Sql =
    sql"select $rowColumns from $table where $notDeletedAnd$persistenceId = ? and $sequenceNumber >= ? and " ++
      sql"$sequenceNumber <= ? and $ordering >= ? order by $sequenceNumber limit ?"

  /** `persistence_id, from sequence number, to sequence number (both inclusive), lowest ordering, highest ordering,
    * limit`: [[messagesQuery]] with `ordering` bounded to a window of the partitions of the persistence id's last
    * events, computed from its journal metadata row (see [[PartitionedReadJournalDao]]). The bounds are parameters, as
    * the journal's replays bind them: Postgres knows them when it plans the statement, so that the plan leaves out the
    * partitions outside the window and the statement opens and locks only those in it, however old the persistence id.
    * Bounds computed in the statement, from the journal metadata row, would only be known as it runs: Postgres would
    * open and lock every partition of the journal and its indexes first.
    */
  val messagesInWindowQuery: Sql =
    sql"select $rowColumns from $table where $notDeletedAnd$persistenceId = ? and $sequenceNumber >= ? and " ++
      sql"$sequenceNumber <= ? and $ordering >= ? and $ordering <= ? order by $sequenceNumber limit ?"

  /** `tag ids (an event must carry all of them), after ordering (exclusive), up to ordering (inclusive)`: the events of
    * a tag in an ordering window, by ordering. Not limited: the read journal bounds the window instead.
    */
  val eventsByTag: Sql =
    // The ordering window in parentheses, as 0.9.x (Slick) wrote it: Postgres keeps it as a node of its own in the
    // parse tree, so the statement keeps its fingerprint in pg_stat_statements and pganalyze
    sql"select $rowColumns from $table where $notDeletedAnd${quote(names.tags)} @> ? and ($ordering > ? and " ++
      sql"$ordering <= ?) order by $ordering"

  /** `after ordering (exclusive), limit`: the next orderings of the journal, logically deleted events included (for the
    * [[org.apache.pekko.persistence.postgres.query.JournalSequenceActor JournalSequenceActor]]).
    */
  val orderingByOrdering: Sql = sql"select $ordering from $table where $ordering > ? order by $ordering limit ?"

  /** The highest ordering of the journal, NULL when it is empty. */
  val maxOrdering: Sql = sql"select max($ordering) from $table"
}
