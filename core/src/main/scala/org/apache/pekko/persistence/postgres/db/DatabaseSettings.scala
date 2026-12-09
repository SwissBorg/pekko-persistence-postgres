package org.apache.pekko.persistence.postgres.db

import com.typesafe.config.{Config, ConfigFactory, ConfigValueType}

import java.util.concurrent.TimeUnit
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** Connection settings of one database, and the settings of the threads the plugin runs on it.
  *
  * They are read from the `db` block of a plugin (`postgres-journal.db`, ...) or of a shared database
  * (`pekko-persistence-postgres.shared-databases.<name>.db`).
  *
  * Configuration fallback: a key missing there is read from the legacy `slick.db` block, where 0.9.x of the plugin read
  * their connection settings, so their configurations keep working unchanged (`slick.profile` and the keys that only
  * configured the old executor or Slick itself, `numThreads`, `connectionPool`, `keepAliveConnection` and `autoCommit`,
  * are ignored). Both the legacy names (`url`, `user`, `maxConnections`, `minConnections`, `isolation`, ...) and the
  * HikariCP names (`jdbcUrl`, `username`, `maximumPoolSize`, `minimumIdle`, `transactionIsolation`, ...) are accepted:
  * within a block the HikariCP name wins, as with Slick, and the `db` block wins over the legacy block whatever the
  * names used in each.
  *
  * @param blocks
  *   the blocks the settings are read from, the first one winning: the plugin's `db` block, then its legacy `slick.db`
  *   block
  * @param numThreadsSizesPool
  *   whether `numThreads` is the pool size when none is set, as with Slick for a shared database that the 0.9 reference
  *   configuration did not define
  * @param legacyFallback
  *   what this configuration still reads from the legacy `slick` block, if anything (see [[LegacyFallback]])
  */
