package org.apache.pekko.persistence.postgres.db

import com.typesafe.config.{Config, ConfigFactory, ConfigValueFactory}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.persistence.{AtomicWrite, Persistence, PersistentRepr}
import org.apache.pekko.persistence.JournalProtocol.*
import org.apache.pekko.persistence.postgres.SimpleSpec
import org.apache.pekko.persistence.postgres.query.{javadsl, scaladsl}
import org.apache.pekko.persistence.postgres.util.ClasspathResources
import org.apache.pekko.persistence.query.PersistenceQuery
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.testkit.TestProbe

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

object DatabaseProviderSpec {
  val created = new AtomicInteger()
  val closed = new AtomicInteger()
  val readJournalDatabases = new AtomicInteger()

  /** The data sources the test JNDI context binds. */
  @volatile var jndiBindings: Map[String, AnyRef] = Map.empty

  /** A JNDI context factory serving [[jndiBindings]]. */
  class TestInitialContextFactory extends javax.naming.spi.InitialContextFactory {
    override def getInitialContext(environment: java.util.Hashtable[?, ?]): javax.naming.Context =
      new javax.naming.InitialContext(true) {
        override def lookup(name: String): AnyRef =
          jndiBindings.getOrElse(name, throw new javax.naming.NameNotFoundException(name))
      }
  }

  /** A provider handing out a database without a pool, and counting the databases it created and closed. */
  class TestDatabaseProvider(system: ActorSystem) extends DatabaseProvider {
    override def database(config: com.typesafe.config.Config): PostgresDatabase = {
      created.incrementAndGet()
      if (config.hasPath("write-plugin")) readJournalDatabases.incrementAndGet()
      PostgresDatabase(TestDataSources.simple(), config, allowShutdown = true, () => closed.incrementAndGet(): Unit)
    }
  }
}

class DatabaseProviderSpec extends SimpleSpec with ClasspathResources {
  import DatabaseProviderSpec.*

  private def withSystem[A](configName: String, overrides: Map[String, AnyRef] = Map.empty)(f: ActorSystem => A): A =
    withSystemConfig(overrides.foldLeft(ConfigFactory.load(configName)) { case (c, (k, v)) =>
      c.withValue(k, ConfigValueFactory.fromAnyRef(v))
    })(f)

  private def withSystemConfig[A](config: Config)(f: ActorSystem => A): A = {
    val system = ActorSystem("provider-spec", config)
    try f(system)
    finally system.terminate().futureValue(timeout(30.seconds))
  }

  /** Writes events through the journal of `system`, then replays them. */
  private def writeAndReplay(persistenceId: String, events: Int)(implicit system: ActorSystem): Unit = {
    val journal = Persistence(system).journalFor(null)
    val probe = TestProbe()
    val writes = (1 to events).map { n =>
      AtomicWrite(PersistentRepr(s"event-$n", n.toLong, persistenceId, writerUuid = "w"))
    }
    journal ! WriteMessages(writes, probe.ref, 1)
    probe.expectMsg(10.seconds, WriteMessagesSuccessful)
    probe.receiveN(events, 10.seconds)
    journal ! ReplayMessages(1, Long.MaxValue, Long.MaxValue, persistenceId, probe.ref)
    (1 to events).foreach { n =>
      probe.expectMsgType[ReplayedMessage](10.seconds).persistent.payload shouldBe s"event-$n"
    }
    probe.expectMsg(10.seconds, RecoverySuccess(events.toLong))
  }

  "The default provider" should "give each plugin its own database, closed by the plugin" in {
    withSystem("plain-application.conf") { system =>
      val config = system.settings.config
      val journalDb = DatabaseExtension(system).database(config.getConfig("postgres-journal"))
      val snapshotDb = DatabaseExtension(system).database(config.getConfig("postgres-snapshot-store"))
      try {
        journalDb should not be theSameInstanceAs(snapshotDb)
        journalDb.allowShutdown shouldBe true
        journalDb.maxPoolSize shouldBe 20
        journalDb.readers.run(_.isValid(1)).futureValue shouldBe true
      } finally {
        journalDb.close()
        snapshotDb.close()
      }
      journalDb.isClosed shouldBe true
      an[IllegalStateException] should be thrownBy journalDb.readers
    }
  }

  it should "give every plugin using a shared database the same instance, closed when the actor system terminates" in {
    var shared: PostgresDatabase = null
    withSystem("plain-shared-db-application.conf") { system =>
      val config = system.settings.config
      shared = DatabaseExtension(system).database(config.getConfig("postgres-journal"))
      DatabaseExtension(system).database(config.getConfig("postgres-read-journal")) should be theSameInstanceAs shared
      shared.allowShutdown shouldBe false
      shared.maxPoolSize shouldBe 5
      shared.readers.run(_.isValid(1)).futureValue shouldBe true
    }
    shared.isClosed shouldBe true
  }

