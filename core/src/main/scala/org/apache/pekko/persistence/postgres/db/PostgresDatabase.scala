package org.apache.pekko.persistence.postgres.db

import com.typesafe.config.Config
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import org.slf4j.{Logger, LoggerFactory}

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import javax.naming.InitialContext
import javax.sql.DataSource
import scala.util.control.NonFatal

/** A database the plugin runs its statements on: the `DataSource` a [[DatabaseProvider]] supplies, plus the threads the
  * plugin owns on it, which borrow a connection of the pool for each operation, or with `pin-connections` keep one
  * while it is healthy:
  *   - [[writerLanes]], the journal's writer lanes;
  *   - [[readers]], the reader threads.
  *
  * Both start on first use and stop when the database is closed. Several plugins configured with the same shared
  * database (`use-shared-db`) share one instance, so its pool, lanes and readers.
  *
  * The lanes and readers together never pin more connections than the pool holds, so none of them can wait for a
  * connection pinned by another: see [[pinsConnections]], [[writerLaneCount]] and [[readerThreadCount]]. That holds per
  * instance: a provider must not wrap one pool in several instances (share one instance instead), or must size each
  * one's threads with `writer-lanes` and `reader-threads` so that together they fit in the pool.
  *
  * @param allowShutdown
  *   whether the plugin that obtained the database closes it when it stops. A shared database is closed when the actor
  *   system terminates instead.
  */