final class DatabaseSettings private (
    blocks: List[Config],
    legacyJndiName: Option[String],
    legacyJndiDbName: Option[String],
    numThreadsSizesPool: Boolean,
    val legacyFallback: Option[DatabaseSettings.LegacyFallback]
) {
  import DatabaseSettings.*

  /** The blocks merged, the `db` block winning key by key. */
  val config: Config = blocks.foldLeft(ConfigFactory.empty)(_ withFallback _)

  // Where the connections come from
  val url: Option[String] = string("jdbcUrl", "url")
  val user: Option[String] = string("username", "user")
  val password: Option[String] = string("password")
  val driver: Option[String] = string("driverClassName", "driver")
  val dataSourceClassName: Option[String] = string("dataSourceClassName", "dataSourceClass")

  /** JNDI name of a `javax.sql.DataSource` to use instead of a pool created by the plugin. */
  val jndiName: Option[String] = string("jndiName").orElse(legacyJndiName)

  /** Legacy name of a JNDI-bound database; it must now name a `javax.sql.DataSource`. */
  val jndiDbName: Option[String] = string("jndiDbName").orElse(legacyJndiDbName)

  // The HikariCP pool the default provider creates
  val poolName: Option[String] = string("poolName")

  /** The pool size set in the configuration (`maximumPoolSize` or `maxConnections`, or `numThreads` where Slick used it
    * as the pool size), if any. For a data source whose pool size the plugin cannot read (a JNDI data source that is
    * not a HikariCP pool), this is the number of connections the plugin may use.
    */
  val configuredMaxConnections: Option[Int] =
    int("maximumPoolSize", "maxConnections").orElse(if (numThreadsSizesPool) int("numThreads") else None)
  val maxConnections: Int = configuredMaxConnections.getOrElse(DefaultMaxConnections)
  val minConnections: Int = int("minimumIdle", "minConnections")
    .orElse(if (numThreadsSizesPool) int("numThreads") else None)
    .getOrElse(DefaultMaxConnections)
  val connectionTimeout: Long = millis("connectionTimeout").getOrElse(DefaultConnectionTimeoutMillis)
  val validationTimeout: Long = millis("validationTimeout").getOrElse(5000L)
  val idleTimeout: Long = millis("idleTimeout").getOrElse(600000L)
  val maxLifetime: Long = millis("maxLifetime").getOrElse(1800000L)
  val leakDetectionThreshold: Long = millis("leakDetectionThreshold").getOrElse(0L)
  val keepaliveTime: Option[Long] = millis("keepaliveTime", "keepAliveTime")
  val initializationFailTimeout: Long = first { block =>
    millisIn(block, "initializationFailTimeout")
      .orElse(booleanIn(block, "initializationFailFast").map(failFast => if (failFast) 1L else -1L))
  }.getOrElse(-1L)
  val connectionTestQuery: Option[String] = string("connectionTestQuery")
  val connectionInitSql: Option[String] = string("connectionInitSql")
  val catalog: Option[String] = string("catalog")
  val schema: Option[String] = string("schema")
  val transactionIsolation: Option[String] = first { block =>
    // Either name takes the level with or without HikariCP's prefix, as Slick took the level without it under both
    // (`isolation = READ_COMMITTED`, `transactionIsolation = REPEATABLE_READ`). HikariCP itself also takes the
    // prefixed name in any case and a numeric level (`2`): those are passed as they are
    stringIn(block, "transactionIsolation")
      .orElse(stringIn(block, "isolation"))
      .map { level =>
        if (level.toUpperCase(java.util.Locale.ROOT).startsWith("TRANSACTION_") || level.forall(_.isDigit)) level
        else s"TRANSACTION_$level"
      }
  }
  val readOnly: Option[Boolean] = boolean("readOnly")
  val registerMbeans: Option[Boolean] = boolean("registerMbeans")
  val exceptionOverrideClassName: Option[String] = string("exceptionOverrideClassName")
  val isolateInternalQueries: Option[Boolean] = boolean("isolateInternalQueries")
  val allowPoolSuspension: Option[Boolean] = boolean("allowPoolSuspension")

  /** Driver or data source properties (the `properties` block), merged key by key. */
  val properties: Map[String, String] =
    if (config.hasPath("properties"))
      config.getConfig("properties").entrySet().asScala.map(e => e.getKey -> e.getValue.unwrapped().toString).toMap
    else Map.empty

  // The threads the plugin owns on this database

  /** Writer lanes of the journal. None: chosen from the pool size, see [[PostgresDatabase.writerLaneCount]]. */
  val writerLanes: Option[Int] = int("writer-lanes").filter(_ > 0)

  /** Whether the writer lanes and reader threads pin their connections (`pin-connections`), when the pool leaves room
    * for them (see [[PostgresDatabase.pinsConnections]]). Off: each operation borrows a connection and gives it back.
    */
  val pinConnections: Boolean = boolean("pin-connections").getOrElse(DefaultPinConnections)

  /** Most reader threads. None: chosen from the pool size, see [[PostgresDatabase.readerThreadCount]]. */
  val readerThreads: Option[Int] = int("reader-threads").filter(_ > 0)

  /** The most reads queued on the reader threads (the legacy `queueSize`): a read is rejected at once beyond that. */
  val readerQueueSize: Int = int("queueSize").filter(_ > 0).getOrElse(DefaultQueueSize)

  /** An idle pinned connection runs a validity check this often, off the critical path. */
  val connectionKeepaliveInterval: FiniteDuration =
    duration("connection-keepalive-interval").getOrElse(DefaultKeepaliveInterval)

  /** A connection pinned for longer than this is returned to the pool, and another one borrowed, right after it was
    * last used. Keep it below the pool's maximum connection lifetime.
    */
  val maxPinnedConnectionLifetime: FiniteDuration =
    duration("max-pinned-connection-lifetime").getOrElse(DefaultMaxPinnedLifetime)

  /** How long a writer lane waits for the database to answer before it gives up on its connection (the driver's network
    * timeout, set on the lanes' connections): None (`0`, the default) to wait for the outcome. An INSERT given up on
    * can still commit afterwards, after its writes were reported failed, so this is off unless configured.
    */
  val writerNetworkTimeout: Option[FiniteDuration] =
    duration("writer-network-timeout").getOrElse(DefaultWriterNetworkTimeout) match {
      case timeout if timeout > Duration.Zero => Some(timeout)
      case _                                  => None
    }

  // The first value found, block by block
  private def first[A](read: Config => Option[A]): Option[A] =
    blocks.iterator.map(read).collectFirst { case Some(a) => a }
  // The first value found, block by block, and within a block name by name
  private def firstOf[A](names: Seq[String])(read: (Config, String) => Option[A]): Option[A] =
    first(block => names.iterator.map(read(block, _)).collectFirst { case Some(a) => a })

  private def string(names: String*): Option[String] = firstOf(names)(stringIn)
  private def int(names: String*): Option[Int] =
    firstOf(names)((block, key) => if (block.hasPath(key)) Some(block.getInt(key)) else None)
  private def boolean(names: String*): Option[Boolean] = firstOf(names)(booleanIn)
  private def millis(names: String*): Option[Long] = firstOf(names)(millisIn)
  private def duration(name: String): Option[FiniteDuration] = millis(name).map(_.millis)

  override def toString: String =
    s"DatabaseSettings(url=$url, user=$user, jndiName=$jndiName, poolName=$poolName, maxConnections=$maxConnections, " +
      s"pinConnections=$pinConnections, writerLanes=$writerLanes, readerThreads=$readerThreads, " +
      s"keepalive=$connectionKeepaliveInterval, " +
      s"maxPinnedLifetime=$maxPinnedConnectionLifetime, writerNetworkTimeout=$writerNetworkTimeout)"
}

