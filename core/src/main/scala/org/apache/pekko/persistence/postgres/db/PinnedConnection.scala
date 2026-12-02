package org.apache.pekko.persistence.postgres.db

import com.zaxxer.hikari.HikariDataSource
import org.slf4j.{Logger, LoggerFactory}

import java.sql.{Connection, SQLException}
import java.util.concurrent.Executor
import javax.sql.DataSource
import scala.concurrent.duration.*
import scala.util.control.NonFatal

/** One pooled connection pinned to a plugin thread while it is healthy: the thread keeps it between statements, so it
  * pays neither the pool's borrow nor the validity check a pool runs on a connection that sat idle (HikariCP checks
  * one idle for more than 500 ms, a round trip to the database).
  *
  * To stay as safe as a borrowed connection:
  *   - a connection is validated when it is borrowed: by the pool for HikariCP (it checks connections that sat idle),
  *     with `isValid` otherwise;
  *   - while it is idle, its thread runs `isValid` every `connection-keepalive-interval` ([[maintain]]), off the
  *     critical path, and replaces a connection that fails it;
  *   - a connection pinned for longer than `max-pinned-connection-lifetime` goes back to the pool and another one is
  *     borrowed ([[afterUse]] right after a statement, or [[maintain]] while idle), so the pool's maximum lifetime,
  *     which IAM tokens and failovers rely on, keeps applying;
  *   - after a failure the connection is discarded ([[discard]]: evicted from a HikariCP pool, closed otherwise) and the
  *     next one is a fresh one;
  *   - with a network timeout (the writer lanes), a statement whose answer does not arrive in time fails, instead of
  *     blocking the thread forever on a dead socket.
  *
  * When the pool cannot hold a connection for each of the plugin's threads (see [[PostgresDatabase.pinsConnections]]),
  * `pinning.pin` is false: the thread borrows a connection for each operation and gives it back right after
  * ([[afterUse]]), as a pool's other users do.
  *
  * Not thread safe: only the owning thread uses it.
  */
private[postgres] final class PinnedConnection(dataSource: DataSource, pinning: PinningSettings, owner: String) {
  import PinnedConnection.*

  private val pin: Boolean = pinning.pin
  private val keepaliveIntervalNanos: Long = pinning.keepaliveInterval.toNanos
  private val maxLifetimeNanos: Long = pinning.maxLifetime.toNanos
  private val networkTimeoutMillis: Int =
    pinning.networkTimeout.map(t => math.max(1L, math.min(t.toMillis, Int.MaxValue.toLong)).toInt).getOrElse(0)

  private var connection: Connection = _
  private var pinnedAt: Long = 0L
  private var lastUsed: Long = 0L
  // The connection's network timeout before this thread set its own, restored when the connection goes back
  private var previousNetworkTimeout: Int = -1

  private val validateOnBorrow: Boolean = !dataSource.isInstanceOf[HikariDataSource]
  private val validationTimeoutSeconds: Int = math.max(1L, (pinning.validationTimeout.toMillis + 999) / 1000).toInt

  /** The pinned connection, borrowed first when there is none. Throws when no connection can be borrowed. */
  def get(): Connection = {
    if (connection eq null) borrow()
    connection
  }

  def isPinned: Boolean = connection ne null

  /** Borrows a connection now if none is pinned, logging instead of throwing when that fails. Does nothing when the
    * thread does not pin connections.
    */
  def ensureQuietly(): Unit =
    if (pin && (connection eq null)) {
      try borrow()
      catch {
        case NonFatal(e) => log.warn(s"$owner could not borrow a connection, it will retry: ${e.getMessage}")
      }
    }

  /** Call right after the connection was used successfully: rotates it when it has been pinned too long, or gives it
    * back when the thread does not pin connections.
    */
  def afterUse(now: Long): Unit = {
    lastUsed = now
    if (connection ne null) {
      if (!pin) release()
      else if (now - pinnedAt >= maxLifetimeNanos) {
        release()
        ensureQuietly()
      }
    }
  }

  /** Whether [[afterUse]] would replace the connection, pinned for too long: a borrow, which may wait. */
  def rotationDue(now: Long): Boolean = pin && (connection ne null) && now - pinnedAt >= maxLifetimeNanos

  /** Call when the thread had nothing to do: borrows a connection if none is pinned, rotates one pinned too long, and
    * checks one idle for a keepalive interval.
    */
  def maintain(now: Long): Unit =
    if (!pin) ()
    else if (connection eq null) ensureQuietly()
    else if (now - pinnedAt >= maxLifetimeNanos) {
      release()
      ensureQuietly()
    } else if (now - lastUsed >= keepaliveIntervalNanos) {
      val valid =
        try connection.isValid(validationTimeoutSeconds)
        catch { case NonFatal(_) => false }
      if (valid) lastUsed = System.nanoTime()
      else {
        log.warn(s"$owner discards a pinned connection that failed its keepalive check")
        discard()
        ensureQuietly()
      }
    }

  /** Nanoseconds until [[maintain]] has something to do. */
  def nanosUntilMaintenance(now: Long): Long =
    if (!pin) IdleWaitNanos
    else if (connection eq null) RetryBorrowNanos
    else math.max(MinWaitNanos, math.min(lastUsed + keepaliveIntervalNanos, pinnedAt + maxLifetimeNanos) - now)

  /** Returns the connection to the pool. A connection whose network timeout cannot be restored is discarded instead:
    * its state is unknown, and returning it would hand this thread's timeout to the pool's next user. Either way the
    * connection leaves this thread, so its pool slot is never lost.
    */
  def release(): Unit =
    if (connection ne null) {
      val restored =
        try {
          if (previousNetworkTimeout >= 0) connection.setNetworkTimeout(DirectExecutor, previousNetworkTimeout)
          true
        } catch {
          case NonFatal(e) =>
            log.debug(s"$owner failed to restore the network timeout of a connection, it discards it", e)
            false
        }
      if (!restored) discard()
      else {
        val c = connection
        connection = null
        try c.close()
        catch { case NonFatal(e) => log.debug(s"$owner failed to return a connection to the pool", e) }
      }
    }

  /** Drops the connection after a failure: evicted from a HikariCP pool, so that no one gets it back, closed
    * otherwise.
    */
  def discard(): Unit =
    if (connection ne null) {
      val c = connection
      connection = null
      try {
        dataSource match {
          case hikari: HikariDataSource => hikari.evictConnection(c)
          case _                        => c.close()
        }
      } catch { case NonFatal(e) => log.debug(s"$owner failed to discard a connection", e) }
    }

  private def borrow(): Unit = {
    val c = dataSource.getConnection()
    var previousTimeout = -1
    try {
      if (!c.getAutoCommit) c.setAutoCommit(true)
      if (validateOnBorrow && !c.isValid(validationTimeoutSeconds))
        throw new SQLException(s"$owner borrowed a connection that is not valid")
      if (networkTimeoutMillis > 0) previousTimeout = setNetworkTimeout(c)
    } catch {
      case NonFatal(e) =>
        try c.close()
        catch { case NonFatal(_) => () }
        throw e
    }
    val now = System.nanoTime()
    connection = c
    previousNetworkTimeout = previousTimeout
    pinnedAt = now
    lastUsed = now
  }

  // Sets the network timeout of `c` (no round trip: the driver sets its socket's timeout); returns the previous one,
  // -1 when the driver does not support it
  private def setNetworkTimeout(c: Connection): Int =
    try {
      val previous = c.getNetworkTimeout
      c.setNetworkTimeout(DirectExecutor, networkTimeoutMillis)
      previous
    } catch {
      case e @ (NonFatal(_) | _: AbstractMethodError) =>
        if (!networkTimeoutUnsupportedLogged) {
          networkTimeoutUnsupportedLogged = true
          log.warn(
            s"$owner cannot set a network timeout on its connections: a statement that never gets an answer may " +
              "block it",
            e
          )
        }
        -1
    }
}

