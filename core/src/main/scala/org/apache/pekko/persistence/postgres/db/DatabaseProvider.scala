package org.apache.pekko.persistence.postgres.db

import com.typesafe.config.{Config, ConfigObject}
import org.apache.pekko.actor.{ActorSystem, ExtendedActorSystem, Extension, ExtensionId, ExtensionIdProvider}
import org.apache.pekko.persistence.postgres.config.ConfigKeys
import org.apache.pekko.persistence.postgres.util.ConfigOps.*

import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success}

/** Supplies the databases of the plugins: user overridable, configured with
  * `pekko-persistence-postgres.database-provider-fqcn`.
  *
  * The class is instantiated by reflection, through its constructor taking one [[org.apache.pekko.actor.ActorSystem]],
  * and is called from a Pekko extension, so it must be thread safe. An implementation typically builds a
  * `javax.sql.DataSource` (a connection pool) and wraps it with [[PostgresDatabase.apply]]; it may return the same
  * instance to several plugins to share one pool.
  */
trait DatabaseProvider {

  /** Creates or retrieves the database of a plugin.
    * @param config
    *   the plugin's configuration (`postgres-journal`, `postgres-snapshot-store`, `postgres-read-journal`, or the
    *   section of a custom plugin id). A provider of shared databases may ignore it.
    */
  def database(config: Config): PostgresDatabase
}

/** The default provider: a HikariCP pool created from the plugin's `db` block (or, as a configuration fallback, its
  * legacy `slick.db` block), or the data source bound to its `jndiName`; with `use-shared-db = <name>`, the shared
  * database configured under `pekko-persistence-postgres.shared-databases.<name>`, created on first use and closed when
  * the actor system terminates.
  *
  * Plugins that name the same JNDI data source share one database, closed when the actor system terminates: the threads
  * of each would otherwise pin connections of the same pool, which cannot hold them all.
  */
class DefaultDatabaseProvider(system: ActorSystem) extends DatabaseProvider {

  private val sharedDatabases: Map[String, SharedDatabase] = system.settings.config
    .getObject("pekko-persistence-postgres.shared-databases")
    .asScala
    .map {
      // Created on first use only, so a shared database no plugin uses costs nothing
      case (key, confObj: ConfigObject) => key -> new SharedDatabase(key, confObj.toConfig, system)
      case (key, notAnObject)           =>
        throw new RuntimeException(
          s"""Expected "pekko-persistence-postgres.shared-databases.$key" to be a config ConfigObject, but got ${notAnObject
              .valueType()} (${notAnObject.getClass})"""
        )
    }
    .toMap

  // By JNDI name, the database of the plugins that name that data source
  private val jndiDatabases = new ConcurrentHashMap[String, PostgresDatabase]()

  override def database(config: Config): PostgresDatabase =
    config.asOptionalNonEmptyString(ConfigKeys.useSharedDb) match {
      case None =>
        val settings = DatabaseSettings(config)
        PostgresDatabase.jndiNameOf(settings) match {
          case None       => PostgresDatabase.fromSettings(settings, allowShutdown = true)
          case Some(name) =>
            jndiDatabases.computeIfAbsent(
              name,
              _ => {
                val db = PostgresDatabase.fromSettings(settings, allowShutdown = false)
                system.registerOnTermination(db.close())
                db
              }
            )
        }
      case Some(sharedDbName) =>
        sharedDatabases
          .getOrElse(
            sharedDbName,
            throw new RuntimeException(
              s"No shared database is configured under pekko-persistence-postgres.shared-databases.$sharedDbName"
            )
          )
          .database
    }
}

/** A shared database: created on first use, closed when the actor system terminates. */
final private[db] class SharedDatabase(name: String, config: Config, system: ActorSystem) {
  lazy val database: PostgresDatabase = {
    val db = PostgresDatabase.fromSettings(DatabaseSettings.forSharedDatabase(name, config), allowShutdown = false)
    system.registerOnTermination(db.close())
    db
  }
}

object DatabaseExtension extends ExtensionId[DatabaseExtensionImpl] with ExtensionIdProvider {
  override def lookup: DatabaseExtension.type = DatabaseExtension
  override def createExtension(system: ExtendedActorSystem): DatabaseExtensionImpl = new DatabaseExtensionImpl(system)

  private[db] val ProviderKey = "pekko-persistence-postgres.database-provider-fqcn"

  /** The default provider of 0.9.x, which a configuration may name: [[DefaultDatabaseProvider]] replaces it.
    */
  private[db] val LegacyDefaultProvider = "org.apache.pekko.persistence.postgres.db.DefaultSlickDatabaseProvider"
}

/** Gives each plugin its database, through the configured [[DatabaseProvider]]. */
class DatabaseExtensionImpl(system: ExtendedActorSystem) extends Extension {

  private val provider: DatabaseProvider = {
    val configured = system.settings.config.getString(DatabaseExtension.ProviderKey)
    // Configuration fallback: a configuration of 0.9.x may name their default provider explicitly
    val fqcn =
      if (configured == DatabaseExtension.LegacyDefaultProvider) classOf[DefaultDatabaseProvider].getName
      else configured
    val args = List(classOf[ActorSystem] -> system)
    // A provider compiled against the SPI of 0.9.x fails to link: report it like any other failure
    val created =
      try system.dynamicAccess.createInstanceFor[DatabaseProvider](fqcn, args)
      catch { case e: LinkageError => Failure(e) }
    created match {
      case Success(result) => result
      case Failure(t)      =>
        throw new RuntimeException(
          s"Failed to create the database provider $fqcn (${DatabaseExtension.ProviderKey}): it must implement " +
            s"${classOf[DatabaseProvider].getName} and have a constructor taking an ActorSystem. A provider written " +
            "for 0.9.x must be ported to that interface (see MIGRATION.md).",
          t
        )
    }
  }

  /** The database of the plugin configured by `config`. */
  def database(config: Config): PostgresDatabase = provider.database(config)
}