object DatabaseSettings {

  /** The pool size and minimum idle connections by default, as in the reference configuration of 0.9.x. */
  val DefaultMaxConnections: Int = 20
  // As in the reference configuration of 0.9.x
  val DefaultConnectionTimeoutMillis: Long = 180000L
  val DefaultQueueSize: Int = 10000
  val DefaultPinConnections: Boolean = false
  val DefaultKeepaliveInterval: FiniteDuration = 10.seconds
  val DefaultMaxPinnedLifetime: FiniteDuration = 5.minutes
  val DefaultWriterNetworkTimeout: FiniteDuration = Duration.Zero

  /** What a plugin's configuration still reads from its legacy `slick` block, which 0.9.x read: the plugin warns about
    * it once per database, so that a service can move its settings to the `db` block before a later version stops
    * reading the legacy one. Only key names are kept, never values.
    *
    * @param origin
    *   where the legacy block is defined (file and line, as Typesafe Config reports it)
    * @param keysRead
    *   the keys whose value comes from the legacy block, because the `db` block sets none of their names
    * @param keysUnused
    *   the keys of the legacy block that nothing reads: set in the `db` block too (under any of their names), or
    *   ignored since the plugin no longer runs on Slick (`slick.profile`, `numThreads`, ...)
    * @param keysForProvider
    *   the keys of the legacy `slick` block that are not settings of the plugin (a provider's `slick.poolName` and its
    *   `slick.db.connection`, `hikari` and `doobie` blocks, for instance): only a database provider reading them uses
    *   them
    */
  final case class LegacyFallback(
      origin: String,
      keysRead: List[String],
      keysUnused: List[String],
      keysForProvider: List[String] = Nil
  ) {
    def message: String = {
      val read =
        if (keysRead.isEmpty) ""
        else
          s"it reads ${keysRead.mkString(", ")} from the legacy slick block ($origin). Move them to the plugin's db " +
            "block: the slick block is only read as a fallback for configurations of 0.9.x, and a later " +
            "version will stop reading it."
      val provider =
        if (keysForProvider.isEmpty) ""
        else
          s"${if (read.isEmpty) s"its legacy slick block ($origin) holds " else " It also holds "}" +
            s"${keysForProvider.mkString(", ")}, which the plugin does not read itself: only a database provider " +
            "reading them uses them; move them to the db block with the rest if yours reads them there."
      val unused =
        if (keysUnused.isEmpty) ""
        else {
          val intro =
            if (read.isEmpty && provider.isEmpty) s"its legacy slick block ($origin) is no longer read: " else " "
          s"$intro${keysUnused.mkString(", ")} ${if (keysUnused.size == 1) "is" else "are"} unused and can be removed."
        }
      read + provider + unused
    }
  }

