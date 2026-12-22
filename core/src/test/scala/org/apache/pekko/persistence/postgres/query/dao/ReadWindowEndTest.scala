package org.apache.pekko.persistence.postgres
package query.dao

import com.typesafe.config.{ConfigFactory, ConfigValueFactory}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.persistence.postgres.config.ReadJournalConfig
import org.apache.pekko.persistence.postgres.db.PostgresDatabase
import org.apache.pekko.persistence.postgres.journal.dao.JournalStatements.JournalMetadata
import org.apache.pekko.persistence.postgres.tag.TagIdResolver
import org.apache.pekko.serialization.SerializationExtension
import org.apache.pekko.stream.scaladsl.Sink
import org.postgresql.ds.PGSimpleDataSource

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.sql.Connection
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

object ReadWindowEndTest {

  /** Connections that are always valid and run no statement. */
  private class NoStatementDataSource extends PGSimpleDataSource {
    override def getConnection: Connection =
      Proxy
        .newProxyInstance(
          getClass.getClassLoader,
          Array[Class[?]](classOf[Connection]),
          new InvocationHandler {
            override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef =
              method.getName match {
                case "isValid" | "getAutoCommit"                         => java.lang.Boolean.TRUE
                case "isClosed"                                          => java.lang.Boolean.FALSE
                case "prepareStatement" | "createStatement"              => throw new AssertionError("a statement")
                case _ if method.getReturnType == java.lang.Integer.TYPE => Integer.valueOf(0)
                case _                                                   => null
              }
          }
        )
        .asInstanceOf[Connection]
  }

  private object NoTags extends TagIdResolver {
    override def getOrAssignIdsFor(tags: Set[String]): Future[Map[String, Int]] = Future.successful(Map.empty)
    override def lookupIdFor(name: String): Future[Option[Int]] = Future.successful(None)
  }

  final private case class WindowRead(partitions: Int, fromSequenceNr: Long, toSequenceNr: Long, max: Long)
}

/** The sequence numbers the read journal asks its partition windows for. The windows are in memory: this test needs no
  * database.
  */
class ReadWindowEndTest extends SimpleSpec {
  import ReadWindowEndTest.*

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 10.seconds, interval = 50.millis)

  private val config = ConfigFactory.load("partitioned-application-with-use-journal-metadata.conf")
  private val readConfig = config
    .getConfig("postgres-read-journal")
    .withValue("use-journal-metadata", ConfigValueFactory.fromAnyRef(true))
    .withValue("partition-windows", ConfigValueFactory.fromAnyRef(List(2, 16).asJava))
    .withValue("tables.journal.partitions.size", ConfigValueFactory.fromAnyRef(10))

  it should "not ask a window for events beyond the batch, which only follow a gap" in {
    implicit val system: ActorSystem = ActorSystem("read-window-end", config)
    import system.dispatcher
    val database = PostgresDatabase(new NoStatementDataSource, readConfig, allowShutdown = true, () => ())
    try {
      val asked = new ConcurrentLinkedQueue[WindowRead]()
      val dao = new PartitionedReadJournalDao(
        database,
        new ReadJournalConfig(readConfig),
        SerializationExtension(system),
        NoTags
      ) {
        // Events 1 to 1000, of which the narrow window holds the first one only
        override protected[dao] def windowMetadata(connection: Connection, pid: String): Option[JournalMetadata] =
          Some(JournalMetadata(maxSequenceNr = 1000, minOrdering = 1, maxOrdering = 1000))

        override protected[dao] def readWindow(
            connection: Connection,
            persistenceId: String,
            fromSequenceNr: Long,
            toSequenceNr: Long,
            max: Long,
            metadata: JournalMetadata,
            partitions: Int
        ): Vector[JournalRow] = {
          asked.add(WindowRead(partitions, fromSequenceNr, toSequenceNr, max))
          val last = if (partitions == 2) 1L else math.min(toSequenceNr, fromSequenceNr + max - 1)
          (fromSequenceNr to last).toVector
            .map(n => JournalRow(n, deleted = false, persistenceId, n, Array.emptyByteArray, Nil, io.circe.Json.obj()))
        }
      }

      dao.messages("pid", 1, Long.MaxValue, 3).runWith(Sink.seq).futureValue should have size 3
      asked.asScala.toList shouldBe List(WindowRead(2, 1, 3, 3), WindowRead(16, 2, 3, 2))

      // The end asked for, when it comes before the end of the batch
      asked.clear()
      dao.messages("pid", 1, 2, 3).runWith(Sink.seq).futureValue should have size 2
      asked.asScala.toList shouldBe List(WindowRead(2, 1, 2, 3), WindowRead(16, 2, 2, 2))
    } finally {
      database.close()
      system.terminate().futureValue(timeout(30.seconds))
    }
  }
}