final class PostgresDatabase private (
    val dataSource: DataSource,
    val settings: DatabaseSettings,
    val allowShutdown: Boolean,
    onClose: () => Unit
) extends AutoCloseable {
  import PostgresDatabase.*

  private val id = Counter.incrementAndGet()
  private val closed = new AtomicBoolean(false)
  private val lock = new Object
  @volatile private var lanes: WriterLanes = _
  @volatile private var readerPool: ReaderPool = _

  /** The name of the database in the names of its threads and in its logs: `poolName`, or else the name of the HikariCP
    * pool behind the data source (a provider names the pool it creates from its own settings, which the plugin does not
    * read), or else `db`.
    */
  val name: String =
    settings.poolName.orElse(hikariOf(dataSource).flatMap(hikari => Option(hikari.getPoolName))).getOrElse("db")

  /** The size of the connection pool when the plugin knows it: HikariCP's maximum pool size (also through a data source
    * wrapping a HikariCP pool), else the pool size set in the settings (`maxConnections` or `maximumPoolSize`), which
    * for another kind of data source (a JNDI one, say) is the number of connections the plugin may take from it.
    */
  val poolSize: Option[Int] = hikariOf(dataSource).map(_.getMaximumPoolSize).orElse(settings.configuredMaxConnections)

  /** The size of the connection pool: [[poolSize]], or `maxConnections` (20 by default) when it is unknown. */
  val maxPoolSize: Int = poolSize.getOrElse(settings.maxConnections)

  /** Whether the writer lanes and the readers pin their connections: with `pin-connections = on` (off by default), when
    * the pool size is known and leaves room for a lane and a reader (2 connections or more). Otherwise each of them
    * borrows a connection for each operation (a lane: for each batch) and gives it back right after, as 0.9.x did: by
    * default, with a pool of one connection, or with a data source of unknown size (set `maxConnections` to the
    * connections the plugin may take from it to let its threads pin them).
    *
    * Pinning saves the pool's validity check on borrow, a round trip that HikariCP runs on a connection idle for more
    * than 500 ms (its `com.zaxxer.hikari.aliveBypassWindowMs` system property, for every pool of the JVM), and keeps
    * the database's sessions warm. It costs connections held for good: a pinned connection counts as in use for the
    * pool, which then never shrinks back to its minimum idle, and its plugin finds a dead connection when a statement
    * fails on it rather than when it borrows it.
    */
  val pinsConnections: Boolean = settings.pinConnections && poolSize.exists(_ >= 2)

  /** The number of writer lanes: `writer-lanes`, or by default a quarter of the pool, between 2 and 4 (1 for a pool of
    * fewer than 4 connections). Each lane takes a connection, and a lane batches every write queued behind the one it
    * is writing, so a few lanes give a busy journal enough parallel INSERTs while most of the pool stays available to
    * the readers. A single lane would run one INSERT at a time: with 100 actors persisting at once on a pool of 5, two
    * lanes took about 40% less time than one (journal perf specs, local database). When the lanes pin connections, they
    * leave at least one to the readers.
    */
  val writerLaneCount: Int = {
    val default = math.max(1, math.max(math.min(2, maxPoolSize / 2), math.min(4, maxPoolSize / 4)))
    settings.writerLanes match {
      case Some(configured) if pinsConnections && configured > maxPoolSize - 1 =>
        log.warn(
          s"$this: writer-lanes = $configured leaves no connection of its pool of $maxPoolSize to the readers: " +
            s"it runs ${maxPoolSize - 1} lanes"
        )
        maxPoolSize - 1
      case Some(configured) => configured
      case None             => default
    }
  }

  /** The most reader threads: `reader-threads`, or by default 8, and when the threads pin connections at most what the
    * writer lanes leave of the pool, while they run (the lanes start with the journal; a database that never runs them,
    * the snapshot store's own, say, gives its readers the whole pool). Readers start on demand, so an instance only
    * pins as many connections as it had concurrent reads. Measured on bursts of recoveries (many persistent actors
    * starting at once): with a network round trip of 1 ms, 8 readers recovered 500 actors about 30% faster than 0.9.x
    * on a pool of 10 connections, where 4 readers were 25% slower; on a local database, 16 readers made 100 recoveries
    * followed by their writes twice as slow as 4 or 8.
    */
  def readerThreadCount: Int = readerThreadCount(withLanes = lanes ne null)

  /** The most reader threads with or without the writer lanes running. */
  private[db] def readerThreadCount(withLanes: Boolean): Int = {
    val wanted = settings.readerThreads.getOrElse(DefaultReaderThreads)
    if (!pinsConnections) wanted
    else math.max(1, math.min(wanted, maxPoolSize - (if (withLanes) writerLaneCount else 0)))
  }

  /** How the lanes and readers keep their connections. */
  val pinning: PinningSettings = PinningSettings(settings, dataSource).copy(pin = pinsConnections)

  if (settings.pinConnections && !pinsConnections)
    poolSize match {
      case Some(size) =>
        log.warn(
          s"$this: a pool of $size connection cannot hold one for a writer lane and one for a reader: the plugin's " +
            "threads borrow a connection for each operation. Use a pool of 2 connections or more."
        )
      case None =>
        log.warn(
          s"$this: the size of the pool of ${dataSource.getClass.getName} is unknown, so the plugin's threads " +
            "borrow a connection for each operation. Set db.maxConnections to the number of connections the plugin " +
            "may take from it to let them keep their connections, which saves a validity check on borrow."
        )
    }

  // Once per database, so once per plugin unless plugins share it: the legacy keys this configuration still relies on
  settings.legacyFallback.foreach(fallback => log.warn(s"$this: ${fallback.message}"))

  private def threadNamePrefix: String = s"pekko-persistence-postgres-$name-$id"

  /** A snapshot of the figures of the writer lanes and the readers, for metrics: queue depths, threads, throughput,
    * time busy and time waited (see [[DatabaseStats]]). Cheap, and never starts the lanes or the readers: before they
    * start, no lanes, and readers at zero.
    */
  def stats: DatabaseStats = {
    val startedLanes = lanes
    val startedReaders = readerPool
    new DatabaseStats(
      if (startedLanes eq null) IndexedSeq.empty else startedLanes.stats,
      if (startedReaders ne null) startedReaders.stats
      else new ReaderStats(readerThreadCount, 0, 0, 0, 0L, 0L, 0L, 0L, 0L)
    )
  }

  /** The writer lanes, started on first use. */
  def writerLanes: WriterLanes = {
    val started = lanes
    if ((started ne null) && !closed.get()) started
    else
      lock.synchronized {
        checkOpen()
        if (lanes eq null) {
          // The lanes take connections of the pool the readers use: the readers above what the lanes leave stop first
          if (readerPool ne null) readerPool.limitTo(readerThreadCount(withLanes = true))
          warnIfOversubscribed(withLanes = true)
          val lanePinning = pinning.copy(networkTimeout = settings.writerNetworkTimeout)
          lanes = new WriterLanes(dataSource, lanePinning, writerLaneCount, threadNamePrefix)
        }
        lanes
      }
  }

  /** The reader threads, started on first use. */
  def readers: ReaderPool = {
    val started = readerPool
    if ((started ne null) && !closed.get()) started
    else
      lock.synchronized {
        checkOpen()
        if (readerPool eq null) {
          val count = readerThreadCount
          settings.readerThreads.foreach { configured =>
            if (configured > count)
              log.warn(s"$this: reader-threads = $configured does not fit in its pool of $maxPoolSize: up to $count")
          }
          warnIfOversubscribed(withLanes = lanes ne null)
          readerPool = new ReaderPool(dataSource, pinning, count, threadNamePrefix, settings.readerQueueSize)
        }
        readerPool
      }
  }

  private val oversubscriptionWarned = new AtomicBoolean(false)

  // Threads that borrow a connection per operation beyond the pool's size wait for one, up to the pool's
  // connectionTimeout, and then fail (a writer lane's batch included). Checked when the lanes or the readers start, as
  // only then is it known whether the database runs lanes (a snapshot store's own never does); reported once.
  private def warnIfOversubscribed(withLanes: Boolean): Unit =
    if (!pinsConnections)
      poolSize.foreach { size =>
        val laneCount = if (withLanes) writerLaneCount else 0
        val readers = readerThreadCount(withLanes)
        if (laneCount + readers > size && oversubscriptionWarned.compareAndSet(false, true)) {
          val threads =
            if (laneCount > 0) s"its $laneCount writer lanes and up to $readers reader threads"
            else s"its up to $readers reader threads"
          log.warn(
            s"$this: $threads may borrow more connections than its pool of $size holds: beyond it, they wait for " +
              "one up to the pool's connectionTimeout. Set writer-lanes and reader-threads to fit the pool, or " +
              "enlarge the pool."
          )
        }
      }

  private def checkOpen(): Unit =
    if (closed.get()) throw new IllegalStateException(s"The database $this is closed")

  def isClosed: Boolean = closed.get()

  /** Stops the lanes and readers, then closes the data source (through the provider's `onClose`). Idempotent.
    *
    * The lanes and readers are told to stop together and waited for together, 10 seconds at most in all: the batch or
    * read each one is running completes, what is queued fails.
    */
  override def close(): Unit =
    if (closed.compareAndSet(false, true)) {
      val (startedLanes, startedReaders) = lock.synchronized((Option(lanes), Option(readerPool)))
      try {
        startedLanes.foreach(_.stop())
        startedReaders.foreach(_.stop())
        PluginThreads.awaitStopped(
          startedLanes.toSeq.flatMap(_.threads) ++ startedReaders.toSeq.flatMap(_.runningThreads),
          PluginThreads.deadline(),
          toString
        )
        startedLanes.foreach(_.afterStopped())
        startedReaders.foreach(_.afterStopped())
      } catch { case NonFatal(e) => log.warn(s"Failed to stop the threads of $this", e) }
      try onClose()
      catch { case NonFatal(e) => log.warn(s"Failed to close the data source of $this", e) }
    }

  override def toString: String = s"PostgresDatabase($name-$id)"
}

