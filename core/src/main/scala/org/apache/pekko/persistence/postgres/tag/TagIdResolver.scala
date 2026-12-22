package org.apache.pekko.persistence.postgres.tag

import com.github.blemale.scaffeine.{AsyncLoadingCache, Scaffeine}
import org.apache.pekko.persistence.postgres.config.TagsConfig

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Success

trait TagIdResolver {
  def getOrAssignIdsFor(tags: Set[String]): Future[Map[String, Int]]
  def lookupIdFor(name: String): Future[Option[Int]]

  /** The ids of the tags, when every one of them is known already without waiting (cached): None otherwise. */
  def cachedIdsFor(tags: Set[String]): Option[List[Int]] = None
}

/** Resolves tag names to ids through a cache, loading a missing tag from the DAO (inserting it if needed).
  *
  * The steps after a DAO call are trivial, so they run where the call completed (`ExecutionContext.parasitic`): with
  * [[SimpleTagDao]], a tag used for the first time is resolved by one statement on a reader thread, and the write
  * waiting for it resumes from that thread, without a hop through `ctx`.
  *
  * @param ctx
  *   unused, kept for source compatibility
  */
class CachedTagIdResolver(dao: TagDao, config: TagsConfig)(implicit ctx: ExecutionContext) extends TagIdResolver {

  // TODO add support for loading many tags at once
  // Package private - for testing purposes
  private[tag] val cache: AsyncLoadingCache[String, Int] =
    Scaffeine().expireAfterAccess(config.cacheTtl).buildAsyncFuture(findOrInsert(_, config.insertionRetryAttempts))

  private def findOrInsert(tagName: String, retryAttempts: Int): Future[Int] =
    dao
      .findOrInsert(tagName)
      .recoverWith {
        case _ if retryAttempts > 0 => findOrInsert(tagName, retryAttempts - 1)
      }(ExecutionContext.parasitic)

  override def getOrAssignIdsFor(tags: Set[String]): Future[Map[String, Int]] =
    cache.getAll(tags)

  override def cachedIdsFor(tags: Set[String]): Option[List[Int]] = {
    var ids: List[Int] = Nil
    val it = tags.iterator
    while (it.hasNext) {
      cache.getIfPresent(it.next()).flatMap(_.value) match {
        case Some(Success(id)) => ids = id :: ids
        case _                 => return None
      }
    }
    Some(ids.reverse)
  }

  override def lookupIdFor(tagName: String): Future[Option[Int]] =
    cache.getIfPresent(tagName) match {
      case Some(cached) => cached.map(Some(_))(ExecutionContext.parasitic)
      case None         =>
        val findRes = dao.find(tagName)
        findRes.foreach {
          case Some(tagId) => cache.put(tagName, Future.successful(tagId))
          case None        => // do nothing
        }(ExecutionContext.parasitic)
        findRes
    }
}