  // Names of one setting: the HikariCP name and the legacy one, either of which a block may use
  private val Aliases: List[Set[String]] = List(
    Set("jdbcUrl", "url"),
    Set("username", "user"),
    Set("driverClassName", "driver"),
    Set("dataSourceClassName", "dataSourceClass"),
    Set("maximumPoolSize", "maxConnections"),
    Set("minimumIdle", "minConnections"),
    Set("keepaliveTime", "keepAliveTime"),
    Set("transactionIsolation", "isolation"),
    Set("initializationFailTimeout", "initializationFailFast")
  )
  private def namesOf(key: String): Set[String] = Aliases.find(_.contains(key)).getOrElse(Set(key))

  // Keys of a plugin's legacy slick.db block that the plugin ignores: they configured Slick or its executor
  private val IgnoredLegacyDbKeys: Set[String] =
    Set("numThreads", "connectionPool", "keepAliveConnection", "autoCommit")

  // The keys of a db (or legacy slick.db) block that the plugin reads itself, under all their names: every other key is
  // left to the database provider. Keep in line with the settings read above.
  private val PluginDbKeys: Set[String] = Aliases.flatten.toSet ++ Set(
    "password",
    "jndiName",
    "jndiDbName",
    "poolName",
    "connectionTimeout",
    "validationTimeout",
    "idleTimeout",
    "maxLifetime",
    "leakDetectionThreshold",
    "connectionTestQuery",
    "connectionInitSql",
    "catalog",
    "schema",
    "readOnly",
    "registerMbeans",
    "exceptionOverrideClassName",
    "isolateInternalQueries",
    "allowPoolSuspension",
    "properties",
    "pin-connections",
    "writer-lanes",
    "reader-threads",
    "queueSize",
    "connection-keepalive-interval",
    "max-pinned-connection-lifetime",
    "writer-network-timeout"
  )

  private def legacyFallbackOf(container: Config, db: Config, legacy: Config): Option[LegacyFallback] = {
    val legacyDb = subConfig(legacy, "db")
    // Top-level keys, except the properties block, whose properties merge one by one
    val dbKeys: List[String] = legacyDb.root().keySet().asScala.toList.sorted.flatMap {
      case "properties" if legacyDb.getValue("properties").valueType() == ConfigValueType.OBJECT =>
        legacyDb.getConfig("properties").root().keySet().asScala.toList.sorted.map(p => s"properties.$p")
      case key => List(key)
    }
    def setInDb(key: String): Boolean =
      if (key.startsWith("properties.")) db.hasPath(s"properties.\"${key.stripPrefix("properties.")}\"")
      else namesOf(key).exists(db.hasPath)
    def readByPlugin(key: String): Boolean = key.startsWith("properties.") || PluginDbKeys.contains(key)
    // A provider's key set in both blocks is not unused: which block the provider reads it from is the provider's
    // choice (one may read its pool settings from slick.db as long as its connection is there)
    val (dbUnused, dbSet) =
      dbKeys.partition(key => IgnoredLegacyDbKeys.contains(key) || (readByPlugin(key) && setInDb(key)))
    val (dbRead, forProvider) = dbSet.partition(readByPlugin)
    // jndiName and jndiDbName may also sit in the slick block itself, where the db block wins
    val jndi = List("jndiName", "jndiDbName").filter(key => legacy.hasPath(key))
    val (jndiUnused, jndiRead) = jndi.partition(key => db.hasPath(key))
    // Everything else in the slick block: profile configured Slick only; another key (a provider's poolName, say) may
    // be read by a database provider
    val (slickOnly, otherForProvider) = legacy
      .root()
      .keySet()
      .asScala
      .toList
      .sorted
      .filterNot(key => key == "db" || jndi.contains(key))
      .partition(_ == "profile")
    val read = dbRead.map(k => s"slick.db.$k") ++ jndiRead.map(k => s"slick.$k")
    val unused =
      dbUnused.map(k => s"slick.db.$k") ++ jndiUnused.map(k => s"slick.$k") ++ slickOnly.map(k => s"slick.$k")
    val provider = forProvider.map(k => s"slick.db.$k") ++ otherForProvider.map(k => s"slick.$k")
    if (read.isEmpty && unused.isEmpty && provider.isEmpty) None
    else Some(LegacyFallback(container.getValue("slick").origin().description(), read, unused, provider))
  }

