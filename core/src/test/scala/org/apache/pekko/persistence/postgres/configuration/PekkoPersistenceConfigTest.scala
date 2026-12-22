/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.configuration

import com.typesafe.config.{Config, ConfigFactory}
import org.apache.pekko.persistence.postgres.config.*
import org.apache.pekko.persistence.postgres.db.DatabaseSettings
import org.scalatest.OptionValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

class PekkoPersistenceConfigTest extends AnyFlatSpec with Matchers with OptionValues {
  val config: Config = ConfigFactory.parseString("""
      |postgres-journal {
      |  class = "org.apache.pekko.persistence.postgres.journal.PostgresAsyncWriteJournal"
      |
      |  tables {
      |    journal {
      |      partitions {
      |        size = 12345
      |        prefix = "c"
      |      }
      |      tableName = "journal"
      |      schemaName = ""
      |      columnNames {
      |        ordering = "ordering"
      |        persistenceId = "persistence_id"
      |        sequenceNumber = "sequence_number"
      |        deleted = "deleted"
      |        tags = "tags"
      |        message = "message"
      |      }
      |    }
      |
      |    tags {
      |      tableName = "tag_id_mappings"
      |      schemaName = "staging"
      |      columnNames {
      |        id = "tagId"
      |        name = "label"
      |      }
      |    }
      |  }
      |
      |  dao = "org.apache.pekko.persistence.postgres.journal.dao.FlatJournalDao"
      |
      |  logicalDelete = true
      |
      |  tags {
      |    cacheTtl = 30 minutes
      |    insertionRetryAttempts = 3
      |  }
      |
      |  db {
      |    url = "jdbc:postgresql://localhost:5432/docker"
      |    user = "docker"
      |    password = "docker"
      |    maxConnections = 4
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
      |  dao = "org.apache.pekko.persistence.postgres.snapshot.dao.ByteArraySnapshotDao"
      |
      |  db {
      |    url = "jdbc:postgresql://localhost:5432/docker"
      |    user = "docker"
      |    password = "docker"
      |    maxConnections = 5
      |  }
      |}
      |
      |# the pekko-persistence-query provider in use
      |postgres-read-journal {
      |  class = "org.apache.pekko.persistence.postgres.query.PostgresReadJournalProvider"
      |
      |  # New events are retrieved (polled) with this interval.
      |  refresh-interval = "300ms"
      |
      |  # How many events to fetch in one query (replay) and keep buffered until they
      |  # are delivered downstreams.
      |  max-buffer-size = "10"
      |
      |  dao = "org.apache.pekko.persistence.postgres.query.dao.FlatReadJournalDao"
      |
      |  tags {
      |    cacheTtl = 12 hours
      |  }
      |
      |  tables {
      |    journal {
      |      tableName = "journal"
      |      schemaName = ""
      |      columnNames {
      |        ordering = "ordering"
      |        persistenceId = "persistence_id"
      |        sequenceNumber = "sequence_number"
      |        created = "created"
      |        tags = "tags"
      |        message = "message"
      |      }
      |    }
      |    tags {
      |      tableName = "tag_id_mappings"
      |      schemaName = "staging"
      |      columnNames {
      |        id = "tagId"
      |        name = "label"
      |      }
      |    }
      |  }
      |
      |  db {
      |    url = "jdbc:postgresql://localhost:5432/docker"
      |    user = "docker"
      |    password = "docker"
      |    maxConnections = 6
      |  }
      |}
    """.stripMargin)

