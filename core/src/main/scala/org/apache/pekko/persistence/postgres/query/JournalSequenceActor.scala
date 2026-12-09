/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres
package query

import org.apache.pekko.actor.{Actor, ActorLogging, Props, Status, Timers}
import org.apache.pekko.pattern.pipe
import org.apache.pekko.persistence.postgres.config.JournalSequenceRetrievalConfig
import org.apache.pekko.persistence.postgres.query.dao.ReadJournalDao
import org.apache.pekko.stream.Materializer

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.FiniteDuration

object JournalSequenceActor {
  def props(readJournalDao: ReadJournalDao, config: JournalSequenceRetrievalConfig)(implicit
      materializer: Materializer
  ): Props = Props(new JournalSequenceActor(readJournalDao, config))

  private case object QueryOrderingIds
  private case class NewOrderingIds(originalOffset: Long, elements: Seq[OrderingId])

  private case class ScheduleAssumeMaxOrderingId(max: OrderingId)
  private case class AssumeMaxOrderingId(max: OrderingId)

  case object GetMaxOrderingId
  case class MaxOrderingId(maxOrdering: OrderingId)

  private case object QueryOrderingIdsTimerKey
  private case object AssumeMaxOrderingIdTimerKey

  private type OrderingId = Long

  /** Missing ordering ids from `from` (included) to `until` (excluded). Only the bounds: a NumericRange counts its ids
    * as an Int, and fails on a gap of more than Int.MaxValue ids (left by a sequence moved forward, say).
    */
  final private case class MissingRange(from: OrderingId, until: OrderingId)

  /** Efficient representation of missing elements using ranges. It can be seen as a collection of OrderingIds
    */
  private case class MissingElements(elements: Seq[MissingRange]) {
    def addRange(from: OrderingId, until: OrderingId): MissingElements =
      MissingElements(elements :+ MissingRange(from, until))

    /** Whether every id from `from` (included) to `until` (excluded) is missing; true when there is none. It walks the
      * ranges, not the ids: checking a gap of millions of ids one by one kept the actor busy for minutes.
      */
    def containsAll(from: OrderingId, until: OrderingId): Boolean = {
      var next = from
      var advanced = true
      while (next < until && advanced) {
        advanced = false
        val ranges = elements.iterator
        while (!advanced && ranges.hasNext) {
          val range = ranges.next()
          if (range.from <= next && next < range.until) {
            next = range.until
            advanced = true
          }
        }
      }
      next >= until
    }
    def isEmpty: Boolean = elements.forall(range => range.from >= range.until)
  }
  private object MissingElements {
    def empty: MissingElements = MissingElements(Vector.empty)
  }
}

/** To support the EventsByTag query, this actor keeps track of which rows are visible in the database. This is required
  * to guarantee the EventByTag does not skip any rows in case rows with a higher (ordering) id are visible in the
  * database before rows with a lower (ordering) id.
  */
