import sbt.*

object Dependencies {
  val Scala3 = "3.9.0"

  object Libraries {
    object Pekko {
      private val Version = "1.7.1"

      def slf4j = "org.apache.pekko" %% "pekko-slf4j" % Version
      def persistence = "org.apache.pekko" %% "pekko-persistence-query" % Version
      def persistenceTck = "org.apache.pekko" %% "pekko-persistence-tck" % Version
      def testkit = "org.apache.pekko" %% "pekko-testkit" % Version
      def streamTestkit = "org.apache.pekko" %% "pekko-stream-testkit" % Version
    }

    object Misc {
      private val ScaffeineVersion = "5.3.0"
      private val LogbackVersion = "1.6.10"
      private val ScalaTestVersion = "3.2.20"

      def scaffeine = "com.github.blemale" %% "scaffeine" % ScaffeineVersion
      def logback = "ch.qos.logback" % "logback-classic" % LogbackVersion
      def scalatest = "org.scalatest" %% "scalatest" % ScalaTestVersion
    }

    // The database layer: plain JDBC on the PostgreSQL driver (which the plugin uses directly: jsonb as PGobject,
    // int[] parameters, the driver's statements and result sets under the pool's proxies), HikariCP for the pool the
    // default provider creates, circe for the jsonb metadata column.
    object Database {
      private val PostgresqlVersion = "42.7.15"
      private val HikariCPVersion = "7.1.0"
      private val CirceVersion = "0.14.17"

      def postgresql = "org.postgresql" % "postgresql" % PostgresqlVersion
      def hikariCP = "com.zaxxer" % "HikariCP" % HikariCPVersion
      def circeCore = "io.circe" %% "circe-core" % CirceVersion
      def circeParser = "io.circe" %% "circe-parser" % CirceVersion
    }

    val core: Seq[ModuleID] = Seq(
      Pekko.persistence % Provided,
      Misc.scaffeine,
      Database.postgresql,
      Database.hikariCP,
      Database.circeCore,
      Database.circeParser
    )

    val testing: Seq[ModuleID] = Seq(
      Pekko.persistenceTck % Test,
      Pekko.slf4j % Test,
      Pekko.testkit % Test,
      Pekko.streamTestkit % Test,
      Misc.logback % Test,
      Misc.scalatest % Test
    )
  }
}