  it should "fail for a shared database that is not configured" in {
    withSystem("plain-application.conf", Map("postgres-journal.use-shared-db" -> "unknown")) { system =>
      val e = intercept[RuntimeException] {
        DatabaseExtension(system).database(system.settings.config.getConfig("postgres-journal"))
      }
      e.getMessage should include("pekko-persistence-postgres.shared-databases.unknown")
    }
  }

  it should "read the connection settings of a 0.9 configuration from its legacy slick.db block" in {
    // Configuration fallback: a plugin configured the way 0.9.x were, without a db block
    TestDataSources.executeSql(fromClasspathAsString("schema/postgres/plain-schema.sql"))
    val legacy = ConfigFactory.parseString(s"""
        |slick {
        |  profile = "org.apache.pekko.persistence.postgres.db.ExtendedPostgresProfile$$"
        |  db {
        |    connectionPool = "HikariCP"
        |    url = "${TestDataSources.url}"
        |    user = "${TestDataSources.user}"
        |    password = "${TestDataSources.password}"
        |    driver = "org.postgresql.Driver"
        |    queueSize = 10000
        |    keepAliveConnection = on
        |    numThreads = 3
        |    maxConnections = 3
        |    minConnections = 1
        |  }
        |}
        |""".stripMargin)
    val config = ConfigFactory
      .load("plain-application.conf")
      .withoutPath("postgres-journal.db")
      .withValue("postgres-journal.slick", legacy.root.get("slick"))
    withSystemConfig(config) { implicit system =>
      val journalConfig = system.settings.config.getConfig("postgres-journal")
      journalConfig.hasPath("db") shouldBe false
      val database = DatabaseExtension(system).database(journalConfig)
      try database.maxPoolSize shouldBe 3
      finally database.close()
      writeAndReplay("legacy-config-pid", 3)
    }
  }

  it should "create a shared database configured without a URL" in {
    val shared = ConfigFactory.parseString(s"""
        |db {
        |  dataSourceClass = "org.postgresql.ds.PGSimpleDataSource"
        |  maxConnections = 2
        |  minConnections = 1
        |  properties {
        |    url = "${TestDataSources.url}"
        |    user = "${TestDataSources.user}"
        |    password = "${TestDataSources.password}"
        |  }
        |}
        |""".stripMargin)
    val config = ConfigFactory
      .load("plain-shared-db-application.conf")
      .withValue("pekko-persistence-postgres.shared-databases.by-data-source", shared.root)
      .withValue("postgres-journal.use-shared-db", ConfigValueFactory.fromAnyRef("by-data-source"))
    withSystemConfig(config) { system =>
      val database = DatabaseExtension(system).database(system.settings.config.getConfig("postgres-journal"))
      database.maxPoolSize shouldBe 2
      database.readers.run(_.isValid(1)).futureValue shouldBe true
    }
  }

  it should "replace the default provider of 0.9.x when a configuration names that one" in {
    // Configuration fallback
    val legacyDefault = "org.apache.pekko.persistence.postgres.db.DefaultSlickDatabaseProvider"
    withSystem("plain-application.conf", Map("pekko-persistence-postgres.database-provider-fqcn" -> legacyDefault)) {
      system =>
        val database = DatabaseExtension(system).database(system.settings.config.getConfig("postgres-journal"))
        try database.readers.run(_.isValid(1)).futureValue shouldBe true
        finally database.close()
    }
  }

  "A custom provider" should "fail with an explanation when it does not implement the provider interface" in {
    withSystem(
      "plain-application.conf",
      Map("pekko-persistence-postgres.database-provider-fqcn" -> classOf[java.lang.StringBuilder].getName)
    ) { system =>
      val e = intercept[RuntimeException] {
        DatabaseExtension(system).database(system.settings.config.getConfig("postgres-journal"))
      }
      e.getMessage should include(classOf[DatabaseProvider].getName)
    }
  }

  it should "supply the database of the journal: writes, recovery and shutdown" in {
    TestDataSources.executeSql(fromClasspathAsString("schema/postgres/plain-schema.sql"))
    created.set(0)
    closed.set(0)
    withSystem(
      "plain-application.conf",
      Map("pekko-persistence-postgres.database-provider-fqcn" -> classOf[TestDatabaseProvider].getName)
    ) { implicit system =>
      writeAndReplay("provider-pid", 10)
      created.get shouldBe 1
    }
    closed.get shouldBe 1
  }

