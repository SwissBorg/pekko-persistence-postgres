/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.config

import com.typesafe.config.Config
import org.apache.pekko.persistence.postgres.util.ConfigOps.*

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

object ConfigKeys {
  val useSharedDb = "use-shared-db"
  val useJournalMetadata = "use-journal-metadata"
}

class JournalTableColumnNames(config: Config) {
  private val cfg = config.asConfig("tables.journal.columnNames")
  val ordering: String = cfg.as[String]("ordering", "ordering")
  val deleted: String = cfg.as[String]("deleted", "deleted")
  val persistenceId: String = cfg.as[String]("persistenceId", "persistence_id")
  val sequenceNumber: String = cfg.as[String]("sequenceNumber", "sequence_number")
  val created: String = cfg.as[String]("created", "created")
  val tags: String = cfg.as[String]("tags", "tags")
  val message: String = cfg.as[String]("message", "message")
  val metadata: String = cfg.as[String]("metadata", "metadata")
  override def toString: String =
    s"JournalTableColumnNames($persistenceId,$sequenceNumber,$created,$tags,$message,$metadata)"
}

class JournalPartitionsConfiguration(config: Config) {
  private val cfg = config.asConfig("tables.journal.partitions")
  val size: Int = cfg.asInt("size", 10000000)
  val prefix: String = cfg.asString("prefix", "j")
  override def toString: String = s"JournalPartitionsConfiguration($size, $prefix)"
}

class JournalTableConfiguration(config: Config) {
  private val cfg = config.asConfig("tables.journal")
  val tableName: String = cfg.as[String]("tableName", "journal")
  val schemaName: Option[String] = cfg.as[String]("schemaName").trim
  val columnNames: JournalTableColumnNames = new JournalTableColumnNames(config)
  override def toString: String = s"JournalTableConfiguration($tableName,$schemaName,$columnNames)"
}

class JournalMetadataTableColumnNames(config: Config) {
  private val cfg = config.asConfig("tables.journalMetadata.columnNames")
  val id: String = cfg.as[String]("id", "id")
  val persistenceId: String = cfg.as[String]("persistenceId", "persistence_id")
  val maxSequenceNumber: String = cfg.as[String]("maxSequenceNumber", "max_sequence_number")
  val maxOrdering: String = cfg.as[String]("maxOrdering", "max_ordering")
  val minOrdering: String = cfg.as[String]("minOrdering", "min_ordering")

  override def toString: String =
    s"JournalMetadataTableColumnNames($id,$persistenceId,$maxSequenceNumber,$maxOrdering,$minOrdering)"
}

class JournalMetadataTableConfiguration(config: Config) {
  private val cfg = config.asConfig("tables.journalMetadata")
  val tableName: String = cfg.as[String]("tableName", "journal_metadata")
  val schemaName: Option[String] = cfg.as[String]("schemaName").trim
  val columnNames: JournalMetadataTableColumnNames = new JournalMetadataTableColumnNames(config)
  override def toString: String = s"JournalMetadataTableConfiguration($tableName,$schemaName,$columnNames)"
}

class SnapshotTableColumnNames(config: Config) {
  private val cfg = config.asConfig("tables.snapshot.columnNames")
  val persistenceId: String = cfg.as[String]("persistenceId", "persistence_id")
  val sequenceNumber: String = cfg.as[String]("sequenceNumber", "sequence_number")
  val created: String = cfg.as[String]("created", "created")
  val snapshot: String = cfg.as[String]("snapshot", "snapshot")
  val metadata: String = cfg.as[String]("metadata", "metadata")
  override def toString: String =
    s"SnapshotTableColumnNames($persistenceId,$sequenceNumber,$created,$snapshot,$metadata)"
}

class SnapshotTableConfiguration(config: Config) {
  private val cfg = config.asConfig("tables.snapshot")
  val tableName: String = cfg.as[String]("tableName", "snapshot")
  val schemaName: Option[String] = cfg.as[String]("schemaName").trim
  val columnNames: SnapshotTableColumnNames = new SnapshotTableColumnNames(config)
  override def toString: String = s"SnapshotTableConfiguration($tableName,$schemaName,$columnNames)"
}

class TagsTableColumnNames(config: Config) {
  private val cfg = config.asConfig("tables.tags.columnNames")
  val id: String = cfg.asString("id", "id")
  val name: String = cfg.asString("name", "name")

  override def toString: String = s"TagsTableColumnNames($name)"
}