  "empty config" should "parse JournalConfig" in {
    val cfg = new JournalConfig(ConfigFactory.empty)
    val databaseSettings = DatabaseSettings(ConfigFactory.empty)
    databaseSettings.url shouldBe None
    databaseSettings.jndiName shouldBe None
    databaseSettings.jndiDbName shouldBe None
    databaseSettings.maxConnections shouldBe 20

    cfg.pluginConfig.dao shouldBe "org.apache.pekko.persistence.postgres.journal.dao.FlatJournalDao"

    cfg.journalTableConfiguration.tableName shouldBe "journal"
    cfg.journalTableConfiguration.schemaName shouldBe None

    cfg.journalTableConfiguration.columnNames.ordering shouldBe "ordering"
    cfg.journalTableConfiguration.columnNames.created shouldBe "created"
    cfg.journalTableConfiguration.columnNames.message shouldBe "message"
    cfg.journalTableConfiguration.columnNames.persistenceId shouldBe "persistence_id"
    cfg.journalTableConfiguration.columnNames.sequenceNumber shouldBe "sequence_number"
    cfg.journalTableConfiguration.columnNames.tags shouldBe "tags"

    cfg.daoConfig.logicalDelete shouldBe true
    cfg.daoConfig.replayPartitionWindows shouldBe Vector(2, 16)

    cfg.tagsConfig.cacheTtl should equal(1.hour)
    cfg.tagsConfig.insertionRetryAttempts shouldBe 1

    cfg.tagsTableConfiguration.tableName shouldBe "tags"
    cfg.tagsTableConfiguration.schemaName should not be defined
    cfg.tagsTableConfiguration.columnNames.id shouldBe "id"
    cfg.tagsTableConfiguration.columnNames.name shouldBe "name"
  }

  it should "parse the replay partition windows, and refuse windows that are not positive and increasing" in {
    def windows(value: String) =
      new JournalConfig(ConfigFactory.parseString(s"replayPartitionWindows = $value")).daoConfig.replayPartitionWindows
    windows("[1, 4, 32]") shouldBe Vector(1, 4, 32)
    windows("[]") shouldBe Vector.empty
    an[IllegalArgumentException] should be thrownBy windows("[0, 4]")
    an[IllegalArgumentException] should be thrownBy windows("[4, 4]")
    // set to nothing, not absent: no windows
    windows("null") shouldBe Vector.empty
    new JournalConfig(ConfigFactory.empty).daoConfig.replayPartitionWindows shouldBe Vector(2, 16)
    an[IllegalArgumentException] should be thrownBy windows("[8, 2]")
  }

  it should "parse the read journal's partition windows, and refuse windows that are not positive and increasing" in {
    def windows(value: String) =
      new ReadJournalConfig(ConfigFactory.parseString(s"partition-windows = $value")).partitionWindows
    windows("[1, 4, 32]") shouldBe Vector(1, 4, 32)
    windows("[]") shouldBe Vector.empty
    windows("null") shouldBe Vector.empty
    new ReadJournalConfig(ConfigFactory.empty).partitionWindows shouldBe Vector(2, 16)
    an[IllegalArgumentException] should be thrownBy windows("[0, 4]")
    an[IllegalArgumentException] should be thrownBy windows("[8, 2]")
  }

  it should "take the read journal's partition size from its write plugin when it sets none" in {
    val system = ConfigFactory
      .parseString("""
          |my-journal.tables.journal.partitions.size = 5000
          |postgres-read-journal.write-plugin = my-journal
          |""".stripMargin)
      .withFallback(ConfigFactory.load())
    def partitionSize(readJournal: Config, writePluginId: String = "my-journal") =
      new ReadJournalConfig(
        ReadJournalConfig.withWritePluginPartitionSize(readJournal, system, writePluginId)
      ).partitionsConfig.size
    // the write plugin named, not postgres-journal
    partitionSize(system.getConfig("postgres-read-journal")) shouldBe 5000
    // its own size first
    partitionSize(
      ConfigFactory
        .parseString("tables.journal.partitions.size = 300")
        .withFallback(system.getConfig("postgres-read-journal"))
    ) shouldBe 300
    // a write plugin without the key: the default
    partitionSize(system.getConfig("postgres-read-journal"), "unknown-journal") shouldBe 10000000
  }

  it should "take the read journal's partition size from the default journal when its write plugin is empty" in {
    val readJournal = ConfigFactory.parseString("""write-plugin = "" """)
    def partitionSize(system: String) =
      new ReadJournalConfig(
        ReadJournalConfig.withWritePluginPartitionSize(readJournal, ConfigFactory.parseString(system), "")
      ).partitionsConfig.size
    // as Pekko resolves an empty plugin id for the event adapters
    partitionSize("""
        |pekko.persistence.journal.plugin = my-journal
        |my-journal.tables.journal.partitions.size = 5000
        |""".stripMargin) shouldBe 5000
    // no default journal either: the default size
    partitionSize("""pekko.persistence.journal.plugin = "" """) shouldBe 10000000
    partitionSize("") shouldBe 10000000
  }

