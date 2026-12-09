package org.apache.pekko.persistence.postgres
package journal.dao

import org.apache.pekko.persistence.postgres.db.{BatchWriter, LaneJob}

import java.sql.Connection
import scala.collection.immutable.Seq
import scala.concurrent.{Future, Promise}
import scala.util.Try

/** The rows of one `asyncWriteMessages` call (of one persistence id), queued on a writer lane. Completes with `result`
  * once they are written.
  */
final private[dao] class JournalWriteJob(
    val rows: Seq[JournalRow],
    result: Seq[Try[Unit]],
    val writer: BatchWriter[JournalWriteJob]
) extends LaneJob {
  private val promise = Promise[Seq[Try[Unit]]]()

  val weight: Int = rows.size

  def future: Future[Seq[Try[Unit]]] = promise.future

  override def succeed(): Unit = promise.trySuccess(result)

  override def fail(cause: Throwable): Unit = promise.tryFailure(cause)

  override def hasSucceeded: Boolean = promise.future.value.exists(_.isSuccess)
}

/** Writes the batches of journal rows of the plain layout: one INSERT, in auto-commit mode. */
private[dao] class JournalRowsWriter(rowsInsert: JournalRowsInsert, val maxBatchWeight: Int)
    extends BatchWriter[JournalWriteJob] {
  override def write(connection: Connection, jobs: scala.collection.IndexedSeq[JournalWriteJob]): Unit = {
    rowsInsert.insert(connection, jobs)
    ()
  }
}