  /** The settings of the database of a plugin configured in `container` (`postgres-journal`, ...). Its `db` block wins
    * over its legacy `slick.db` block (configuration fallback for 0.9.x); `jndiName` may also sit in the legacy `slick`
    * block or in the container itself.
    *
    * `numThreads` is ignored: the 0.9 reference configuration set `maxConnections` and `minConnections` to 20 in the
    * `slick.db` block of each plugin, so `numThreads` never sized the pool of a plugin.
    */
  def apply(container: Config): DatabaseSettings = {
    val db = subConfig(container, "db")
    val legacy = subConfig(container, "slick")
    def legacyString(key: String): Option[String] =
      optString(legacy, key).orElse(optString(container, key))
    new DatabaseSettings(
      List(db, subConfig(legacy, "db")),
      legacyJndiName = legacyString("jndiName"),
      legacyJndiDbName = legacyString("jndiDbName"),
      numThreadsSizesPool = false,
      legacyFallback = if (container.hasPath("slick")) legacyFallbackOf(container, db, legacy) else None
    )
  }

  /** The settings of the shared database `name`, configured in `container`
    * (`pekko-persistence-postgres.shared-databases.<name>`): its `db` block, where 0.9.x read it too, and `jndiName` in
    * that block or in the container.
    *
    * As with Slick, `numThreads` is the pool size (and the minimum idle connections) of a shared database that does not
    * set them, except for the one named `slick`, which the 0.9 reference configuration defined with a pool of 20.
    */
  def forSharedDatabase(name: String, container: Config): DatabaseSettings =
    new DatabaseSettings(
      List(subConfig(container, "db")),
      legacyJndiName = optString(container, "jndiName"),
      legacyJndiDbName = optString(container, "jndiDbName"),
      numThreadsSizesPool = name != "slick",
      // A shared database is read from its db block, where 0.9.x read it too
      legacyFallback = None
    )

  private def subConfig(config: Config, path: String): Config =
    if (config.hasPath(path)) config.getConfig(path) else ConfigFactory.empty

  private def optString(config: Config, path: String): Option[String] =
    if (config.hasPath(path)) Some(config.getString(path)).map(_.trim).filter(_.nonEmpty) else None

  private def stringIn(config: Config, key: String): Option[String] =
    if (config.hasPath(key)) Some(config.getString(key)).filter(_.trim.nonEmpty) else None
  private def booleanIn(config: Config, key: String): Option[Boolean] =
    if (config.hasPath(key)) Some(config.getBoolean(key)) else None
  private def millisIn(config: Config, key: String): Option[Long] =
    if (config.hasPath(key)) Some(config.getDuration(key, TimeUnit.MILLISECONDS)) else None
}
