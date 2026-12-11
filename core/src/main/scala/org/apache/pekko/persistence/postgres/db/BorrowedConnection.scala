package org.apache.pekko.persistence.postgres.db

import com.zaxxer.hikari.HikariDataSource
import org.slf4j.{Logger, LoggerFactory}

import java.sql.{Connection, SQLException}
import java.util.concurrent.Executor
import javax.sql.DataSource
import scala.concurrent.duration.*
import scala.util.control.NonFatal

/** The connection a plugin thread (a writer lane or a reader) borrows from the pool for one operation (a lane: for one
  * batch) and gives back right after it, like any other user of the pool:
  *   - a connection is validated when it is borrowed: by the pool for HikariCP (it checks a connection that sat idle
  *     for more than 500 ms), with `isValid` otherwise;
  *   - it is in auto-commit mode while the thread has it;
  *   - with a network timeout (the writer lanes), a statement whose answer does not arrive in time fails, instead of
  *     blocking the thread forever on a dead socket; the connection's previous timeout is restored before it goes back;
  *   - after a failure the connection is discarded ([[discard]]: evicted from a HikariCP pool, closed otherwise), so
  *     the pool's next user gets another one.
  *
  * Not thread safe: only the owning thread uses it.
  */
final private[postgres] class BorrowedConnection(
    dataSource: DataSource,
    validationTimeout: FiniteDuration,
    networkTimeout: Option[FiniteDuration],
    owner: String
) {
  import BorrowedConnection.*

  private val networkTimeoutMillis: Int =
    networkTimeout.map(t => math.max(1L, math.min(t.toMillis, Int.MaxValue.toLong)).toInt).getOrElse(0)

  private var connection: Connection = _
  // The connection's network timeout before this thread set its own, restored when the connection goes back
  private var previousNetworkTimeout: Int = -1

  private val validateOnBorrow: Boolean = !dataSource.isInstanceOf[HikariDataSource]
  private val validationTimeoutSeconds: Int = math.max(1L, (validationTimeout.toMillis + 999) / 1000).toInt

  /** The borrowed connection, borrowed first when there is none. Throws when no connection can be borrowed. */
  def get(): Connection = {
    if (connection eq null) borrow()
    connection
  }

  def isBorrowed: Boolean = connection ne null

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

  /** Drops the connection after a failure: evicted from a HikariCP pool, so that no one gets it back, closed otherwise.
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
    connection = c
    previousNetworkTimeout = previousTimeout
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

private[postgres] object BorrowedConnection {
  private val log: Logger = LoggerFactory.getLogger(classOf[BorrowedConnection])

  /** Runs the driver's network timeout tasks, if any, on the calling thread. */
  private[db] val DirectExecutor: Executor = (command: Runnable) => command.run()

  @volatile private var networkTimeoutUnsupportedLogged = false
}
