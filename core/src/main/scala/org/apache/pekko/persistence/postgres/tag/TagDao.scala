package org.apache.pekko.persistence.postgres.tag

import org.apache.pekko.persistence.postgres.config.TagsTableConfiguration
import org.apache.pekko.persistence.postgres.db.{Jdbc, PostgresDatabase}

import java.sql.{Connection, ResultSet}
import scala.concurrent.{ExecutionContext, Future}

trait TagDao {

  def find(tagName: String): Future[Option[Int]]

  def insert(tagName: String): Future[Int]

  /** The id of a tag, assigned first if the tag has none. One attempt: it may fail when another writer inserts the same
    * tag at the same time, and the caller retries. By default [[find]], then [[insert]] when the tag is missing.
    */
  def findOrInsert(tagName: String): Future[Int] =
    find(tagName).flatMap {
      case Some(id) => Future.successful(id)
      case None     => insert(tagName)
    }(ExecutionContext.parasitic)
}

/** The tags table on the plugin's database. Every call is one statement in auto-commit mode, on one of the database's
  * reader threads (a pinned connection: no pool borrow, so no validity check after an idle period). In particular
  * [[findOrInsert]], which resolves a tag used for the first time, is one round trip whether the tag exists or not.
  */
class SimpleTagDao(database: PostgresDatabase, tagsTableCfg: TagsTableConfiguration) extends TagDao {
  private val queries = new EventTagQueries(tagsTableCfg)
  private val readId: ResultSet => Int = _.getInt(1)

  def find(tagName: String): Future[Option[Int]] =
    database.readers.run(selectId(_, tagName))

  def insert(tagName: String): Future[Int] =
    database.readers.run { connection =>
      Jdbc
        .option(connection, queries.insert)(_.setString(1, tagName))(readId)
        .getOrElse(throw new IllegalStateException(s"The insert of the tag '$tagName' returned no id"))
    }

  override def findOrInsert(tagName: String): Future[Int] =
    database.readers.run { connection =>
      val id = Jdbc.option(connection, queries.findOrInsert) { ps =>
        ps.setString(1, tagName)
        ps.setString(2, tagName)
      }(readId)
      // Without a row, a concurrent insert of the same name won, after this statement took its snapshot: a new
      // statement sees it
      id.orElse(selectId(connection, tagName))
        .getOrElse(throw new IllegalStateException(s"The tag '$tagName' was neither found nor inserted"))
    }

  private def selectId(connection: Connection, tagName: String): Option[Int] =
    Jdbc.option(connection, queries.selectIdByName)(_.setString(1, tagName))(readId)
}
