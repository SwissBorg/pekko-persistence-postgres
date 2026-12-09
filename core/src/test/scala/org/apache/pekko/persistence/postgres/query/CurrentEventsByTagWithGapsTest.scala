package org.apache.pekko.persistence.postgres.query

import com.typesafe.config.{ConfigValue, ConfigValueFactory}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.persistence.PersistentRepr
import org.apache.pekko.persistence.postgres.db.{DatabaseExtension, TestDataSources}
import org.apache.pekko.persistence.postgres.journal.dao.ByteArrayJournalSerializer
import org.apache.pekko.persistence.postgres.tag.{CachedTagIdResolver, SimpleTagDao}
import org.apache.pekko.persistence.postgres.util.Schema
import org.apache.pekko.persistence.postgres.util.Schema.SchemaType
import org.apache.pekko.persistence.query.NoOffset
import org.apache.pekko.serialization.SerializationExtension

import scala.concurrent.duration.*

object CurrentEventsByTagWithGapsTest {
  private val maxBufferSize = 10000
  private val refreshInterval = 500.milliseconds

  val configOverrides: Map[String, ConfigValue] = Map(
    "postgres-read-journal.max-buffer-size" -> ConfigValueFactory.fromAnyRef(maxBufferSize.toString),
    "postgres-read-journal.refresh-interval" -> ConfigValueFactory.fromAnyRef(refreshInterval.toString())
  )
}

class CurrentEventsByTagWithGapsTest
    extends QueryTestSpec(
      s"${Schema.Partitioned.resourceNamePrefix}-shared-db-application.conf",
      CurrentEventsByTagWithGapsTest.configOverrides
    ) {

  // We are using Partitioned variant because it does not override values for an `ordering` field
  override val schemaType: SchemaType = Schema.Partitioned

  it should "read all events regardless of the ordering gaps" in {

    withActorSystem { implicit system: ActorSystem =>
      import system.dispatcher
      val tableConf = journalConfig.journalTableConfiguration
      val schema = tableConf.schemaName.getOrElse("public")
      val partitionPrefix = journalConfig.partitionsConfig.prefix
      val partitionName = s"$schema.${partitionPrefix}_1"
      val journalTableName = s"$schema.${tableConf.tableName}"
      TestDataSources.executeSql(
        s"""CREATE TABLE IF NOT EXISTS $partitionName PARTITION OF $journalTableName FOR VALUES FROM (0) TO (${Long.MaxValue})"""
      )

      val journalOps = new JavaDslPostgresReadJournalOperations(system)
      val tag = "testTag"

      val database = DatabaseExtension(system).database(cfg)
      val tagDao = new SimpleTagDao(database, journalConfig.tagsTableConfiguration)
      val serializer = new ByteArrayJournalSerializer(
        SerializationExtension(system),
        new CachedTagIdResolver(tagDao, journalConfig.tagsConfig)
      )

      val numElements = 1000
      val gapSize = 10000
      val firstElement = 100000000
      val lastElement = firstElement + (numElements * gapSize)
      val expectedTotalNumElements = 1 + numElements
      val rows = (firstElement to lastElement by gapSize).map { id =>
        serializer.serialize(PersistentRepr("Hello", id, "perId"), Set(tag)).futureValue.copy(ordering = id)
      }
      TestJournalRows.insertWithOrdering(tableConf, rows.iterator)

      journalOps.withCurrentEventsByTag(5.minutes)(tag, NoOffset) { tp =>
        val allEvents = tp.toStrict(atMost = 5.minutes)
        allEvents.size should equal(expectedTotalNumElements)
      }
    }

  }

}