class TagsTableConfiguration(config: Config) {
  private val cfg = config.asConfig("tables.tags")
  val tableName: String = cfg.asString("tableName", "tags")
  val schemaName: Option[String] = cfg.asOptionalNonEmptyString("schemaName")
  val columnNames: TagsTableColumnNames = new TagsTableColumnNames(config)

  override def toString: String = s"TagsTableConfiguration($tableName,$schemaName,$columnNames)"
}

class JournalPluginConfig(config: Config) {
  val dao: String = config.asString("dao", "org.apache.pekko.persistence.postgres.journal.dao.FlatJournalDao")
  override def toString: String = s"JournalPluginConfig($dao)"
}

class BaseByteArrayJournalDaoConfig(config: Config) {
  val bufferSize: Int = config.asInt("bufferSize", 1000)
  val batchSize: Int = config.asInt("batchSize", 400)
  val replayBatchSize: Int = config.asInt("replayBatchSize", 400)
  val parallelism: Int = config.asInt("parallelism", 8)
  val logicalDelete: Boolean = config.asBoolean("logicalDelete", default = true)

  /** The windows a replay of the partitioned layout reads first, in partitions back from the last event of the
    * persistence id, widest last: see `replayPartitionWindows` in reference.conf. Empty: replays read every partition
    * from the persistence id's first event, as 0.9.x did.
    */
  val replayPartitionWindows: Vector[Int] = PartitionWindows(config, "replayPartitionWindows")

  override def toString: String =
    s"BaseByteArrayJournalDaoConfig($bufferSize,$batchSize,$replayBatchSize,$parallelism,$logicalDelete," +
      s"${replayPartitionWindows.mkString("[", ",", "]")})"
}

/** Reads a list of partition windows: positive and increasing, `[2, 16]` when the key is absent, none when it is null.
  */
private[config] object PartitionWindows {
  def apply(config: Config, key: String): Vector[Int] = {
    val windows =
      if (!config.hasPathOrNull(key)) Vector(2, 16)
      else if (config.getIsNull(key)) Vector.empty
      else config.getIntList(key).asScala.map(_.intValue).toVector
    require(
      windows.forall(_ > 0) && windows.zip(windows.drop(1)).forall(_ < _),
      s"$key must be positive and increasing, not ${windows.mkString("[", ", ", "]")}"
    )
    windows
  }
}

class ReadJournalPluginConfig(config: Config) {
  val dao: String = config.as[String]("dao", "org.apache.pekko.persistence.postgres.query.dao.FlatReadJournalDao")
  override def toString: String = s"ReadJournalPluginConfig($dao)"
}

class SnapshotPluginConfig(config: Config) {
  val dao: String = config.as[String]("dao", "org.apache.pekko.persistence.postgres.snapshot.dao.ByteArraySnapshotDao")
  override def toString: String = s"SnapshotPluginConfig($dao)"
}

class TagsConfig(config: Config) {
  private val cfg = config.asConfig("tags")
  val cacheTtl: FiniteDuration = cfg.asFiniteDuration("cacheTtl", 1.hour)
  val insertionRetryAttempts: Int = cfg.asInt("insertionRetryAttempts", 1)
  override def toString: String = s"TagResolverConfig($cacheTtl, $insertionRetryAttempts)"
}

// aggregations

class JournalConfig(config: Config) {
  val partitionsConfig = new JournalPartitionsConfiguration(config)
  val journalTableConfiguration = new JournalTableConfiguration(config)
  val journalMetadataTableConfiguration = new JournalMetadataTableConfiguration(config)
  val pluginConfig = new JournalPluginConfig(config)
  val daoConfig = new BaseByteArrayJournalDaoConfig(config)
  val tagsConfig = new TagsConfig(config)
  val tagsTableConfiguration = new TagsTableConfiguration(config)
  val useSharedDb: Option[String] = config.asOptionalNonEmptyString(ConfigKeys.useSharedDb)
  val useJournalMetadata: Boolean = config.asBoolean(ConfigKeys.useJournalMetadata, false)

  override def toString: String =
    s"JournalConfig($journalTableConfiguration,$journalMetadataTableConfiguration,$pluginConfig,$tagsConfig,$partitionsConfig,$useSharedDb,$useJournalMetadata)"
}

