package org.apache.pekko.persistence.postgres.db

import java.io.PrintWriter
import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.sql.Connection
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import javax.sql.DataSource
import scala.jdk.CollectionConverters.*

/** A data source recording the calls made on its connections that send statements or control transactions, so that a
  * test can check how many round trips an operation costs and whether it opens a transaction.
  */
class RecordingDataSource(underlying: DataSource) extends DataSource {
  import RecordingDataSource.*

  val borrowed = new AtomicInteger()
  private val calls = new ConcurrentLinkedQueue[String]()
  private val prepared = new ConcurrentLinkedQueue[String]()

  /** The recorded calls, oldest first: `prepareStatement`, `createStatement`, `prepareCall`, `commit`, `rollback`,
    * `setAutoCommit(false)`, `setAutoCommit(true)`.
    */
  def recorded: List[String] = calls.asScala.toList

  /** The texts of the statements prepared, oldest first. */
  def preparedSql: List[String] = prepared.asScala.toList

  def clear(): Unit = {
    calls.clear()
    prepared.clear()
  }

  override def getConnection: Connection = {
    borrowed.incrementAndGet()
    wrap(underlying.getConnection)
  }
  override def getConnection(username: String, password: String): Connection = {
    borrowed.incrementAndGet()
    wrap(underlying.getConnection(username, password))
  }

  private def wrap(connection: Connection): Connection =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array[Class[?]](classOf[Connection]),
        new InvocationHandler {
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = {
            val name = method.getName
            if (name == "setAutoCommit") calls.add(s"setAutoCommit(${args(0)})")
            else if (Recorded.contains(name)) calls.add(name)
            if (name == "prepareStatement") prepared.add(args(0).toString)
            val actualArgs: Array[AnyRef] = if (args eq null) Array.empty[AnyRef] else args
            try method.invoke(connection, actualArgs*)
            catch { case e: InvocationTargetException => throw e.getCause }
          }
        }
      )
      .asInstanceOf[Connection]

  override def getLogWriter: PrintWriter = underlying.getLogWriter
  override def setLogWriter(out: PrintWriter): Unit = underlying.setLogWriter(out)
  override def setLoginTimeout(seconds: Int): Unit = underlying.setLoginTimeout(seconds)
  override def getLoginTimeout: Int = underlying.getLoginTimeout
  override def getParentLogger: Logger = underlying.getParentLogger
  override def unwrap[T](iface: Class[T]): T = underlying.unwrap(iface)
  override def isWrapperFor(iface: Class[?]): Boolean = underlying.isWrapperFor(iface)
}

object RecordingDataSource {
  private val Recorded = Set("prepareStatement", "createStatement", "prepareCall", "commit", "rollback")
}