  it should "take the read journal's partition size from a write plugin in its own config first" in {
    val system = ConfigFactory.parseString("""
        |my-journal.tables.journal.partitions.size = 5000
        |""".stripMargin)
    def partitionSize(readJournal: String, writePluginId: String) =
      new ReadJournalConfig(
        ReadJournalConfig.withWritePluginPartitionSize(ConfigFactory.parseString(readJournal), system, writePluginId)
      ).partitionsConfig.size
    // as Pekko resolves the write plugin for the event adapters: a journal configured at runtime is only there
    partitionSize("runtime-journal.tables.journal.partitions.size = 700", "runtime-journal") shouldBe 700
    partitionSize("my-journal.tables.journal.partitions.size = 700", "my-journal") shouldBe 700
    // there without a size: the ActorSystem's
    partitionSize("my-journal.dao = some-dao", "my-journal") shouldBe 5000
  }

  it should "parse SnapshotConfig" in {
    val cfg = new SnapshotConfig(ConfigFactory.empty)
    val databaseSettings = DatabaseSettings(ConfigFactory.empty)
    databaseSettings.url shouldBe None
    databaseSettings.jndiName shouldBe None
    databaseSettings.jndiDbName shouldBe None
    databaseSettings.maxConnections shouldBe 20

    cfg.pluginConfig.dao shouldBe "org.apache.pekko.persistence.postgres.snapshot.dao.ByteArraySnapshotDao"

    cfg.snapshotTableConfiguration.tableName shouldBe "snapshot"
    cfg.snapshotTableConfiguration.schemaName shouldBe None

    cfg.snapshotTableConfiguration.columnNames.persistenceId shouldBe "persistence_id"
    cfg.snapshotTableConfiguration.columnNames.created shouldBe "created"
    cfg.snapshotTableConfiguration.columnNames.sequenceNumber shouldBe "sequence_number"
    cfg.snapshotTableConfiguration.columnNames.snapshot shouldBe "snapshot"
  }

  it should "parse ReadJournalConfig" in {
    val cfg = new ReadJournalConfig(ConfigFactory.empty)
    val databaseSettings = DatabaseSettings(ConfigFactory.empty)
    databaseSettings.url shouldBe None
    databaseSettings.jndiName shouldBe None
    databaseSettings.jndiDbName shouldBe None
    databaseSettings.maxConnections shouldBe 20

    cfg.pluginConfig.dao shouldBe "org.apache.pekko.persistence.postgres.query.dao.FlatReadJournalDao"
    cfg.refreshInterval shouldBe 1.second
    cfg.maxBufferSize shouldBe 500
    cfg.partitionWindows shouldBe Vector(2, 16)
    cfg.partitionsConfig.size shouldBe 10000000

    cfg.journalTableConfiguration.tableName shouldBe "journal"
    cfg.journalTableConfiguration.schemaName shouldBe None

    cfg.journalTableConfiguration.columnNames.ordering shouldBe "ordering"
    cfg.journalTableConfiguration.columnNames.created shouldBe "created"
    cfg.journalTableConfiguration.columnNames.message shouldBe "message"
    cfg.journalTableConfiguration.columnNames.persistenceId shouldBe "persistence_id"
    cfg.journalTableConfiguration.columnNames.sequenceNumber shouldBe "sequence_number"
    cfg.journalTableConfiguration.columnNames.tags shouldBe "tags"

    cfg.tagsConfig.cacheTtl should equal(1.hour)
    cfg.tagsConfig.insertionRetryAttempts shouldBe 1

    cfg.tagsTableConfiguration.tableName shouldBe "tags"
    cfg.tagsTableConfiguration.schemaName should not be defined
    cfg.tagsTableConfiguration.columnNames.id shouldBe "id"
    cfg.tagsTableConfiguration.columnNames.name shouldBe "name"
  }

