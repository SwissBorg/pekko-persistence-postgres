/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.journal

import com.typesafe.config.{Config, ConfigFactory}
import org.apache.pekko.actor.{Actor, ActorRef}
import org.apache.pekko.persistence.{AtomicWrite, CapabilityFlag, PersistentImpl, PersistentRepr}
import org.apache.pekko.persistence.JournalProtocol.{
  RecoverySuccess,
  ReplayedMessage,
  ReplayMessages,
  WriteMessages,
  WriteMessagesFailed,
  WriteMessagesSuccessful
}
import org.apache.pekko.persistence.journal.JournalSpec
import org.apache.pekko.persistence.postgres.config.*
import org.apache.pekko.persistence.postgres.db.{Jdbc, Sql, TestDataSources}
import org.apache.pekko.persistence.postgres.db.Sql.sql
import org.apache.pekko.persistence.postgres.query.ScalaPostgresReadJournalOperations
import org.apache.pekko.persistence.postgres.util.DropCreate
import org.apache.pekko.persistence.postgres.util.Schema.*
import org.apache.pekko.persistence.query.Sequence
import org.apache.pekko.testkit.TestProbe
import org.scalatest.{BeforeAndAfterAll, BeforeAndAfterEach}
import org.scalatest.concurrent.PatienceConfiguration.Timeout
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.time.{Minute, Span}

import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.*