/** How the plugin's threads keep their pinned connections: see [[DatabaseSettings]] for the settings they come from.
  *
  * @param keepaliveInterval
  *   an idle connection is checked this often
  * @param maxLifetime
  *   a connection pinned for longer is returned to the pool and replaced
  * @param validationTimeout
  *   how long a validity check may take
  * @param pin
  *   whether the threads keep their connections between operations; when false they borrow one for each operation
  * @param networkTimeout
  *   the network timeout set on the connections, if any: a statement whose answer does not arrive in time fails and
  *   the connection is discarded
  */
final case class PinningSettings(
    keepaliveInterval: FiniteDuration,
    maxLifetime: FiniteDuration,
    validationTimeout: FiniteDuration,
    pin: Boolean = true,
    networkTimeout: Option[FiniteDuration] = None
)

object PinningSettings {

  /** The settings of `settings`, with the pinned lifetime capped at half the pool's maximum connection lifetime when the
    * data source is a HikariCP pool: a connection in use is never retired by HikariCP, so a pinned one must go back to
    * the pool in time.
    */
  def apply(settings: DatabaseSettings, dataSource: DataSource): PinningSettings = {
    val maxLifetime = PostgresDatabase.hikariOf(dataSource) match {
      case Some(hikari) if hikari.getMaxLifetime > 0 =>
        settings.maxPinnedConnectionLifetime.min((hikari.getMaxLifetime / 2).millis)
      case _ => settings.maxPinnedConnectionLifetime
    }
    PinningSettings(settings.connectionKeepaliveInterval, maxLifetime, settings.validationTimeout.millis)
  }
}

private[postgres] object PinnedConnection {
  private val log: Logger = LoggerFactory.getLogger(classOf[PinnedConnection])

  /** How soon a thread without a connection (the database was unreachable) tries to borrow one again. */
  private val RetryBorrowNanos: Long = 1000L * 1000 * 1000
  private val MinWaitNanos: Long = 1000L * 1000
  /** How long a thread that does not pin connections waits for work before it looks again (it has nothing to keep). */
  private val IdleWaitNanos: Long = 60L * 1000 * 1000 * 1000

  /** Runs the driver's network timeout tasks, if any, on the calling thread. */
  private[db] val DirectExecutor: Executor = (command: Runnable) => command.run()

  @volatile private var networkTimeoutUnsupportedLogged = false
}
