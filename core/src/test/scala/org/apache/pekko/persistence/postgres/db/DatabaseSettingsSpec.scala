package org.apache.pekko.persistence.postgres.db

import com.typesafe.config.ConfigFactory
import org.apache.pekko.persistence.postgres.SimpleSpec

import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class DatabaseSettingsSpec extends SimpleSpec {

  "Database settings" should "be read from the db block" in {
    val settings = DatabaseSettings(ConfigFactory.parseString("""
        |db {
        |  url = "jdbc:postgresql://db:5432/journal"
        |  user = "u"
        |  password = "p"
        |  maxConnections = 7
        |  minConnections = 2
        |  connectionTimeout = 3s
        |  poolName = "journal"
        |  writer-lanes = 3
        |  reader-threads = 5
        |  properties { reWriteBatchedInserts = true }
        |}
        |""".stripMargin))
    settings.url shouldBe Some("jdbc:postgresql://db:5432/journal")
    settings.user shouldBe Some("u")
    settings.password shouldBe Some("p")
    settings.maxConnections shouldBe 7
    settings.minConnections shouldBe 2
    settings.connectionTimeout shouldBe 3000L
    settings.poolName shouldBe Some("journal")
    settings.writerLanes shouldBe Some(3)
    settings.readerThreads shouldBe Some(5)
    settings.removedKeys shouldBe Nil
    settings.properties shouldBe Map("reWriteBatchedInserts" -> "true")
  }

  it should "fall back to the legacy slick.db block, key by key" in {
    val settings = DatabaseSettings(ConfigFactory.parseString("""
        |db {
        |  maxConnections = 4
        |}
        |slick {
        |  profile = "slick.jdbc.PostgresProfile$"
        |  db {
        |    url = "jdbc:postgresql://legacy:5432/journal"
        |    user = "legacy"
        |    maxConnections = 20
        |    numThreads = 12
        |    connectionTimeout = 180000
        |  }
        |}
        |""".stripMargin))
    settings.url shouldBe Some("jdbc:postgresql://legacy:5432/journal")
    settings.user shouldBe Some("legacy")
    settings.maxConnections shouldBe 4
    // numThreads is ignored: the 0.9 reference configuration set minConnections (and maxConnections) to 20
    settings.minConnections shouldBe 20
    settings.connectionTimeout shouldBe 180000L
  }

  it should "keep the pool size of a legacy plugin block that only sets numThreads, as 0.9.x did" in {
    // Regression: numThreads became the pool size, where the 0.9 reference configuration kept it at 20
    val legacy = DatabaseSettings(ConfigFactory.parseString("slick.db { numThreads = 50 }"))
    (legacy.maxConnections, legacy.minConnections, legacy.configuredMaxConnections) shouldBe ((20, 20, None))
    val small = DatabaseSettings(ConfigFactory.parseString("slick.db { numThreads = 4 }"))
    (small.maxConnections, small.minConnections) shouldBe ((20, 20))
    // a shared database the 0.9 reference configuration did not define took its pool size from numThreads (Slick)
    val shared = DatabaseSettings.forSharedDatabase("mine", ConfigFactory.parseString("db { numThreads = 6 }"))
    (shared.maxConnections, shared.minConnections, shared.configuredMaxConnections) shouldBe ((6, 6, Some(6)))
    // ... except the one named slick, which it defined with a pool of 20
    val slick = DatabaseSettings.forSharedDatabase("slick", ConfigFactory.parseString("db { numThreads = 6 }"))
    (slick.maxConnections, slick.minConnections) shouldBe ((20, 20))
    val sharedSized = DatabaseSettings.forSharedDatabase(
      "mine",
      ConfigFactory.parseString("db { numThreads = 6, maxConnections = 3, minConnections = 1 }")
    )
    (sharedSized.maxConnections, sharedSized.minConnections) shouldBe ((3, 1))
  }

  it should "let the db block win over the legacy block whatever the names used in each" in {
    // Regression: the blocks were merged before the aliases were resolved, so a legacy name in slick.db won over the
    // HikariCP name in db
    val settings = DatabaseSettings(ConfigFactory.parseString("""
        |db {
        |  jdbcUrl = "jdbc:postgresql://new-host/journal"
        |  username = "new"
        |  maximumPoolSize = 10
        |  minimumIdle = 2
        |  driverClassName = "org.postgresql.Driver"
        |  transactionIsolation = "TRANSACTION_SERIALIZABLE"
        |  initializationFailTimeout = 5s
        |}
        |slick.db {
        |  url = "jdbc:postgresql://old-host/journal"
        |  user = "old"
        |  maxConnections = 20
        |  minConnections = 20
        |  driver = "org.example.Driver"
        |  isolation = READ_COMMITTED
        |  initializationFailFast = false
        |}
        |""".stripMargin))
    settings.url shouldBe Some("jdbc:postgresql://new-host/journal")
    settings.user shouldBe Some("new")
    settings.maxConnections shouldBe 10
    settings.minConnections shouldBe 2
    settings.driver shouldBe Some("org.postgresql.Driver")
    settings.transactionIsolation shouldBe Some("TRANSACTION_SERIALIZABLE")
    settings.initializationFailTimeout shouldBe 5000L
    // within one block, the HikariCP name wins, as with Slick
    DatabaseSettings(ConfigFactory.parseString("slick.db { url = a, jdbcUrl = b }")).url shouldBe Some("b")
  }

  it should "read the HikariCP settings Slick passed on, the network timeout of the lanes and the queue size" in {
    val settings = DatabaseSettings(ConfigFactory.parseString("""
        |slick.db {
        |  url = "jdbc:postgresql://localhost:1/none"
        |  minConnections = 0
        |  exceptionOverrideClassName = "org.apache.pekko.persistence.postgres.db.TestExceptionOverride"
        |  isolateInternalQueries = true
        |  allowPoolSuspension = true
        |  queueSize = 500
        |}
        |db.writer-network-timeout = 3s
        |""".stripMargin))
    settings.exceptionOverrideClassName shouldBe Some(classOf[TestExceptionOverride].getName)
    settings.isolateInternalQueries shouldBe Some(true)
    settings.allowPoolSuspension shouldBe Some(true)
    settings.readerQueueSize shouldBe 500
    settings.writerNetworkTimeout shouldBe Some(3.seconds)
    DatabaseSettings(ConfigFactory.parseString("db.writer-network-timeout = 0")).writerNetworkTimeout shouldBe None
    val hikari = PostgresDatabase.createHikariDataSource(settings)
    try {
      hikari.getExceptionOverrideClassName shouldBe classOf[TestExceptionOverride].getName
      hikari.isIsolateInternalQueries shouldBe true
      hikari.isAllowPoolSuspension shouldBe true
    } finally hikari.close()
  }

  it should "accept the HikariCP names" in {
    val settings = DatabaseSettings(ConfigFactory.parseString("""
        |db {
        |  jdbcUrl = "jdbc:postgresql://db:5432/journal"
        |  username = "u"
        |  maximumPoolSize = 3
        |  minimumIdle = 1
        |}
        |""".stripMargin))
    settings.url shouldBe Some("jdbc:postgresql://db:5432/journal")
    settings.user shouldBe Some("u")
    settings.maxConnections shouldBe 3
    settings.minConnections shouldBe 1
  }

  it should "read jndiName from the db block, from slick, or from a shared database block" in {
    DatabaseSettings(ConfigFactory.parseString("db.jndiName = a")).jndiName shouldBe Some("a")
    DatabaseSettings(ConfigFactory.parseString("slick.jndiName = b")).jndiName shouldBe Some("b")
    DatabaseSettings(ConfigFactory.parseString("jndiName = c")).jndiName shouldBe Some("c")
    DatabaseSettings(ConfigFactory.empty).jndiName shouldBe None
  }

  it should "default the pool settings as the reference configuration of 0.9.x did" in {
    val settings = DatabaseSettings(ConfigFactory.empty)
    settings.maxConnections shouldBe 20
    settings.minConnections shouldBe 20
    settings.connectionTimeout shouldBe 180000L
    settings.validationTimeout shouldBe 5000L
    settings.idleTimeout shouldBe 600000L
    settings.maxLifetime shouldBe 1800000L
    settings.leakDetectionThreshold shouldBe 0L
    settings.initializationFailTimeout shouldBe -1L
  }

  it should "read the transaction isolation under both names, with or without HikariCP's prefix" in {
    DatabaseSettings(ConfigFactory.parseString("slick.db.isolation = READ_COMMITTED")).transactionIsolation shouldBe
      Some("TRANSACTION_READ_COMMITTED")
    DatabaseSettings(ConfigFactory.parseString("db.isolation = TRANSACTION_SERIALIZABLE")).transactionIsolation shouldBe
      Some("TRANSACTION_SERIALIZABLE")
    DatabaseSettings(
      ConfigFactory.parseString("db.transactionIsolation = TRANSACTION_REPEATABLE_READ")
    ).transactionIsolation shouldBe Some("TRANSACTION_REPEATABLE_READ")
    // As Slick read it in 0.9.x: the level without the prefix under HikariCP's name too
    DatabaseSettings(
      ConfigFactory.parseString("slick.db.transactionIsolation = READ_COMMITTED")
    ).transactionIsolation shouldBe Some("TRANSACTION_READ_COMMITTED")
    DatabaseSettings(ConfigFactory.empty).transactionIsolation shouldBe None
  }

  it should "pass HikariCP every isolation level it accepts, prefixed or numeric, in any case" in {
    def level(value: String): Int = {
      val name =
        DatabaseSettings(ConfigFactory.parseString(s"db.transactionIsolation = \"$value\"")).transactionIsolation
      com.zaxxer.hikari.util.UtilityElf.getTransactionIsolation(name.get)
    }
    val readCommitted = java.sql.Connection.TRANSACTION_READ_COMMITTED
    // the level as Slick took it, HikariCP's own name in any case, and its numeric value
    List("READ_COMMITTED", "read_committed", "TRANSACTION_READ_COMMITTED", "transaction_read_committed", "2")
      .foreach(value => withClue(value)(level(value) shouldBe readCommitted))
  }

  it should "default the plugin threads settings" in {
    val settings = DatabaseSettings(ConfigFactory.empty)
    settings.writerLanes shouldBe None
    settings.readerThreads shouldBe None
    settings.maxConnections shouldBe DatabaseSettings.DefaultMaxConnections
    settings.configuredMaxConnections shouldBe None
    // off by default: an INSERT given up on could still commit after its writes were reported failed
    settings.writerNetworkTimeout shouldBe None
    settings.readerQueueSize shouldBe DatabaseSettings.DefaultQueueSize
  }

  private def database(dataSource: javax.sql.DataSource, settings: String): PostgresDatabase =
    PostgresDatabase(dataSource, ConfigFactory.parseString(s"db { $settings }"), allowShutdown = true, () => ())

  "A database" should "size its lanes from the pool, and run 8 readers unless told otherwise" in {
    def sized(maxConnections: Int, extra: String = "") = {
      val db = database(TestDataSources.simple(), s"maxConnections = $maxConnections\n $extra")
      (db.writerLaneCount, db.readerThreadCount)
    }
    sized(10) shouldBe ((2, 8))
    sized(20) shouldBe ((4, 8))
    sized(5) shouldBe ((2, 8))
    sized(3) shouldBe ((1, 8))
    sized(1) shouldBe ((1, 8))
    sized(10, "writer-lanes = 1\nreader-threads = 6") shouldBe ((1, 6))
    // configured counts are kept as they are, beyond the pool too: a warning says so once they start
    sized(10, "writer-lanes = 10\nreader-threads = 20") shouldBe ((10, 20))
  }

  it should "know the pool size of a data source only when told, or from a HikariCP pool, also wrapped" in {
    // Regression: the pool size of a JNDI data source was taken to be 20
    database(TestDataSources.simple(), "").poolSize shouldBe None
    database(TestDataSources.simple(), "maxConnections = 6").poolSize shouldBe Some(6)
    val hikari = new com.zaxxer.hikari.HikariDataSource()
    hikari.setMaximumPoolSize(3)
    val wrapper = new CountingDataSource(TestDataSources.simple()) {
      override def unwrap[T](iface: Class[T]): T =
        if (iface.isInstance(hikari)) iface.cast(hikari) else super.unwrap(iface)
      override def isWrapperFor(iface: Class[?]): Boolean = iface.isInstance(hikari) || super.isWrapperFor(iface)
    }
    try {
      val direct = database(hikari, "maxConnections = 50")
      (direct.poolSize, direct.writerLaneCount) shouldBe ((Some(3), 1))
      database(wrapper, "").poolSize shouldBe Some(3)
    } finally hikari.close()
  }

  it should "warn once that the settings of pinned connections no longer exist" in {
    val removed = databaseWarnings(
      createAndClose("db { maxConnections = 4, pin-connections = on, max-pinned-connection-lifetime = 1m }")
    ).filter(_.contains("no longer read"))
    removed should have size 1
    removed.head should include("pin-connections, max-pinned-connection-lifetime are no longer read")
    databaseWarnings(createAndClose("db.maxConnections = 4")).filter(_.contains("no longer read")) shouldBe empty
  }

  "The legacy fallback" should "be absent without a slick block, and for a shared database" in {
    DatabaseSettings(ConfigFactory.parseString("db.url = a")).legacyFallback shouldBe None
    val shared = DatabaseSettings.forSharedDatabase("s", ConfigFactory.parseString("db.url = a, slick.db.url = b"))
    shared.legacyFallback shouldBe None
  }

  it should "name the keys still read from slick, and those nothing reads any more" in {
    val settings = DatabaseSettings(ConfigFactory.parseString("""
        |db {
        |  jdbcUrl = "jdbc:postgresql://new:5432/journal"
        |  properties { a = 3 }
        |}
        |slick {
        |  profile = "slick.jdbc.PostgresProfile$"
        |  jndiName = "java:/legacy"
        |  db {
        |    url = "jdbc:postgresql://old:5432/journal"
        |    user = "u"
        |    password = "secret-value"
        |    numThreads = 8
        |    maxConnections = 7
        |    properties { a = 1, b = 2 }
        |  }
        |}
        |""".stripMargin))
    val fallback = settings.legacyFallback.get
    fallback.keysRead shouldBe List(
      "slick.db.maxConnections",
      "slick.db.password",
      "slick.db.properties.b",
      "slick.db.user",
      "slick.jndiName"
    )
    // url is set in db as jdbcUrl, properties.a in db too; numThreads and profile only configured Slick
    fallback.keysUnused shouldBe List("slick.db.numThreads", "slick.db.properties.a", "slick.db.url", "slick.profile")
    fallback.message should include("slick.db.maxConnections")
    fallback.message should include("can be removed")
    // names only, never values
    fallback.message should not include "secret-value"
    fallback.message should not include "old:5432"
    // the values still come from the right block
    (settings.url, settings.user, settings.maxConnections, settings.properties) shouldBe
      ((Some("jdbc:postgresql://new:5432/journal"), Some("u"), 7, Map("a" -> "3", "b" -> "2")))
  }

  it should "count a jndiName set in db as unused in slick, and report a slick block that is no longer read" in {
    val fallback = DatabaseSettings(
      ConfigFactory.parseString("db { url = a, jndiName = b }, slick { jndiName = c, db.numThreads = 4 }")
    ).legacyFallback.get
    fallback.keysRead shouldBe Nil
    fallback.keysUnused shouldBe List("slick.db.numThreads", "slick.jndiName")
    fallback.message should startWith("its legacy slick block")
  }

  it should "tell the keys only a database provider reads from those the plugin reads, in a provider's config" in {
    // Regression: every key of slick.db missing from db was reported as read by the plugin, and slick.poolName, which
    // a database provider reads, as unused
    val fallback = DatabaseSettings(ConfigFactory.parseString("""
        |slick {
        |  profile = "org.apache.pekko.persistence.postgres.db.ExtendedPostgresProfile$"
        |  poolName = "journal-writer"
        |  db {
        |    connection { host = "aurora", database = "journal", user = "u", password = "secret-value" }
        |    hikari { maximum-pool-size = 10, minimum-idle = 1 }
        |    doobie { transactor-thread-pool-size = 10 }
        |    queueSize = 10000
        |  }
        |}
        |""".stripMargin)).legacyFallback.get
    fallback.keysRead shouldBe List("slick.db.queueSize")
    fallback.keysForProvider shouldBe
      List("slick.db.connection", "slick.db.doobie", "slick.db.hikari", "slick.poolName")
    fallback.keysUnused shouldBe List("slick.profile")
    fallback.message should include("which the plugin does not read itself")
    fallback.message should not include "secret-value"
  }

  it should "not report a provider's key as unused when the db block sets it too" in {
    // A provider may read its pool settings from slick.db while its connection is there: slick.db.hikari is then the
    // block in use, db.hikari the one it ignores
    val fallback = DatabaseSettings(
      ConfigFactory.parseString(
        "db { writer-lanes = 4, hikari.maximum-pool-size = 20 }, " +
          "slick.db { connection.database = journal, hikari.maximum-pool-size = 10 }"
      )
    ).legacyFallback.get
    fallback.keysForProvider shouldBe List("slick.db.connection", "slick.db.hikari")
    fallback.keysUnused shouldBe Nil
  }

  it should "report the removed settings of pinned connections as unused in slick.db" in {
    val fallback =
      DatabaseSettings(ConfigFactory.parseString("db.url = a, slick.db { pin-connections = on }")).legacyFallback.get
    (fallback.keysRead, fallback.keysUnused) shouldBe ((Nil, List("slick.db.pin-connections")))
  }

  // The warnings PostgresDatabase logs while `f` runs, whatever the test logging configuration filters
  private def databaseWarnings(f: => Unit): List[String] = {
    import ch.qos.logback.classic.{Level, Logger as LogbackLogger}
    import ch.qos.logback.classic.spi.ILoggingEvent
    import ch.qos.logback.core.read.ListAppender
    val logger = org.slf4j.LoggerFactory.getLogger(classOf[PostgresDatabase]).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]
    appender.start()
    val level = logger.getLevel
    logger.setLevel(Level.WARN)
    logger.addAppender(appender)
    try {
      f
      appender.list
        .toArray(Array.empty[ILoggingEvent])
        .toList
        .filter(_.getLevel == Level.WARN)
        .map(_.getFormattedMessage)
    } finally {
      logger.detachAppender(appender)
      logger.setLevel(level)
    }
  }

  private def createAndClose(config: String): Unit =
    PostgresDatabase(TestDataSources.simple(), ConfigFactory.parseString(config), allowShutdown = true, () => ())
      .close()

  it should "be logged once when the database is created" in {
    val legacy = databaseWarnings(createAndClose("db.maxConnections = 4, slick.db { url = a, user = u }"))
      .filter(_.contains("legacy slick block"))
    legacy should have size 1
    legacy.head should include("slick.db.url, slick.db.user")
    // nothing for a configuration without a slick block
    databaseWarnings(createAndClose("db.maxConnections = 4")).filter(_.contains("legacy slick block")) shouldBe empty
  }

  "A database whose threads borrow their connections" should "warn when its lanes and readers exceed its pool, once they start" in {
    def oversubscribed(config: String, withLanes: Boolean = true): List[String] =
      databaseWarnings {
        val db =
          PostgresDatabase(TestDataSources.simple(), ConfigFactory.parseString(config), allowShutdown = true, () => ())
        try {
          if (withLanes) db.writerLanes
          db.readers
        } finally db.close()
      }.filter(_.contains("may borrow more connections"))
    val warnings = oversubscribed("db { maxConnections = 10, writer-lanes = 4 }")
    warnings should have size 1
    warnings.head should include("4 writer lanes and up to 8 reader threads")
    oversubscribed("db { maxConnections = 10, reader-threads = 12 }") should have size 1
    // the defaults too: 2 lanes and 8 readers on a pool of 4
    oversubscribed("db { maxConnections = 4 }").map(_.contains("2 writer lanes and up to 8 reader threads")) shouldBe
      List(true)
    // without lanes (a snapshot store's database), the readers alone
    oversubscribed("db { maxConnections = 4 }", withLanes = false).map(
      _.contains("its up to 8 reader threads")
    ) shouldBe
      List(true)
    // within the pool
    oversubscribed("db { maxConnections = 10, writer-lanes = 2 }") shouldBe empty
    oversubscribed("db { maxConnections = 10 }") shouldBe empty
    oversubscribed("db { maxConnections = 8 }", withLanes = false) shouldBe empty
  }

  "A database's stats" should "report no lanes and the readers at zero before they start, without starting them" in {
    val db = PostgresDatabase(
      TestDataSources.simple(),
      ConfigFactory.parseString("db { poolName = stats-test, maxConnections = 6, reader-threads = 3 }"),
      allowShutdown = true,
      () => ()
    )
    try {
      val before = db.stats
      before.lanes shouldBe empty
      (before.readers.maxThreads, before.readers.startedThreads, before.readers.tasks) shouldBe (3, 0, 0L)
      Thread.getAllStackTraces.keySet.asScala.exists(_.getName.contains("-stats-test-")) shouldBe false
      Await.result(db.readers.run(_ => 1), 10.seconds) shouldBe 1
      db.writerLanes
      eventually(db.stats.readers.tasks shouldBe 1L)
      db.stats.lanes.map(_.index) shouldBe (0 until db.writerLaneCount)
    } finally db.close()
  }
}

/** An exception override for the pool, standing in for the AWS JDBC wrapper's (which a pool sets through its
  * `exceptionOverrideClassName`): the wrapper is not a dependency of the plugin.
  */
class TestExceptionOverride extends com.zaxxer.hikari.SQLExceptionOverride