abstract class PostgresJournalSpec(config: String, schemaType: SchemaType)
    extends JournalSpec(ConfigFactory.load(config))
    with BeforeAndAfterAll
    with BeforeAndAfterEach
    with ScalaFutures
    with DropCreate {
  override protected def supportsRejectingNonSerializableObjects: CapabilityFlag = true

  implicit val pc: PatienceConfig = PatienceConfig(timeout = 10.seconds)

  implicit lazy val ec: ExecutionContext = system.dispatcher

  lazy val cfg: Config = system.settings.config.getConfig("postgres-journal")

  lazy val journalConfig = new JournalConfig(cfg)

  override def beforeAll(): Unit = {
    dropCreate(schemaType)
    super.beforeAll()
  }

  private def writeSingleMessage(seqNr: Int, pid: String, sender: ActorRef, writerUuid: String) = {
    val msg = AtomicWrite(
      PersistentRepr(
        payload = s"a-$seqNr",
        sequenceNr = seqNr,
        persistenceId = pid,
        sender = sender,
        writerUuid = writerUuid
      )
    )
    val probe = TestProbe()
    journal ! WriteMessages(List(msg), probe.ref, actorInstanceId)
    probe.expectMsg(WriteMessagesSuccessful)
  }

  "A journal" must {
    "not allow to store events with sequence number lower than what is already stored for the same persistence id" in {
      // given
      val perId = "perId"
      val sender = TestProbe()
      val repeatedSnr = 5

      // when
      writeMessages(1, repeatedSnr + 1, perId, sender.ref, writerUuid)

      // then
      val msg = AtomicWrite(
        PersistentRepr(
          payload = s"a-$repeatedSnr",
          sequenceNr = repeatedSnr,
          persistenceId = perId,
          sender = sender.ref,
          writerUuid = writerUuid
        )
      )

      val probe = TestProbe()
      journal ! WriteMessages(Seq(msg), probe.ref, actorInstanceId)
      probe.expectMsgType[WriteMessagesFailed]
    }

    "store atomic writes of several events, whether or not they fit in one INSERT statement, in sequence order" in {
      // given
      val perId = "perId-batches"
      val probe = TestProbe()
      def writeAtomically(from: Int, to: Int): Unit = {
        val events = (from to to).map { snr =>
          PersistentRepr(payload = s"a-$snr", sequenceNr = snr, persistenceId = perId, writerUuid = writerUuid)
        }
        journal ! WriteMessages(List(AtomicWrite(events)), probe.ref, actorInstanceId)
        probe.expectMsg(WriteMessagesSuccessful)
        probe.receiveN(events.size)
      }

      // when: 5 events fit in one statement, 1001 events take the transactional write
      writeAtomically(1, 5)
      writeAtomically(6, 1006)

      // then
      journal ! ReplayMessages(1, Long.MaxValue, Long.MaxValue, perId, probe.ref)
      (1 to 1006).foreach { snr =>
        probe.expectMsgType[ReplayedMessage].persistent.payload shouldBe s"a-$snr"
      }
      probe.expectMsg(RecoverySuccess(1006))

      val journalOps = new ScalaPostgresReadJournalOperations(system)
      journalOps.withCurrentEventsByPersistenceId()(perId) { tp =>
        tp.request(Long.MaxValue)
        val orderings = (1 to 1006).map(_ => tp.expectNext().offset).collect { case Sequence(value) => value }
        tp.expectComplete()
        // `ordering` grows with the sequence number, within a statement too
        orderings shouldBe orderings.sorted
        orderings.distinct.size shouldBe 1006
      }
    }
  }

  "An insert on the journal" must {
    val UNSET_MIN_ORDERING = -1

    // (max_sequence_number, min_ordering, max_ordering) of the persistence id in the journal metadata table
    def metadata(perId: String): Option[(Long, Long, Long)] = {
      val tableCfg = journalConfig.journalMetadataTableConfiguration
      val table = Sql.qualified(tableCfg.schemaName, tableCfg.tableName)
      TestDataSources.withConnection { c =>
        Jdbc.option(
          c,
          sql"select max_sequence_number, min_ordering, max_ordering from $table where persistence_id = ?"
        )(
          _.setString(1, perId)
        )(rs => (rs.getLong(1), rs.getLong(2), rs.getLong(3)))
      }
    }

    "automatically insert journal metadata" in {
      // given
      val perId = "perId-meta-1"
      val sender = TestProbe()
      val prevMetadataExists = metadata(perId).isDefined

      // when
      writeSingleMessage(1, perId, sender.ref, writerUuid)

      // then
      val newMetadata = metadata(perId)
      prevMetadataExists shouldBe false
      newMetadata should not be empty
      val (_, minOrdering, maxOrdering) = newMetadata.get
      // when its the first event the insert should take the ordering value and set that on the min and max_ordering columns
      maxOrdering shouldBe minOrdering
      minOrdering > 0 shouldBe true
    }

    "if metadata already exists only max_sequence_number and max_ordering should update and min_ordering should stay the same" in {
      // given
      val perId = "perId-meta-2"
      val sender = TestProbe()
      writeSingleMessage(1, perId, sender.ref, writerUuid)
      val (prevMaxSeqNr, prevMinOrdering, prevMaxOrdering) = metadata(perId).get

      // when
      writeSingleMessage(2, perId, sender.ref, writerUuid)

      // then
      val (newMaxSeqNr, newMinOrdering, newMaxOrdering) = metadata(perId).get
      newMaxSeqNr shouldBe prevMaxSeqNr + 1
      newMaxOrdering shouldBe prevMaxOrdering + 1
      newMinOrdering shouldBe prevMinOrdering
      newMaxOrdering > 0 shouldBe true
    }

    "set min_ordering to UNSET_MIN_ORDERING when no metadata entry exists but the event being inserted is not the first one for the persistenceId (sequence_number > 1)" in {
      // given
      val perId = "perId-meta-3"
      val sender = TestProbe()
      writeSingleMessage(1, perId, sender.ref, writerUuid)
      val (prevMaxSeqNr, _, prevMaxOrdering) = metadata(perId).get

      // when
      // simulate case where metadata does not exist, but persistenceId already has events
      TestDataSources.executeSql(s"delete from journal_metadata where persistence_id = '$perId'")
      // write new event of same persistenceId
      writeSingleMessage(2, perId, sender.ref, writerUuid)

      // then
      val (newMaxSeqNr, newMinOrdering, newMaxOrdering) = metadata(perId).get
      newMaxSeqNr shouldBe prevMaxSeqNr + 1
      newMaxOrdering shouldBe prevMaxOrdering + 1
      newMinOrdering shouldBe UNSET_MIN_ORDERING
    }
  }
}

