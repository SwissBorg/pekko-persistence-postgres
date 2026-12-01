package org.apache.pekko.persistence.postgres.db

import com.typesafe.config.{Config, ConfigFactory}

import java.util.concurrent.TimeUnit
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** Connection settings of one database, and the settings of the threads the plugin runs on it.
  *
  * They are read from the `db` block of a plugin (`postgres-journal.db`, ...) or of a shared database
  * (`pekko-persistence-postgres.shared-databases.<name>.db`).
  *
  * Configuration fallback: a key missing there is read from the legacy `slick.db` block, where 0.9.x of the
  * plugin read their connection settings, so their configurations keep working unchanged (`slick.profile` and the keys
  * that only configured the old executor or Slick itself, `numThreads`, `connectionPool`, `keepAliveConnection` and
  * `autoCommit`, are ignored). Both the legacy names (`url`, `user`, `maxConnections`, `minConnections`, `isolation`,
  * ...) and the HikariCP names (`jdbcUrl`, `username`, `maximumPoolSize`, `minimumIdle`, `transactionIsolation`, ...)
  * are accepted: within a block the HikariCP name wins, as with Slick, and the `db` block wins over the legacy block
  * whatever the names used in each.
  *
  * @param blocks
  *   the blocks the settings are read from, the first one winning: the plugin's `db` block, then its legacy `slick.db`
  *   block
  * @param numThreadsSizesPool
  *   whether `numThreads` is the pool size when none is set, as with Slick for a shared database that the 0.9 reference
  *   configuration did not define
  */
final class DatabaseSettings private (
    blocks: List[Config],
    legacyJndiName: Option[String],
    legacyJndiDbName: Option[String],
    numThreadsSizesPool: Boolean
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
    stringIn(block, "transactionIsolation").orElse(
      // The legacy key takes the level without HikariCP's prefix (`isolation = READ_COMMITTED`)
      stringIn(block, "isolation").map(level => if (level.startsWith("TRANSACTION_")) level else s"TRANSACTION_$level")
    )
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

  /** How long a writer lane waits for the database to answer before it gives up on its connection (the driver's
    * network timeout, set on the lanes' connections): None (`0`) to wait forever.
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
      s"writerLanes=$writerLanes, readerThreads=$readerThreads, keepalive=$connectionKeepaliveInterval, " +
      s"maxPinnedLifetime=$maxPinnedConnectionLifetime, writerNetworkTimeout=$writerNetworkTimeout)"
}

object DatabaseSettings {

  /** The pool size and minimum idle connections by default, as in the reference configuration of 0.9.x. */
  val DefaultMaxConnections: Int = 20
  // As in the reference configuration of 0.9.x
  val DefaultConnectionTimeoutMillis: Long = 180000L
  val DefaultQueueSize: Int = 10000
  val DefaultKeepaliveInterval: FiniteDuration = 10.seconds
  val DefaultMaxPinnedLifetime: FiniteDuration = 5.minutes
  val DefaultWriterNetworkTimeout: FiniteDuration = 30.seconds

  /** The settings of the database of a plugin configured in `container` (`postgres-journal`, ...). Its `db` block wins
    * over its legacy `slick.db` block (configuration fallback for 0.9.x); `jndiName` may also sit in the
    * legacy `slick` block or in the container itself.
    *
    * `numThreads` is ignored: the 0.9 reference configuration set `maxConnections` and `minConnections` to 20 in the
    * `slick.db` block of each plugin, so `numThreads` never sized the pool of a plugin.
    */
  def apply(container: Config): DatabaseSettings = {
    val legacy = subConfig(container, "slick")
    def legacyString(key: String): Option[String] =
      optString(legacy, key).orElse(optString(container, key))
    new DatabaseSettings(
      List(subConfig(container, "db"), subConfig(legacy, "db")),
      legacyJndiName = legacyString("jndiName"),
      legacyJndiDbName = legacyString("jndiDbName"),
      numThreadsSizesPool = false
    )
  }

  /** The settings of the shared database `name`, configured in `container`
    * (`pekko-persistence-postgres.shared-databases.<name>`): its `db` block, where 0.9.x read it too, and
    * `jndiName` in that block or in the container.
    *
    * As with Slick, `numThreads` is the pool size (and the minimum idle connections) of a shared database that does not
    * set them, except for the one named `slick`, which the 0.9 reference configuration defined with a pool of 20.
    */
  def forSharedDatabase(name: String, container: Config): DatabaseSettings =
    new DatabaseSettings(
      List(subConfig(container, "db")),
      legacyJndiName = optString(container, "jndiName"),
      legacyJndiDbName = optString(container, "jndiDbName"),
      numThreadsSizesPool = name != "slick"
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
