/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres

import com.typesafe.config.ConfigFactory
import org.apache.pekko.persistence.postgres.config.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

abstract class TablesTestSpec extends AnyFlatSpec with Matchers {
  def toColumnName[A](tableName: String)(columnName: String): String = s"$tableName.$columnName"

  val config = ConfigFactory.parseString("""
      |postgres-journal {
      |  class = "org.apache.pekko.persistence.postgres.journal.PostgresAsyncWriteJournal"
      |
      |  tables {
      |    journal {
      |      tableName = "journal"
      |      schemaName = ""
      |      columnNames {
      |        persistenceId = "persistence_id"
      |        sequenceNumber = "sequence_number"
      |        created = "created"
      |        tags = "tags"
      |        message = "message"
      |      }
      |    }
      |
      |    deletedTo {
      |      tableName = "deleted_to"
      |      schemaName = ""
      |      columnNames = {
      |        persistenceId = "persistence_id"
      |        deletedTo = "deleted_to"
      |      }
      |    }
      |  }
      |
      |  serialization = on // alter only when using a custom dao
      |
      |  dao = "org.apache.pekko.persistence.postgres.dao.bytea.FlatJournalDao"
      |
      |  db {
      |    url = "jdbc:postgresql://localhost:5432/docker"
      |    user = "docker"
      |    password = "docker"
      |    maxConnections = 4
      |    minConnections = 4
      |  }
      |}
      |
      |# the pekko-persistence-snapshot-store in use
      |postgres-snapshot-store {
      |  class = "org.apache.pekko.persistence.postgres.snapshot.PostgresSnapshotStore"
      |
      |  tables {
      |    snapshot {
      |      tableName = "snapshot"
      |      schemaName = ""
      |      columnNames {
      |        persistenceId = "persistence_id"
      |        sequenceNumber = "sequence_number"
      |        created = "created"
      |        snapshot = "snapshot"
      |      }
      |    }
      |  }
      |
      |  serialization = on // alter only when using a custom dao
      |
      |  dao = "org.apache.pekko.persistence.postgres.dao.bytea.ByteArraySnapshotDao"
      |
      |  db {
      |    url = "jdbc:postgresql://localhost:5432/docker"
      |    user = "docker"
      |    password = "docker"
      |    maxConnections = 4
      |    minConnections = 4
      |  }
      |}
      |
      |# the pekko-persistence-query provider in use
      |postgres-read-journal {
      |  class = "org.apache.pekko.persistence.postgres.query.PostgresReadJournalProvider"
      |
      |  # New events are retrieved (polled) with this interval.
      |  refresh-interval = "1s"
      |
      |  # How many events to fetch in one query (replay) and keep buffered until they
      |  # are delivered downstreams.
      |  max-buffer-size = "500"
      |
      |  serialization = on // alter only when using a custom dao
      |
      |  dao = "org.apache.pekko.persistence.postgres.dao.bytea.FlatJournalDao"
      |
      |  tables {
      |    journal {
      |      tableName = "journal"
      |      schemaName = ""
      |      columnNames {
      |        persistenceId = "persistence_id"
      |        sequenceNumber = "sequence_number"
      |        created = "created"
      |        tags = "tags"
      |        message = "message"
      |      }
      |    }
      |  }
      |
      |  db {
      |    url = "jdbc:postgresql://localhost:5432/docker"
      |    user = "docker"
      |    password = "docker"
      |    maxConnections = 4
      |    minConnections = 4
      |  }
      |}
    """.stripMargin)

  val journalConfig = new JournalConfig(config.getConfig("postgres-journal"))
  val snapshotConfig = new SnapshotConfig(config.getConfig("postgres-snapshot-store"))
  val readJournalConfig = new ReadJournalConfig(config.getConfig("postgres-read-journal"))
}