trait PartitionedJournalSpecTestCases {
  this: PostgresJournalSpec =>

  "A journal" must {
    "store events concurrently without any gaps or duplicates among ordering (offset) values" in {
      // given
      val perId = "perId-1"
      val numOfSenders = 5
      val batchSize = 1000
      val senders = List.fill(numOfSenders)(TestProbe()).zipWithIndex

      // when
      Future
        .sequence {
          senders.map { case (sender, idx) =>
            Future {
              writeMessages((idx * batchSize) + 1, (idx + 1) * batchSize, perId, sender.ref, writerUuid)
            }
          }
        }
        .futureValue(Timeout(Span(1, Minute)))

      // then
      val journalOps = new ScalaPostgresReadJournalOperations(system)
      journalOps.withCurrentEventsByPersistenceId()(perId) { tp =>
        tp.request(Long.MaxValue)
        val replayedMessages = (1 to batchSize * numOfSenders).map { _ =>
          tp.expectNext()
        }
        tp.expectComplete()
        val orderings = replayedMessages.map(_.offset).collect { case Sequence(value) =>
          value
        }
        orderings.size should equal(batchSize * numOfSenders)
        val minOrd = orderings.min
        val maxOrd = orderings.max
        val expectedOrderings = (minOrd to maxOrd).toList

        (orderings.sorted should contain).theSameElementsInOrderAs(expectedOrderings)
      }
    }
  }

  def replayedPostgresMessage(snr: Long, pid: String, deleted: Boolean = false): ReplayedMessage =
    ReplayedMessage(PersistentImpl(s"a-$snr", snr, pid, "", deleted, Actor.noSender, writerUuid, 0L, None))
}

class NestedPartitionsJournalSpec extends PostgresJournalSpec("nested-partitions-application.conf", NestedPartitions)
class NestedPartitionsJournalSpecSharedDb
    extends PostgresJournalSpec("nested-partitions-shared-db-application.conf", NestedPartitions)
class NestedPartitionsJournalSpecPhysicalDelete
    extends PostgresJournalSpec("nested-partitions-application-with-hard-delete.conf", NestedPartitions)

class NestedPartitionsJournalSpecUseJournalMetadata
    extends PostgresJournalSpec("nested-partitions-application-with-use-journal-metadata.conf", NestedPartitions)

class PartitionedJournalSpec
    extends PostgresJournalSpec("partitioned-application.conf", Partitioned)
    with PartitionedJournalSpecTestCases
class PartitionedJournalSpecSharedDb
    extends PostgresJournalSpec("partitioned-shared-db-application.conf", Partitioned)
    with PartitionedJournalSpecTestCases
class PartitionedJournalSpecPhysicalDelete
    extends PostgresJournalSpec("partitioned-application-with-hard-delete.conf", Partitioned)
    with PartitionedJournalSpecTestCases

class PartitionedJournalSpecUseJournalMetadata
    extends PostgresJournalSpec("partitioned-application-with-use-journal-metadata.conf", Partitioned)
    with PartitionedJournalSpecTestCases

class PlainJournalSpec extends PostgresJournalSpec("plain-application.conf", Plain)
class PlainJournalSpecSharedDb extends PostgresJournalSpec("plain-shared-db-application.conf", Plain)
class PlainJournalSpecPhysicalDelete extends PostgresJournalSpec("plain-application-with-hard-delete.conf", Plain)
// The plugin's threads pin their connections (pin-connections = on; off by default)
class PlainPinnedJournalSpec extends PostgresJournalSpec("plain-application-pinned.conf", Plain)
// A recovery reads the first batch of its replay with the highest sequence number (replay-prefetch = on; off by default)
class PlainPrefetchJournalSpec extends PostgresJournalSpec("plain-application-prefetch.conf", Plain)
class PlainJournalSpecUseJournalMetadata
    extends PostgresJournalSpec("plain-application-with-use-journal-metadata.conf", Plain)
