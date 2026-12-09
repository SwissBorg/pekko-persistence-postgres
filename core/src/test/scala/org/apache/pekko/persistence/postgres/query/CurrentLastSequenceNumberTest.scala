package org.apache.pekko.persistence.postgres.query

import com.typesafe.config.{ConfigValue, ConfigValueFactory}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.pattern.ask
import org.apache.pekko.persistence.postgres.query.javadsl.PostgresReadJournal as JavaPostgresReadJournal
import org.apache.pekko.persistence.postgres.query.scaladsl.PostgresReadJournal
import org.apache.pekko.persistence.postgres.util.Schema.{NestedPartitions, Partitioned, Plain, SchemaType}
import org.apache.pekko.persistence.query.PersistenceQuery

import scala.concurrent.duration.*
import scala.jdk.FutureConverters.*
import scala.jdk.OptionConverters.*

/** `currentLastSequenceNumberByPersistenceId`, from the journal or, with `use-journal-metadata`, the journal metadata
  * table first.
  */
abstract class CurrentLastSequenceNumberTest(val schemaType: SchemaType, useJournalMetadata: Boolean)
    extends QueryTestSpec(
      if (useJournalMetadata) s"${schemaType.resourceNamePrefix}-application-with-use-journal-metadata.conf"
      else s"${schemaType.resourceNamePrefix}-application.conf",
      Map[String, ConfigValue](
        "postgres-read-journal.use-journal-metadata" -> ConfigValueFactory.fromAnyRef(useJournalMetadata)
      )
    ) {
  implicit val askTimeout: FiniteDuration = 5.seconds

  private def lastSequenceNumbers(persistenceId: String)(implicit system: ActorSystem): (Option[Long], Option[Long]) = {
    val scalaJournal = PersistenceQuery(system).readJournalFor[PostgresReadJournal](PostgresReadJournal.Identifier)
    val javaJournal = PersistenceQuery
      .get(system)
      .getReadJournalFor(classOf[JavaPostgresReadJournal], JavaPostgresReadJournal.Identifier)
    val fromJava = javaJournal.currentLastSequenceNumberByPersistenceId(persistenceId).asScala.futureValue
    (scalaJournal.currentLastSequenceNumberByPersistenceId(persistenceId).futureValue, fromJava.toScala.map(_.toLong))
  }

  it should "return nothing for a persistence id without events" in withActorSystem { implicit system =>
    lastSequenceNumbers("my-1") shouldBe ((None, None))
  }

  it should "return the highest sequence number of a persistence id" in withActorSystem { implicit system =>
    withTestActors(replyToMessages = true) { (actor1, actor2, _) =>
      (1 to 3).foreach(i => (actor1 ? i).futureValue)
      (actor2 ? 1).futureValue
      lastSequenceNumbers("my-1") shouldBe ((Some(3L), Some(3L)))
      lastSequenceNumbers("my-2") shouldBe ((Some(1L), Some(1L)))
      lastSequenceNumbers("my-3") shouldBe ((None, None))
    }
  }

  if (useJournalMetadata) {
    it should "keep the highest sequence number once every event is deleted" in withActorSystem { implicit system =>
      withTestActors(replyToMessages = true) { (actor1, _, _) =>
        (1 to 3).foreach(i => (actor1 ? i).futureValue)
        (actor1 ? DeleteCmd(3)).futureValue shouldBe "deleted-3"
        lastSequenceNumbers("my-1") shouldBe ((Some(3L), Some(3L)))
      }
    }
  }
}

class PlainCurrentLastSequenceNumberTest extends CurrentLastSequenceNumberTest(Plain, useJournalMetadata = false)

class PlainCurrentLastSequenceNumberWithMetadataTest
    extends CurrentLastSequenceNumberTest(Plain, useJournalMetadata = true)

class PartitionedCurrentLastSequenceNumberWithMetadataTest
    extends CurrentLastSequenceNumberTest(Partitioned, useJournalMetadata = true)

class NestedPartitionsCurrentLastSequenceNumberWithMetadataTest
    extends CurrentLastSequenceNumberTest(NestedPartitions, useJournalMetadata = true)
