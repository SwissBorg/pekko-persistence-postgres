/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres
package query.dao

import org.apache.pekko.persistence.postgres.config.JournalTableConfiguration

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
  import ReadJournalQueries.*

  private val names = journalTableCfg.columnNames
  private val table = qualifiedName(journalTableCfg.schemaName, journalTableCfg.tableName)
  private val ordering = quote(names.ordering)
  private val persistenceId = quote(names.persistenceId)
  private val sequenceNumber = quote(names.sequenceNumber)
  // The columns of a journal row, in the order of RowCodecs.readJournalRow
  private val rowColumns = List(
    names.ordering,
    names.deleted,
    names.persistenceId,
    names.sequenceNumber,
    names.message,
    names.tags,
    names.metadata
  ).map(quote).mkString(", ")
  // The condition leaving out the logically deleted events, followed by "and", when they are not included
  private val notDeletedAnd = if (includeDeleted) "" else s"${quote(names.deleted)} = false and "

  /** `limit`: the distinct persistence ids. */
  val allPersistenceIdsDistinct: String = {
    val where = if (includeDeleted) "" else s" where ${quote(names.deleted)} = false"
    s"select distinct $persistenceId from $table$where limit ?"
  }

  /** `persistence_id, from sequence number, to sequence number (both inclusive), limit`: the events of a persistence
    * id, by sequence number.
    */
  val messagesQuery: String =
    s"select $rowColumns from $table where $notDeletedAnd$persistenceId = ? and $sequenceNumber >= ? and " +
      s"$sequenceNumber <= ? order by $sequenceNumber limit ?"

  /** `persistence_id, from sequence number, to sequence number (both inclusive), lowest ordering, limit`: as
    * [[messagesQuery]], with a lowest `ordering`: lets the planner skip the partitions of the partitioned layout that
    * only hold lower orderings.
    */
  val messagesMinOrderingBoundedQuery: String =
    s"select $rowColumns from $table where $notDeletedAnd$persistenceId = ? and $sequenceNumber >= ? and " +
      s"$sequenceNumber <= ? and $ordering >= ? order by $sequenceNumber limit ?"

  /** `tag ids (an event must carry all of them), after ordering (exclusive), up to ordering (inclusive)`: the events of
    * a tag in an ordering window, by ordering. Not limited: the read journal bounds the window instead.
    */
  val eventsByTag: String =
    // The ordering window in parentheses, as 0.9.x (Slick) wrote it: Postgres keeps it as a node of its own in the
    // parse tree, so the statement keeps its fingerprint in pg_stat_statements and pganalyze
    s"select $rowColumns from $table where $notDeletedAnd${quote(names.tags)} @> ? and ($ordering > ? and " +
      s"$ordering <= ?) order by $ordering"

  /** `after ordering (exclusive), limit`: the next orderings of the journal, logically deleted events included (for
    * the [[org.apache.pekko.persistence.postgres.query.JournalSequenceActor JournalSequenceActor]]).
    */
  val orderingByOrdering: String = s"select $ordering from $table where $ordering > ? order by $ordering limit ?"

  /** The highest ordering of the journal, NULL when it is empty. */
  val maxOrdering: String = s"select max($ordering) from $table"
}

object ReadJournalQueries {

  /** A quoted SQL identifier, as 0.9.x wrote them. */
  def quote(identifier: String): String = "\"" + identifier.replace("\"", "\"\"") + "\""

  /** The quoted name of a table, with its schema if there is one. */
  def qualifiedName(schemaName: Option[String], tableName: String): String =
    (schemaName.toList :+ tableName).map(quote).mkString(".")
}
