package org.apache.pekko.persistence.postgres
package journal.dao

import org.apache.pekko.persistence.postgres.journal.dao.JournalStatements.JournalMetadata
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ReplayMetadataCacheTest extends AnyFlatSpec with Matchers {

  private val row = JournalMetadata(12, 5, 400)

  "The replay metadata cache" should "hand the row put for a persistence id to its replay, once" in {
    val cache = new ReplayMetadataCache(16)
    cache.put("a", Some(row))
    cache.take("a") shouldBe Some(Some(row))
    cache.take("a") shouldBe None
  }

  it should "tell a persistence id without row from one it has nothing for" in {
    val cache = new ReplayMetadataCache(16)
    cache.take("a") shouldBe None
    cache.put("a", None)
    cache.take("a") shouldBe Some(None)
  }

  it should "keep only the last row put in a slot" in {
    // One slot: every persistence id maps to it
    val cache = new ReplayMetadataCache(1)
    cache.put("a", Some(row))
    cache.put("b", Some(row.copy(maxOrdering = 500)))
    cache.take("a") shouldBe None
    cache.take("b") shouldBe Some(Some(row.copy(maxOrdering = 500)))
    cache.put("a", Some(row))
    cache.put("a", Some(row.copy(maxSequenceNr = 13)))
    cache.take("a") shouldBe Some(Some(row.copy(maxSequenceNr = 13)))
  }

  it should "only take a power of 2 of slots" in {
    an[IllegalArgumentException] should be thrownBy new ReplayMetadataCache(1000)
    an[IllegalArgumentException] should be thrownBy new ReplayMetadataCache(0)
  }
}
