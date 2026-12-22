package org.apache.pekko.persistence.postgres.journal.dao

import io.circe.syntax.*
import org.apache.pekko.persistence.postgres.journal.dao.ByteArrayJournalSerializer.Metadata
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Random

class MetadataTextTest extends AnyFlatSpec with Matchers {

  // The text of a jsonb value as Postgres prints it: keys by length then bytes, ", " and ": " separators
  private def asPostgresPrintsIt(metadata: Metadata): String =
    metadata.asJson.asObject.get.toList
      .sortBy { case (key, _) => (key.length, key) }
      .map { case (key, value) => s"${key.asJson.noSpaces}: ${value.noSpaces}" }
      .mkString("{", ", ", "}")

  private val strings = List("", "a", "LimitOrder", "with \"quotes\" and \\ and /", "tab\tnew\nline", "é€😀", "\u0001")

  private def randomMetadata(random: Random): Metadata =
    Metadata(
      random.nextInt(),
      if (random.nextBoolean()) None else Some(strings(random.nextInt(strings.size))),
      if (random.nextBoolean()) None else Some(strings(random.nextInt(strings.size))),
      java.util.UUID.randomUUID().toString,
      random.nextLong()
    )

  "The metadata of a replayed event" should "be read from the texts the journal writes" in {
    val random = new Random(42)
    (1 to 2000).foreach { _ =>
      val metadata = randomMetadata(random)
      for (text <- List(asPostgresPrintsIt(metadata), metadata.asJson.noSpaces, metadata.asJson.spaces2))
        Metadata.fromText(text).get shouldBe metadata
    }
  }

  it should "read the long names of older rows" in {
    Metadata
      .fromText(
        """{"serId": 4, "serManifest": "m", "eventManifest": "e", "writerUuid": "w", "timestamp": 12}"""
      )
      .get shouldBe Metadata(4, Some("m"), Some("e"), "w", 12L)
  }

  it should "fail for a SQL NULL" in {
    Metadata.fromText(null).isFailure shouldBe true
  }
}
