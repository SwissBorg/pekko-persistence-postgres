package org.apache.pekko.persistence.postgres.db

import java.io.PrintWriter
import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.sql.{Connection, PreparedStatement, ResultSet}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.Logger
import javax.sql.DataSource

/** A data source whose connections, prepared statements and result sets are proxies, as a pool's or a JDBC wrapper's
  * are, recording the columns read through a result set's proxy (`getLong` and the like): none when the rows are read
  * from the driver's own result set.
  */
class ProxiedRowsDataSource(underlying: DataSource) extends DataSource {

  /** The getters called on the proxies of the result sets, oldest first. */
  val columnsRead = new ConcurrentLinkedQueue[String]()

  override def getConnection: Connection = wrap(classOf[Connection], underlying.getConnection)
  override def getConnection(username: String, password: String): Connection =
    wrap(classOf[Connection], underlying.getConnection(username, password))

  private def wrap[A](interface: Class[A], target: A): A =
    interface.cast(
      Proxy.newProxyInstance(
        getClass.getClassLoader,
        Array[Class[?]](interface),
        new InvocationHandler {
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = {
            if (target.isInstanceOf[ResultSet] && method.getName.startsWith("get")) columnsRead.add(method.getName)
            val actualArgs: Array[AnyRef] = if (args eq null) Array.empty[AnyRef] else args
            val result =
              try method.invoke(target, actualArgs*)
              catch { case e: InvocationTargetException => throw e.getCause }
            // Not the results of unwrap: those are the driver's own
            if (method.getName == "unwrap") result
            else
              result match {
                case rs: ResultSet         => wrap(classOf[ResultSet], rs)
                case ps: PreparedStatement => wrap(classOf[PreparedStatement], ps)
                case other                 => other
              }
          }
        }
      )
    )

  override def getLogWriter: PrintWriter = underlying.getLogWriter
  override def setLogWriter(out: PrintWriter): Unit = underlying.setLogWriter(out)
  override def setLoginTimeout(seconds: Int): Unit = underlying.setLoginTimeout(seconds)
  override def getLoginTimeout: Int = underlying.getLoginTimeout
  override def getParentLogger: Logger = underlying.getParentLogger
  override def unwrap[T](iface: Class[T]): T = underlying.unwrap(iface)
  override def isWrapperFor(iface: Class[?]): Boolean = underlying.isWrapperFor(iface)
}