  "full config" should "parse JournalConfig" in {
    val cfg = new JournalConfig(config.getConfig("postgres-journal"))
    val databaseSettings = DatabaseSettings(config.getConfig("postgres-journal"))
    databaseSettings.url shouldBe Some("jdbc:postgresql://localhost:5432/docker")
    databaseSettings.jndiName shouldBe None
    databaseSettings.maxConnections shouldBe 4

    cfg.pluginConfig.dao shouldBe "org.apache.pekko.persistence.postgres.journal.dao.FlatJournalDao"

    cfg.journalTableConfiguration.tableName shouldBe "journal"
    cfg.journalTableConfiguration.schemaName shouldBe None

    cfg.journalTableConfiguration.columnNames.ordering shouldBe "ordering"
    cfg.journalTableConfiguration.columnNames.created shouldBe "created"
    cfg.journalTableConfiguration.columnNames.message shouldBe "message"
    cfg.journalTableConfiguration.columnNames.persistenceId shouldBe "persistence_id"
    cfg.journalTableConfiguration.columnNames.sequenceNumber shouldBe "sequence_number"
    cfg.journalTableConfiguration.columnNames.tags shouldBe "tags"

    cfg.tagsConfig.cacheTtl should equal(30.minutes)
    cfg.tagsConfig.insertionRetryAttempts shouldBe 3

    cfg.tagsTableConfiguration.tableName shouldBe "tag_id_mappings"
    cfg.tagsTableConfiguration.schemaName.value shouldBe "staging"
    cfg.tagsTableConfiguration.columnNames.id shouldBe "tagId"
    cfg.tagsTableConfiguration.columnNames.name shouldBe "label"

    cfg.partitionsConfig.prefix shouldBe "c"
    cfg.partitionsConfig.size shouldBe 12345
  }

  it should "parse SnapshotConfig" in {
    val cfg = new SnapshotConfig(config.getConfig("postgres-snapshot-store"))
    val databaseSettings = DatabaseSettings(config.getConfig("postgres-snapshot-store"))
    databaseSettings.url shouldBe Some("jdbc:postgresql://localhost:5432/docker")
    databaseSettings.jndiName shouldBe None
    databaseSettings.maxConnections shouldBe 5

    cfg.pluginConfig.dao shouldBe "org.apache.pekko.persistence.postgres.snapshot.dao.ByteArraySnapshotDao"

    cfg.snapshotTableConfiguration.tableName shouldBe "snapshot"
    cfg.snapshotTableConfiguration.schemaName shouldBe None

    cfg.snapshotTableConfiguration.columnNames.persistenceId shouldBe "persistence_id"
    cfg.snapshotTableConfiguration.columnNames.created shouldBe "created"
    cfg.snapshotTableConfiguration.columnNames.sequenceNumber shouldBe "sequence_number"
    cfg.snapshotTableConfiguration.columnNames.snapshot shouldBe "snapshot"
  }

  it should "parse ReadJournalConfig" in {
    val cfg = new ReadJournalConfig(config.getConfig("postgres-read-journal"))
    val databaseSettings = DatabaseSettings(config.getConfig("postgres-read-journal"))
    databaseSettings.url shouldBe Some("jdbc:postgresql://localhost:5432/docker")
    databaseSettings.jndiName shouldBe None
    databaseSettings.maxConnections shouldBe 6

    cfg.pluginConfig.dao shouldBe "org.apache.pekko.persistence.postgres.query.dao.FlatReadJournalDao"
    cfg.refreshInterval shouldBe 300.millis
    cfg.maxBufferSize shouldBe 10

    cfg.journalTableConfiguration.tableName shouldBe "journal"
    cfg.journalTableConfiguration.schemaName shouldBe None

    cfg.journalTableConfiguration.columnNames.ordering shouldBe "ordering"
    cfg.journalTableConfiguration.columnNames.created shouldBe "created"
    cfg.journalTableConfiguration.columnNames.message shouldBe "message"
    cfg.journalTableConfiguration.columnNames.persistenceId shouldBe "persistence_id"
    cfg.journalTableConfiguration.columnNames.sequenceNumber shouldBe "sequence_number"
    cfg.journalTableConfiguration.columnNames.tags shouldBe "tags"

    cfg.tagsConfig.cacheTtl should equal(12.hours)
    cfg.tagsConfig.insertionRetryAttempts shouldBe 1

    cfg.tagsTableConfiguration.tableName shouldBe "tag_id_mappings"
    cfg.tagsTableConfiguration.schemaName.value shouldBe "staging"
    cfg.tagsTableConfiguration.columnNames.id shouldBe "tagId"
    cfg.tagsTableConfiguration.columnNames.name shouldBe "label"
  }
}
