/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.query

import org.apache.pekko.actor.{ActorSystem, ExtendedActorSystem}
import org.apache.pekko.persistence.{AtomicWrite, PersistentRepr}
import org.apache.pekko.persistence.postgres.config.JournalConfig
import org.apache.pekko.persistence.postgres.db.{DatabaseExtension, PostgresDatabase}
import org.apache.pekko.persistence.postgres.journal.dao.JournalDao
import org.apache.pekko.persistence.postgres.util.Schema.{NestedPartitions, Partitioned, Plain, SchemaType}
import org.apache.pekko.serialization.{Serialization, SerializationExtension}
import org.apache.pekko.stream.{Materializer, SystemMaterializer}
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.apache.pekko.stream.testkit.scaladsl.TestSink
import org.scalatest.concurrent.PatienceConfiguration.Timeout
import org.scalatest.matchers.should
import org.slf4j.LoggerFactory

import java.lang.management.{ManagementFactory, MemoryMXBean}
import java.util.UUID
import scala.collection.immutable
import scala.collection.immutable.Seq
import scala.concurrent.{ExecutionContext, ExecutionContextExecutor}
import scala.concurrent.duration.*
import scala.util.{Failure, Success}

object JournalDaoStreamMessagesMemoryTest {
  val MB = 1024 * 1024
}

/** `messagesWithBatch` reads a large journal page by page (pages of `batchSize` rows, each a LIMIT-ed query), so that
  * the heap holds a page at a time rather than the whole journal. Nothing streams at the driver level: each page is one
  * result set, read whole.
  */
abstract class JournalDaoStreamMessagesMemoryTest(val schemaType: SchemaType)
    extends QueryTestSpec(schemaType.configName)
    with should.Matchers {
  import JournalDaoStreamMessagesMemoryTest.MB

  private val log = LoggerFactory.getLogger(this.getClass)

  val journalSequenceActorConfig = readJournalConfig.journalSequenceRetrievalConfiguration
  val journalTableCfg = journalConfig.journalTableConfiguration

  implicit val askTimeout: FiniteDuration = 50.millis

  def generateId: Int = 0

  val memoryMBean: MemoryMXBean = ManagementFactory.getMemoryMXBean

  behavior.of("Reading the messages of a persistence id in pages")

  it should "hold a page at a time" in {
    withActorSystem { implicit system: ActorSystem =>
      val database = DatabaseExtension(system).database(cfg)
      try {
        implicit val mat: Materializer = SystemMaterializer(system).materializer
        implicit val ec: ExecutionContextExecutor = system.dispatcher

        val persistenceId = UUID.randomUUID().toString
        val dao = {
          val fqcn = journalConfig.pluginConfig.dao
          val args = Seq(
            (classOf[PostgresDatabase], database),
            (classOf[JournalConfig], journalConfig),
            (classOf[Serialization], SerializationExtension(system)),
            (classOf[ExecutionContext], ec),
            (classOf[Materializer], mat)
          )
          system.asInstanceOf[ExtendedActorSystem].dynamicAccess.createInstanceFor[JournalDao](fqcn, args) match {
            case Success(dao)   => dao
            case Failure(cause) => throw cause
          }
        }

        val payloadSize = 5000 // 5000 bytes
        val eventsPerBatch = 1000

        val maxMem = 64 * MB

        val numberOfInsertBatches = {
          // calculate the number of batches using a factor to make sure we go a little bit over the limit
          (maxMem / (payloadSize * eventsPerBatch) * 1.2).round.toInt
        }
        val totalMessages = numberOfInsertBatches * eventsPerBatch
        val totalMessagePayload = totalMessages * payloadSize
        log.info(
          s"batches: $numberOfInsertBatches (with $eventsPerBatch events), total messages: $totalMessages, total msgs size: $totalMessagePayload"
        )

        // payload can be the same when inserting to avoid unnecessary memory usage
        val payload = Array.fill(payloadSize)('a'.toByte)

        val lastInsert =
          Source
            .fromIterator(() => (1 to numberOfInsertBatches).iterator)
            .mapAsync(1) { i =>
              val end = i * eventsPerBatch
              val start = end - (eventsPerBatch - 1)
              log.info(s"batch $i - events from $start to $end")
              val atomicWrites =
                (start to end).map { j =>
                  AtomicWrite(immutable.Seq(PersistentRepr(payload, j, persistenceId)))
                }.toSeq

              dao.asyncWriteMessages(atomicWrites).map(_ => i)
            }
            .runWith(Sink.last)

        // wait until we write all messages
        // being very generous, 1 second per message
        lastInsert.futureValue(Timeout(totalMessages.seconds))

        log.info("Events written, starting replay")

        // sleep and gc to have some kind of stable measurement of current heap usage
        Thread.sleep(1000)
        System.gc()
        Thread.sleep(1000)
        val usedBefore = memoryMBean.getHeapMemoryUsage.getUsed

        val messagesSrc =
          dao.messagesWithBatch(persistenceId, 0, totalMessages, batchSize = 100, None)
        val probe =
          messagesSrc
            .map {
              case Success((repr, _)) =>
                if (repr.sequenceNr % 100 == 0)
                  log.info(s"fetched: ${repr.persistenceId} - ${repr.sequenceNr}/${totalMessages}")
              case Failure(exception) =>
                log.error("Failure when reading messages.", exception)
            }
            .runWith(TestSink.apply())

        probe.request(10)
        probe.within(20.seconds) {
          probe.expectNextN(10)
        }

        // sleep and gc to have some kind of stable measurement of current heap usage
        Thread.sleep(2000)
        System.gc()
        Thread.sleep(1000)
        val usedAfter = memoryMBean.getHeapMemoryUsage.getUsed

        log.info(s"Used heap before ${usedBefore / MB} MB, after ${usedAfter / MB} MB")
        // actual usage is much less than 10 MB
        (usedAfter - usedBefore) should be <= (10L * MB)

        probe.cancel()
      } finally database.close()
    }
  }
}

class NestedPartitionsJournalDaoStreamMessagesMemoryTest extends JournalDaoStreamMessagesMemoryTest(NestedPartitions)

class PartitionedJournalDaoStreamMessagesMemoryTest extends JournalDaoStreamMessagesMemoryTest(Partitioned)

class PlainJournalDaoStreamMessagesMemoryTest extends JournalDaoStreamMessagesMemoryTest(Plain)