object PostgresDatabase {
  private val log: Logger = LoggerFactory.getLogger(classOf[PostgresDatabase])
  private val Counter = new AtomicInteger(0)

  /** The most reader threads by default. */
  val DefaultReaderThreads: Int = 8

  /** For [[DatabaseProvider]] implementations: a database over `dataSource`.
    *
    * @param config
    *   the plugin configuration the database is for: the settings of the plugin's threads are read from its `db` block
    *   (see [[DatabaseSettings]])
    * @param allowShutdown
    *   whether the plugin closes the database when it stops; false for a database shared with other plugins
    * @param onClose
    *   runs when the database is closed, after its threads stopped: typically closes the data source
    */
  def apply(dataSource: DataSource, config: Config, allowShutdown: Boolean, onClose: () => Unit): PostgresDatabase =
    new PostgresDatabase(dataSource, DatabaseSettings(config), allowShutdown, onClose)

  /** A database over the data source named by `jndiName`/`jndiDbName`, or else over a HikariCP pool created from the
    * settings and closed with the database.
    */
  def fromSettings(settings: DatabaseSettings, allowShutdown: Boolean): PostgresDatabase =
    jndiNameOf(settings) match {
      case Some(name) =>
        // A data source bound in JNDI belongs to its container, which closes it
        val dataSource = new InitialContext().lookup(name).asInstanceOf[DataSource]
        new PostgresDatabase(dataSource, settings, allowShutdown, () => ())
      case None =>
        val dataSource = createHikariDataSource(settings)
        new PostgresDatabase(dataSource, settings, allowShutdown, () => dataSource.close())
    }

