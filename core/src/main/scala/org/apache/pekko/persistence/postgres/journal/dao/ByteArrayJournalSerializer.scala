/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres
package journal.dao

import io.circe.{Decoder, Encoder}
import org.apache.pekko.persistence.{AtomicWrite, PersistentRepr}
import org.apache.pekko.persistence.journal.Tagged
import org.apache.pekko.persistence.postgres.journal.dao.ByteArrayJournalSerializer.Metadata
import org.apache.pekko.persistence.postgres.serialization.FlowPersistentReprSerializer
import org.apache.pekko.persistence.postgres.tag.TagIdResolver
import org.apache.pekko.serialization.{Serialization, Serializers}

import scala.collection.immutable.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

class ByteArrayJournalSerializer(serialization: Serialization, tagConverter: TagIdResolver)(implicit
    val executionContext: ExecutionContext
) extends FlowPersistentReprSerializer[JournalRow] {

  override def serialize(persistentRepr: PersistentRepr, tags: Set[String]): Future[JournalRow] =
    if (tags.isEmpty) Future.fromTry(toJournalRow(persistentRepr, Nil))
    else
      tagConverter.getOrAssignIdsFor(tags).flatMap { ids =>
        Future.fromTry(toJournalRow(persistentRepr, ids.values.toList))
      }

  override def serializeSynchronously(messages: Seq[AtomicWrite]): Option[Seq[Try[Seq[JournalRow]]]] = {
    val serialized = Vector.newBuilder[Try[Seq[JournalRow]]]
    val writes = messages.iterator
    while (writes.hasNext) {
      val rows = Vector.newBuilder[JournalRow]
      var failure: Throwable = null
      val reprs = writes.next().payload.iterator
      while (reprs.hasNext && (failure eq null)) {
        val next = reprs.next()
        val (repr, tags) = next.payload match {
          case Tagged(payload, tags) => (next.withPayload(payload), tags)
          case _                     => (next, Set.empty[String])
        }
        val tagIds =
          if (tags.isEmpty) Nil
          else
            tagConverter.cachedIdsFor(tags) match {
              case Some(ids) => ids
              case None      => return None
            }
        toJournalRow(repr, tagIds) match {
          case Success(row) => rows += row
          case Failure(e)   => failure = e
        }
      }
      serialized += (if (failure eq null) Success(rows.result()) else Failure(failure))
    }
    Some(serialized.result())
  }

  private def toJournalRow(persistentRepr: PersistentRepr, tagIds: List[Int]): Try[JournalRow] = Try {
    import io.circe.syntax.*
    val payload: AnyRef = persistentRepr.payload.asInstanceOf[AnyRef]
    val serializer = serialization.findSerializerFor(payload)
    // serialize rather than toBinary: it provides the transport information serializers of actor refs need
    val serializedEvent = serialization.serialize(payload).get
    val meta =
      Metadata(
        serializer.identifier,
        Option(Serializers.manifestFor(serializer, payload)).filterNot(_.trim.isEmpty),
        Option(persistentRepr.manifest).filterNot(_.trim.isEmpty),
        persistentRepr.writerUuid,
        persistentRepr.timestamp
      )
    JournalRow(
      Long.MinValue,
      persistentRepr.deleted,
      persistentRepr.persistenceId,
      persistentRepr.sequenceNr,
      serializedEvent,
      tagIds,
      meta.asJson
    )
  }

  override def deserialize(journalRow: JournalRow): Try[(PersistentRepr, Long)] =
    for {
      metadata <- journalRow.metadata.as[Metadata].toTry
      repr <- toPersistentRepr(journalRow.persistenceId, journalRow.sequenceNumber, journalRow.message, metadata)
    } yield (repr, journalRow.ordering)

  /** Deserializes an event read by a replay, from the columns a replay reads: the event's payload and the text of its
    * `metadata` (a SQL NULL fails, as `Json.Null` does in [[deserialize]]).
    */
  def deserializeReplayed(
      persistenceId: String,
      sequenceNr: Long,
      message: Array[Byte],
      metadataText: String
  ): Try[PersistentRepr] =
    Metadata.fromText(metadataText).flatMap(toPersistentRepr(persistenceId, sequenceNr, message, _))

  private def toPersistentRepr(
      persistenceId: String,
      sequenceNr: Long,
      message: Array[Byte],
      metadata: Metadata
  ): Try[PersistentRepr] =
    serialization.deserialize(message, metadata.serId, metadata.serManifest.getOrElse("")).map { e =>
      // Through PersistentRepr's public factory, as 0.9.x did: PersistentImpl is internal to Pekko, which this plugin
      // only declares as a provided dependency, so its constructor could change under the plugin in a later release
      PersistentRepr(
        e,
        sequenceNr,
        persistenceId,
        metadata.eventManifest.getOrElse(""),
        // not used, marked as deprecated (https://github.com/akka/akka/issues/27278)
        deleted = false,
        // not used, marked as deprecated (https://github.com/akka/akka/issues/27278)
        sender = null,
        metadata.writerUuid
      ).withTimestamp(metadata.timestamp)
    }
}

object ByteArrayJournalSerializer {
  case class Metadata(
      serId: Int,
      serManifest: Option[String],
      eventManifest: Option[String],
      writerUuid: String,
      timestamp: Long
  )

  object Metadata {
    implicit val encoder: Encoder[Metadata] = Encoder
      .forProduct5[Metadata, Int, Option[String], Option[String], String, Long]("sid", "sm", "em", "wid", "t") { e =>
        (e.serId, e.serManifest, e.eventManifest, e.writerUuid, e.timestamp)
      }
      .mapJson(_.dropNullValues)

    implicit val decoder: Decoder[Metadata] =
      Decoder.forProduct5("sid", "sm", "em", "wid", "t")(Metadata.apply).or {
        Decoder.forProduct5("serId", "serManifest", "eventManifest", "writerUuid", "timestamp")(Metadata.apply)
      }

    /** The metadata in the text of a `metadata` column (null for a SQL NULL), decoded by [[decoder]]. */
    def fromText(text: String): Try[Metadata] =
      if (text eq null) Failure(new IllegalArgumentException("The metadata of the event is NULL"))
      else io.circe.parser.decode[Metadata](text).toTry
  }
}
