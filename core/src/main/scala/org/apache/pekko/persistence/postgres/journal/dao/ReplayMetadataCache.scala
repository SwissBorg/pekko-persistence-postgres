package org.apache.pekko.persistence.postgres
package journal.dao

import org.apache.pekko.persistence.postgres.journal.dao.JournalStatements.JournalMetadata

import java.util.concurrent.atomic.AtomicReferenceArray

/** Hands the journal metadata row that the highest sequence number read of a recovery looked up to the replay that
  * follows it, so that the replay has its partition bounds and its `min_ordering` without a statement of its own (see
  * [[BaseByteArrayJournalDao]]). Pekko runs the two as separate calls, the replay with only the sequence numbers.
  *
  * A fixed number of slots, chosen by the hash of the persistence id: a slot holds the last row put for any persistence
  * id that maps to it, and a replay takes it only if it is its own persistence id's. A miss (another persistence id put
  * its row in the slot meanwhile, or no read came before the replay) costs the replay the statement it saves otherwise.
  * Nothing is kept for longer than the next row put in the slot, so that recoveries without replay (a `Recovery.none`,
  * say) leave nothing behind. A row taken late, out of date, costs no events. Its `min_ordering` is still a lower bound:
  * the journal metadata trigger only ever lowers it (LEAST), so a row read earlier is above the current value only if
  * events of the persistence id were inserted since with a lower ordering, and none are while its recovery runs (the
  * persistent actor writes nothing until it completed); a replay is always preceded by the read of its own recovery,
  * which replaces the row. Its `max_ordering` may be below events written since, which the replay reads on at, as at
  * any event a window leaves out: that costs speed only.
  */
final private[dao] class ReplayMetadataCache(slotCount: Int) {
  require(slotCount > 0 && Integer.bitCount(slotCount) == 1, s"slotCount must be a power of 2, not $slotCount")

  import ReplayMetadataCache.Entry

  private val slots = new AtomicReferenceArray[Entry](slotCount)
  private val mask = slotCount - 1

  private def slot(persistenceId: String): Int = {
    val h = persistenceId.hashCode
    (h ^ (h >>> 16)) & mask
  }

  /** Keeps the row of a persistence id (None: it has none) for its replay. */
  def put(persistenceId: String, metadata: Option[JournalMetadata]): Unit =
    slots.set(slot(persistenceId), new Entry(persistenceId, metadata))

  /** Takes the row kept for a persistence id, if its slot still holds it: Some(None) when it has no row. */
  def take(persistenceId: String): Option[Option[JournalMetadata]] = {
    val i = slot(persistenceId)
    val entry = slots.get(i)
    // compareAndSet: a row is taken once, even when two replays of the persistence id run at the same time
    if ((entry ne null) && entry.persistenceId == persistenceId && slots.compareAndSet(i, entry, null))
      Some(entry.metadata)
    else None
  }
}

private[dao] object ReplayMetadataCache {

  /** Slots enough for the recoveries between their two calls at any time: the reader threads bound how many run. */
  val DefaultSlotCount = 1024

  final private class Entry(val persistenceId: String, val metadata: Option[JournalMetadata])
}