class SnapshotConfig(config: Config) {
  val snapshotTableConfiguration = new SnapshotTableConfiguration(config)
  val pluginConfig = new SnapshotPluginConfig(config)
  val useSharedDb: Option[String] = config.asOptionalNonEmptyString(ConfigKeys.useSharedDb)
  override def toString: String = s"SnapshotConfig($snapshotTableConfiguration,$pluginConfig,$useSharedDb)"
}

object JournalSequenceRetrievalConfig {
  def apply(config: Config): JournalSequenceRetrievalConfig =
    JournalSequenceRetrievalConfig(
      batchSize = config.asInt("journal-sequence-retrieval.batch-size", 10000),
      maxTries = config.asInt("journal-sequence-retrieval.max-tries", 10),
      queryDelay = config.asFiniteDuration("journal-sequence-retrieval.query-delay", 1.second),
      maxBackoffQueryDelay = config.asFiniteDuration("journal-sequence-retrieval.max-backoff-query-delay", 1.minute),
      askTimeout = config.asFiniteDuration("journal-sequence-retrieval.ask-timeout", 1.second)
    )
}
case class JournalSequenceRetrievalConfig(
    batchSize: Int,
    maxTries: Int,
    queryDelay: FiniteDuration,
    maxBackoffQueryDelay: FiniteDuration,
    askTimeout: FiniteDuration
)

object ReadJournalConfig {
  private val PartitionSizeKey = "tables.journal.partitions.size"
  private val DefaultJournalKey = "pekko.persistence.journal.plugin"

  /** The read journal's configuration with the partition size of the journal at `writePluginId` when it sets none
    * itself: its partition windows then count in the partitions of the journal it reads. As Pekko resolves the write
    * plugin for the event adapters, the journal is looked up in `config`, then in `systemConfig`, and an empty
    * `writePluginId` is the default journal.
    */
  def withWritePluginPartitionSize(config: Config, systemConfig: Config, writePluginId: String): Config = {
    val journalId =
      if (writePluginId.nonEmpty) writePluginId
      else if (systemConfig.hasPath(DefaultJournalKey)) systemConfig.getString(DefaultJournalKey)
      else ""
    val journalPartitionSize = s"$journalId.$PartitionSizeKey"
    // An empty id would make a path that starts with a dot, which hasPath refuses
    if (config.hasPath(PartitionSizeKey) || journalId.isEmpty) config
    else
      Seq(config, systemConfig)
        .find(_.hasPath(journalPartitionSize))
        .fold(config)(journals => config.withValue(PartitionSizeKey, journals.getValue(journalPartitionSize)))
  }
}

class ReadJournalConfig(config: Config) {
  val journalTableConfiguration = new JournalTableConfiguration(config)
  val journalMetadataTableConfiguration = new JournalMetadataTableConfiguration(config)
  val journalSequenceRetrievalConfiguration = JournalSequenceRetrievalConfig(config)
  val pluginConfig = new ReadJournalPluginConfig(config)
  val tagsConfig = new TagsConfig(config)
  val tagsTableConfiguration = new TagsTableConfiguration(config)
  val refreshInterval: FiniteDuration = config.asFiniteDuration("refresh-interval", 1.second)
  val maxBufferSize: Int = config.as[String]("max-buffer-size", "500").toInt
  val addShutdownHook: Boolean = config.asBoolean("add-shutdown-hook", true)
  val includeDeleted: Boolean = config.as[Boolean]("includeLogicallyDeleted", true)
  val useJournalMetadata: Boolean = config.asBoolean(ConfigKeys.useJournalMetadata, false)
  // Only the size, for the partition windows: the read journal creates no partition. The read journal plugin takes
  // the size of its write plugin when its own configuration sets none (see ReadJournalConfig.withWritePluginPartitionSize)
  val partitionsConfig = new JournalPartitionsConfiguration(config)

  /** The windows a query of the events of a persistence id reads first with the partitioned layout, in partitions back
    * from the last event of the persistence id, widest last: see `partition-windows` in reference.conf. Empty: the
    * queries read every partition from the persistence id's first event, as 0.9.x did.
    */
  val partitionWindows: Vector[Int] = PartitionWindows(config, "partition-windows")

  override def toString: String =
    s"ReadJournalConfig($journalTableConfiguration,$journalMetadataTableConfiguration,$pluginConfig,$refreshInterval,$maxBufferSize,$addShutdownHook,$includeDeleted,$useJournalMetadata,$partitionsConfig,${partitionWindows
        .mkString("[", ",", "]")})"
}