  it should "supply one database to a read journal, for its Scala and Java APIs" in {
    // Pekko builds both APIs of a read journal plugin together: the Java one must wrap the Scala one rather than open a
    // second database, which a provider naming its pool after the plugin cannot create twice
    TestDataSources.executeSql(fromClasspathAsString("schema/postgres/plain-schema.sql"))
    readJournalDatabases.set(0)
    withSystem(
      "plain-application.conf",
      Map("pekko-persistence-postgres.database-provider-fqcn" -> classOf[TestDatabaseProvider].getName)
    ) { system =>
      val scalaApi = PersistenceQuery(system).readJournalFor[scaladsl.PostgresReadJournal](
        scaladsl.PostgresReadJournal.Identifier
      )
      val javaApi = PersistenceQuery(system).getReadJournalFor(
        classOf[javadsl.PostgresReadJournal],
        scaladsl.PostgresReadJournal.Identifier
      )
      scalaApi.currentPersistenceIds().runWith(Sink.seq)(Materializer(system)).futureValue shouldBe empty
      javaApi should not be null
      readJournalDatabases.get shouldBe 1
    }
  }

  "The default provider" should "give the plugins that name the same JNDI data source one database" in {
    // Regression: each plugin got its own database over the one container pool, whose threads together could pin more
    // connections than the pool holds
    val dataSource = TestDataSources.simple()
    jndiBindings = Map("java:/test/ds" -> dataSource)
    val previous = System.getProperty(javax.naming.Context.INITIAL_CONTEXT_FACTORY)
    System.setProperty(javax.naming.Context.INITIAL_CONTEXT_FACTORY, classOf[TestInitialContextFactory].getName)
    try {
      def jndiConfig(extra: String) = ConfigFactory
        .parseString(s"""
            |postgres-journal.db { jndiName = "java:/test/ds"\n $extra }
            |postgres-snapshot-store.db { jndiName = "java:/test/ds"\n $extra }
            |postgres-read-journal.db.jndiName = "java:/test/ds"
            |""".stripMargin)
        .withFallback(
          ConfigFactory
            .load("plain-application.conf")
            .withoutPath("postgres-journal.db")
            .withoutPath("postgres-snapshot-store.db")
            .withoutPath("postgres-read-journal.db")
        )
      var shared: PostgresDatabase = null
      withSystemConfig(jndiConfig("")) { system =>
        val config = system.settings.config
        shared = DatabaseExtension(system).database(config.getConfig("postgres-journal"))
        DatabaseExtension(system).database(config.getConfig("postgres-snapshot-store")) should be theSameInstanceAs
          shared
        DatabaseExtension(system).database(config.getConfig("postgres-read-journal")) should be theSameInstanceAs
          shared
        shared.dataSource should be theSameInstanceAs dataSource
        shared.allowShutdown shouldBe false
        // its pool size unknown, its threads borrow a connection per operation
        shared.pinsConnections shouldBe false
        shared.readers.run(_.isValid(1)).futureValue shouldBe true
      }
      shared.isClosed shouldBe true
      // told how many connections it may take, it pins them when asked to
      withSystemConfig(jndiConfig("maxConnections = 4\n pin-connections = on")) { system =>
        val database = DatabaseExtension(system).database(system.settings.config.getConfig("postgres-journal"))
        (database.poolSize, database.pinsConnections) shouldBe ((Some(4), true))
      }
    } finally {
      if (previous eq null) System.clearProperty(javax.naming.Context.INITIAL_CONTEXT_FACTORY)
      else System.setProperty(javax.naming.Context.INITIAL_CONTEXT_FACTORY, previous)
      jndiBindings = Map.empty
    }
  }

  "A database" should "name its threads after the HikariCP pool a provider supplies, unless poolName is set" in {
    // Regression: a provider names the pool it creates from its own settings, which the plugin does not read, so the
    // threads of every database it supplied were named after `db`
    val hikari = new com.zaxxer.hikari.HikariConfig()
    hikari.setJdbcUrl(TestDataSources.url)
    hikari.setUsername(TestDataSources.user)
    hikari.setPassword(TestDataSources.password)
    hikari.setMaximumPoolSize(2)
    hikari.setPoolName("provider-pool")
    val pool = new com.zaxxer.hikari.HikariDataSource(hikari)
    def threadName(database: PostgresDatabase): String =
      try database.readers.run(_ => Thread.currentThread().getName).futureValue
      finally database.close()
    try {
      threadName(PostgresDatabase(pool, ConfigFactory.empty, allowShutdown = true, () => ())) should
        startWith("pekko-persistence-postgres-provider-pool-")
      threadName(PostgresDatabase(pool, ConfigFactory.parseString("db.poolName = journal"), true, () => ())) should
        startWith("pekko-persistence-postgres-journal-")
      threadName(PostgresDatabase(TestDataSources.simple(), ConfigFactory.empty, true, () => ())) should
        startWith("pekko-persistence-postgres-db-")
    } finally pool.close()
  }
}
