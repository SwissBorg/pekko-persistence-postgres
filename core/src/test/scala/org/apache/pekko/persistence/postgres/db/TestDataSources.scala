package org.apache.pekko.persistence.postgres.db

import com.typesafe.config.{Config, ConfigFactory}
import com.zaxxer.hikari.{HikariConfig, HikariDataSource, SQLExceptionOverride}
import org.postgresql.ds.PGSimpleDataSource

import java.io.PrintWriter
import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.sql.{Connection, SQLException}
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import javax.sql.DataSource

/** The test database (the `test-database` block of general.conf, which the test runner points at its Postgres with
  * `-Dtest.pg.url`), and data sources over it for the tests of the database layer.
  */
object TestDataSources {
  lazy val config: Config = ConfigFactory.load("plain-application.conf")
  lazy val url: String = config.getString("test-database.url")
  lazy val user: String = config.getString("test-database.user")
  lazy val password: String = config.getString("test-database.password")

  /** A data source without a pool: each borrow opens a new physical connection, each close closes it. */
  def simple(): PGSimpleDataSource = {
    val ds = new PGSimpleDataSource()
    ds.setURL(url)
    ds.setUser(user)
    ds.setPassword(password)
    ds
  }

  /** A HikariCP pool of `size` connections over `underlying`, which opens its connections on demand only: a connection
    * given back is handed out again (the same backend), one discarded (evicted) is replaced by a new one.
    *
    * HikariCP evicts a connection by itself when a statement on it fails with the SQL states it knows (class 08, 57P01,
    * ...). With `evictOnErrors = false` it does not: only the plugin's own discard replaces the connection then, as the
    * tests of that discard need.
    */
  def withPool[A](underlying: DataSource, size: Int = 1, evictOnErrors: Boolean = true)(f: HikariDataSource => A): A = {
    val p = pool(underlying, size, evictOnErrors)
    try f(p)
    finally p.close()
  }

  /** The pool of [[withPool]], for the caller to close. */
  def pool(underlying: DataSource, size: Int = 1, evictOnErrors: Boolean = true): HikariDataSource = {
    val config = new HikariConfig()
    config.setDataSource(underlying)
    config.setMaximumPoolSize(size)
    config.setMinimumIdle(0)
    config.setInitializationFailTimeout(-1)
    if (!evictOnErrors) config.setExceptionOverrideClassName(classOf[NeverEvictOnErrors].getName)
    new HikariDataSource(config)
  }

  def withConnection[A](f: Connection => A): A = {
    val c = simple().getConnection
    try f(c)
    finally c.close()
  }

  def executeSql(sql: String): Unit = withConnection { c =>
    val st = c.createStatement()
    try st.execute(sql)
    finally st.close()
  }

  def queryLongs(sql: String): List[Long] = withConnection { c =>
    val st = c.createStatement()
    try {
      val rs = st.executeQuery(sql)
      var out = List.empty[Long]
      while (rs.next()) out = rs.getLong(1) :: out
      out.reverse
    } finally st.close()
  }
}

/** Keeps HikariCP from evicting a connection on the errors it recognizes: see [[TestDataSources.withPool]]. */
final class NeverEvictOnErrors extends SQLExceptionOverride {
  override def adjudicate(e: SQLException): SQLExceptionOverride.Override = SQLExceptionOverride.Override.DO_NOT_EVICT
}

/** A data source counting the connections borrowed, closed and validated (`isValid`). */
class CountingDataSource(underlying: DataSource) extends DataSource {
  val borrowed = new AtomicInteger()
  val closed = new AtomicInteger()
  val validations = new AtomicInteger()
  // When set, a connection fails its second setNetworkTimeout call: the one restoring the timeout it had
  @volatile var failRestoringNetworkTimeout = false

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
          private val networkTimeoutsSet = new AtomicInteger()
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = {
            method.getName match {
              case "isValid" => validations.incrementAndGet()
              case "close"   => closed.incrementAndGet()
              case "setNetworkTimeout" if networkTimeoutsSet.incrementAndGet() >= 2 && failRestoringNetworkTimeout =>
                throw new java.sql.SQLException("cannot restore the network timeout")
              case _ => ()
            }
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