class JournalSequenceActor(readJournalDao: ReadJournalDao, config: JournalSequenceRetrievalConfig)(implicit
    materializer: Materializer
) extends Actor
    with ActorLogging
    with Timers {
  import JournalSequenceActor.*
  import config.{batchSize, maxBackoffQueryDelay, maxTries, queryDelay}
  import context.dispatcher

  override def receive: Receive = receive(0L, Map.empty, 0)

  override def preStart(): Unit = {
    self ! QueryOrderingIds
    readJournalDao.maxJournalSequence().mapTo[Long].onComplete {
      case scala.util.Success(maxInDatabase) =>
        self ! ScheduleAssumeMaxOrderingId(maxInDatabase)
      case scala.util.Failure(t) =>
        log.info("Failed to recover fast, using event-by-event recovery instead. Cause: {}", t)
    }
  }

  /** @param currentMaxOrdering
    *   The highest ordering value for which it is known that no missing elements exist
    * @param missingByCounter
    *   A map with missing orderingIds. The key of the map is the count at which the missing elements can be assumed to
    *   be "skipped ids" (they are no longer assumed missing).
    * @param moduloCounter
    *   A counter which is incremented every time a new query have been executed, modulo `maxTries`
    * @param previousDelay
    *   The last used delay (may change in case failures occur)
    */
  private def receive(
      currentMaxOrdering: OrderingId,
      missingByCounter: Map[Int, MissingElements],
      moduloCounter: Int,
      previousDelay: FiniteDuration = queryDelay
  ): Receive = {
    case ScheduleAssumeMaxOrderingId(max) =>
      // All elements smaller than max can be assumed missing after this delay
      val delay = queryDelay * maxTries
      timers.startSingleTimer(key = AssumeMaxOrderingIdTimerKey, AssumeMaxOrderingId(max), delay)

    case AssumeMaxOrderingId(max) =>
      if (currentMaxOrdering < max) {
        context.become(receive(max, missingByCounter, moduloCounter, previousDelay))
      }

    case GetMaxOrderingId =>
      sender() ! MaxOrderingId(currentMaxOrdering)

    case QueryOrderingIds =>
      // The query's future completes on a reader thread: map and pipe it there rather than through the dispatcher
      val query = readJournalDao
        .journalSequenceBatch(currentMaxOrdering, batchSize)
        .map(result => NewOrderingIds(currentMaxOrdering, result))(ExecutionContext.parasitic)
      pipe(query)(ExecutionContext.parasitic).pipeTo(self)

    case NewOrderingIds(originalOffset, _) if originalOffset < currentMaxOrdering =>
      // search was done using an offset that became obsolete in the meantime
      // therefore we start a new query
      self ! QueryOrderingIds

    case NewOrderingIds(_, elements) =>
      findGaps(elements, currentMaxOrdering, missingByCounter, moduloCounter)

    case Status.Failure(t) =>
      val newDelay = maxBackoffQueryDelay.min(previousDelay * 2)
      if (newDelay == maxBackoffQueryDelay) {
        log.warning("Failed to query max ordering id because of {}, retrying in {}", t, newDelay)
      }
      scheduleQuery(newDelay)
      context.become(receive(currentMaxOrdering, missingByCounter, moduloCounter, newDelay))
  }

  /** This method that implements the "find gaps" algo. It's the meat and main purpose of this actor.
    */
  private def findGaps(
      elements: Seq[OrderingId],
      currentMaxOrdering: OrderingId,
      missingByCounter: Map[Int, MissingElements],
      moduloCounter: Int
  ): Unit = {
    // list of elements that will be considered as genuine gaps.
    // `givenUp` is either empty or is was filled on a previous iteration
    val givenUp = missingByCounter.getOrElse(moduloCounter, MissingElements.empty)

    val (nextMax, _, missingElems) =
      // using the ordering elements that were fetched, we verify if there are any gaps
      elements.foldLeft[(OrderingId, OrderingId, MissingElements)](
        currentMaxOrdering,
        currentMaxOrdering,
        MissingElements.empty
      ) { case ((currentMax, previousElement, missing), currentElement) =>
        // we must decide if we move the cursor forward
        val newMax =
          if (givenUp.containsAll(currentMax + 1, currentElement)) {
            // we move the cursor forward when:
            // 1) they have been detected as missing on previous iteration, it's time now to give up
            // 2) current + 1 == currentElement (meaning no gap). Note that `forall` on an empty range always returns true
            currentElement
          } else currentMax

        // we accumulate in newMissing the gaps we detect on each iteration
        val newMissing =
          if (previousElement + 1 == currentElement || newMax == currentElement) missing
          else missing.addRange(previousElement + 1, currentElement)

        (newMax, currentElement, newMissing)
      }

    val newMissingByCounter = missingByCounter + (moduloCounter -> missingElems)

    // did we detect gaps in the current batch?
    val noGapsFound = missingElems.isEmpty

    // full batch means that we retrieved as much elements as the batchSize
    // that happens when we are not yet at the end of the stream
    val isFullBatch = elements.size == batchSize

    if (noGapsFound && isFullBatch) {
      // Many elements have been retrieved but none are missing
      // We can query again immediately, as this allows the actor to rapidly retrieve the real max ordering
      self ! QueryOrderingIds
      context.become(receive(nextMax, newMissingByCounter, moduloCounter))
    } else {
      // either we detected gaps or we reached the end of stream (batch not full)
      // in this case we want to keep querying but not immediately
      scheduleQuery(queryDelay)
      context.become(receive(nextMax, newMissingByCounter, (moduloCounter + 1) % maxTries))
    }
  }

  private def scheduleQuery(delay: FiniteDuration): Unit = {
    timers.startSingleTimer(key = QueryOrderingIdsTimerKey, QueryOrderingIds, delay)
  }
}