  /** The JNDI name of the data source the settings name, if any. */
  private[db] def jndiNameOf(settings: DatabaseSettings): Option[String] = settings.jndiName.orElse(settings.jndiDbName)

  /** The HikariCP pool behind `dataSource`: itself, or the one it wraps (`unwrap`), if any. */
  private[db] def hikariOf(dataSource: DataSource): Option[HikariDataSource] = dataSource match {
    case hikari: HikariDataSource => Some(hikari)
    case other                    =>
      try
        if (other.isWrapperFor(classOf[HikariDataSource])) Option(other.unwrap(classOf[HikariDataSource]))
        else None
      catch { case NonFatal(_) | _: AbstractMethodError => None }
  }

  /** A HikariCP pool configured from the `db` settings (see [[DatabaseSettings]] for the legacy fallback). */
  def createHikariDataSource(settings: DatabaseSettings): HikariDataSource = {
    val hikari = new HikariConfig()
    settings.dataSourceClassName.foreach(hikari.setDataSourceClassName)
    settings.driver.foreach(hikari.setDriverClassName)
    settings.url.foreach(hikari.setJdbcUrl)
    settings.user.foreach(hikari.setUsername)
    settings.password.foreach(hikari.setPassword)
    settings.properties.foreach { case (key, value) => hikari.addDataSourceProperty(key, value) }
    settings.poolName.foreach(hikari.setPoolName)
    hikari.setMaximumPoolSize(settings.maxConnections)
    hikari.setMinimumIdle(math.min(settings.minConnections, settings.maxConnections))
    hikari.setConnectionTimeout(settings.connectionTimeout)
    hikari.setValidationTimeout(settings.validationTimeout)
    hikari.setIdleTimeout(settings.idleTimeout)
    hikari.setMaxLifetime(settings.maxLifetime)
    hikari.setLeakDetectionThreshold(settings.leakDetectionThreshold)
    settings.keepaliveTime.foreach(hikari.setKeepaliveTime)
    hikari.setInitializationFailTimeout(settings.initializationFailTimeout)
    settings.connectionTestQuery.foreach(hikari.setConnectionTestQuery)
    settings.connectionInitSql.foreach(hikari.setConnectionInitSql)
    settings.catalog.foreach(hikari.setCatalog)
    settings.schema.foreach(hikari.setSchema)
    settings.transactionIsolation.foreach(hikari.setTransactionIsolation)
    settings.readOnly.foreach(hikari.setReadOnly)
    settings.registerMbeans.foreach(hikari.setRegisterMbeans)
    settings.exceptionOverrideClassName.foreach(hikari.setExceptionOverrideClassName)
    settings.isolateInternalQueries.foreach(hikari.setIsolateInternalQueries)
    settings.allowPoolSuspension.foreach(hikari.setAllowPoolSuspension)
    new HikariDataSource(hikari)
  }
}
