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

    /** The metadata in the text of a `metadata` column (null for a SQL NULL), decoded as [[decoder]] decodes it.
      *
      * A replay decodes the metadata of every event: the flat objects the journal writes (strings and integers, as
      * Postgres prints jsonb, or compact) are read directly, without building a circe document; any other text goes
      * through circe's parser and [[decoder]], which decide.
      */
    def fromText(text: String): Try[Metadata] =
      if (text eq null) Failure(new IllegalArgumentException("The metadata of the event is NULL"))
      else {
        val direct = FlatMetadataParser.parse(text)
        if (direct ne null) Success(direct)
        else io.circe.parser.decode[Metadata](text).toTry
      }
  }

  /** Reads the metadata objects the journal writes, a flat JSON object of strings and integers, without a JSON
    * document in between. Returns null for any text it does not read with certainty (nested values, decimals,
    * duplicate keys, a required field missing or of another type, malformed text...): the caller hands it to circe.
    */
  private[dao] object FlatMetadataParser {
    private final class Fallback extends RuntimeException(null, null, false, false)
    private val fallback = new Fallback

    private object Absent

    def parse(text: String): Metadata =
      try new FlatMetadataParser(text).parse()
      catch { case _: Fallback => null }

    private final class FlatMetadataParser(s: String) {
      private var i = 0

      // Values by field, Absent when the key did not appear
      private var sid: Any = Absent
      private var sm: Any = Absent
      private var em: Any = Absent
      private var wid: Any = Absent
      private var t: Any = Absent
      private var serId: Any = Absent
      private var serManifest: Any = Absent
      private var eventManifest: Any = Absent
      private var writerUuid: Any = Absent
      private var timestamp: Any = Absent

      def parse(): Metadata = {
        skipWhitespace()
        expect('{')
        skipWhitespace()
        if (peek == '}') i += 1
        else {
          var more = true
          while (more) {
            skipWhitespace()
            expect('"')
            val key = string()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            store(key, value())
            skipWhitespace()
            peek match {
              case ',' => i += 1
              case '}' =>
                i += 1
                more = false
              case _ => throw fallback
            }
          }
        }
        skipWhitespace()
        if (i != s.length) throw fallback
        // As the circe decoder: the short names first, the long ones otherwise
        if ((sid != Absent) && (wid != Absent) && (t != Absent)) metadata(sid, sm, em, wid, t)
        else metadata(serId, serManifest, eventManifest, writerUuid, timestamp)
      }

      private def metadata(
          serId: Any,
          serManifest: Any,
          eventManifest: Any,
          writerUuid: Any,
          timestamp: Any
      ): Metadata =
        (serId, writerUuid, timestamp) match {
          case (id: Long, uuid: String, ts: Long) if id >= Int.MinValue && id <= Int.MaxValue =>
            Metadata(id.toInt, optionalString(serManifest), optionalString(eventManifest), uuid, ts)
          case _ => throw fallback
        }

      private def optionalString(value: Any): Option[String] = value match {
        case Absent | null => None
        case s: String     => Some(s)
        case _             => throw fallback
      }

      private def store(key: String, value: Any): Unit = {
        def set(current: Any): Any = if (current == Absent) value else throw fallback
        key match {
          case "sid"           => sid = set(sid)
          case "sm"            => sm = set(sm)
          case "em"            => em = set(em)
          case "wid"           => wid = set(wid)
          case "t"             => t = set(t)
          case "serId"         => serId = set(serId)
          case "serManifest"   => serManifest = set(serManifest)
          case "eventManifest" => eventManifest = set(eventManifest)
          case "writerUuid"    => writerUuid = set(writerUuid)
          case "timestamp"     => timestamp = set(timestamp)
          case _               => () // as the circe decoder, other keys are ignored
        }
      }

      private def peek: Char = if (i < s.length) s.charAt(i) else throw fallback

      private def expect(c: Char): Unit =
        if (peek == c) i += 1 else throw fallback

      private def skipWhitespace(): Unit =
        while (i < s.length && { val c = s.charAt(i); c == ' ' || c == '\n' || c == '\r' || c == '\t' }) i += 1

      // A string, null, or an integer (Long); anything else falls back
      private def value(): Any = peek match {
        case '"' =>
          i += 1
          string()
        case 'n' =>
          if (s.startsWith("null", i)) {
            i += 4
            null
          } else throw fallback
        case c if c == '-' || (c >= '0' && c <= '9') => integer()
        case _                                       => throw fallback
      }

      private def integer(): Long = {
        val start = i
        if (peek == '-') i += 1
        val digitsStart = i
        while (i < s.length && s.charAt(i) >= '0' && s.charAt(i) <= '9') i += 1
        val digits = i - digitsStart
        // no digit, a leading zero, longer than any Long, or followed by a fraction or exponent
        if (digits == 0 || digits > 19 || (digits > 1 && s.charAt(digitsStart) == '0')) throw fallback
        if (i < s.length && { val c = s.charAt(i); c == '.' || c == 'e' || c == 'E' }) throw fallback
        try java.lang.Long.parseLong(s, start, i, 10)
        catch { case _: NumberFormatException => throw fallback } // beyond a Long
      }

      // The rest of a string whose opening quote was read
      private def string(): String = {
        val start = i
        while (i < s.length && { val c = s.charAt(i); c != '"' && c != '\\' && c >= ' ' }) i += 1
        if (i >= s.length) throw fallback
        if (s.charAt(i) == '"') {
          val result = s.substring(start, i)
          i += 1
          result
        } else if (s.charAt(i) == '\\') {
          val sb = new java.lang.StringBuilder(s.length - start)
          sb.append(s, start, i)
          var closed = false
          while (!closed) {
            if (i >= s.length) throw fallback
            val c = s.charAt(i)
            if (c == '"') {
              i += 1
              closed = true
            } else if (c == '\\') {
              if (i + 1 >= s.length) throw fallback
              s.charAt(i + 1) match {
                case '"'  => sb.append('"')
                case '\\' => sb.append('\\')
                case '/'  => sb.append('/')
                case 'b'  => sb.append('\b')
                case 'f'  => sb.append('\f')
                case 'n'  => sb.append('\n')
                case 'r'  => sb.append('\r')
                case 't'  => sb.append('\t')
                case 'u' =>
                  if (i + 6 > s.length) throw fallback
                  var code = 0
                  var k = i + 2
                  while (k < i + 6) {
                    val digit = Character.digit(s.charAt(k), 16)
                    if (digit < 0) throw fallback
                    code = code * 16 + digit
                    k += 1
                  }
                  sb.append(code.toChar)
                  i += 4
                case _ => throw fallback
              }
              i += 2
            } else if (c < ' ') throw fallback
            else {
              sb.append(c)
              i += 1
            }
          }
          sb.toString
        } else throw fallback // a control character
      }
    }
  }
}
