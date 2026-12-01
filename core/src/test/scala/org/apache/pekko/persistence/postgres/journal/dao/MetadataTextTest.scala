package org.apache.pekko.persistence.postgres.journal.dao

import io.circe.syntax.*
import org.apache.pekko.persistence.postgres.journal.dao.ByteArrayJournalSerializer.{FlatMetadataParser, Metadata}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.{Random, Try}

class MetadataTextTest extends AnyFlatSpec with Matchers {

  private def circe(text: String): Try[Metadata] = io.circe.parser.decode[Metadata](text).toTry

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

  "The metadata of a replayed event" should "be read directly from the texts the journal writes, as circe reads them" in {
    val random = new Random(42)
    (1 to 2000).foreach { _ =>
      val metadata = randomMetadata(random)
      for (text <- List(asPostgresPrintsIt(metadata), metadata.asJson.noSpaces, metadata.asJson.spaces2)) {
        FlatMetadataParser.parse(text) shouldBe metadata
        Metadata.fromText(text).get shouldBe metadata
        circe(text).get shouldBe metadata
      }
    }
  }

  it should "read the long names, escaped characters, nulls and other keys as circe does" in {
    val texts = List(
      """{"t": 1700000000000, "sid": 4, "wid": "w"}""",
      """{"t": 1700000000000, "em": null, "sm": null, "sid": 4, "wid": "w"}""",
      """{"serId": 4, "serManifest": "m", "eventManifest": "e", "writerUuid": "w", "timestamp": 12}""",
      """{"sid": 4, "wid": "w", "t": 12, "other": "x", "n": null}""",
      """{"sid": -4, "wid": "Aé😀\"\\\/\b\f\n\r\t", "t": -12}""",
      """{"sid": 4, "wid": "w", "t": 9223372036854775807}""",
      """{"sid": 4, "wid": "w", "t": -9223372036854775808}""",
      """  {  "sid" : 4 , "wid" : "w" , "t" : 0 }  """
    )
    texts.foreach { text =>
      FlatMetadataParser.parse(text) should not be null
      Metadata.fromText(text).get shouldBe circe(text).get
    }
  }

  it should "leave every other text to circe" in {
    val texts = List(
      """{"sid": 4.0, "wid": "w", "t": 12}""",
      """{"sid": 4, "wid": "w", "t": 1.2e3}""",
      """{"sid": 4, "wid": "w", "t": "12"}""",
      """{"sid": 4, "wid": "w", "t": 12, "sid": 5}""",
      """{"sid": 4, "wid": "w", "t": 12, "nested": {"a": 1}}""",
      """{"sid": 4, "wid": "w", "t": 12, "list": [1]}""",
      """{"sid": 4, "wid": "w", "t": 12, "flag": true}""",
      """{"sid": 4, "wid": "w", "t": 12345678901234567890}""",
      """{"sid": 4, "wid": "w", "t": 9223372036854775808}""",
      """{"sid": 2147483648, "wid": "w", "t": 12}""",
      """{"sid": 04, "wid": "w", "t": 12}""",
      """{"sid": 4, "wid": null, "t": 12}""",
      """{"sid": 4, "sm": 1, "wid": "w", "t": 12}""",
      """{"sid": 4, "t": 12}""",
      """{"sid": 4, "wid": "w", "t": 12} x""",
      """{"sid": 4, "wid": "w\u00", "t": 12}""",
      "{\"sid\": 4, \"wid\": \"w\u0001\", \"t\": 12}",
      """{"sid": 4, "wid": "w", "t": 12""",
      """[1]""",
      "",
      "null"
    )
    texts.foreach { text =>
      withClue(text) {
        FlatMetadataParser.parse(text) shouldBe null
        Metadata.fromText(text).toOption shouldBe circe(text).toOption
      }
    }
  }

  it should "fail for a SQL NULL" in {
    Metadata.fromText(null).isFailure shouldBe true
  }
}
