package org.apache.pekko.persistence.postgres.db

import org.slf4j.{Logger, LoggerFactory}

import java.sql.Connection
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource
import scala.collection.mutable.ArrayBuffer
import scala.util.control.NonFatal

/** Writes the batches of a [[WriterLanes]] lane. Jobs of the same writer instance that are queued one behind the other
  * on a lane are written together.
  */
abstract class BatchWriter[J <: LaneJob] {

  /** Most total [[LaneJob.weight]] of one batch. A single job heavier than this is still written, alone. */
  def maxBatchWeight: Int

  /** Writes the jobs of a batch with the lane's connection, which is in auto-commit mode and must be left in it.
    *
    * When this returns, the lane completes every job not completed yet; when it throws, the lane fails every job not
    * completed yet with that exception and discards the connection. A job that cannot be written while the others can
    * is failed here (`job.fail(...)`) and left out; a failure of the connection itself must be thrown, for the lane to
    * replace the connection. Called on the lane thread; `jobs` is only valid during the call.
    */
  def write(connection: Connection, jobs: scala.collection.IndexedSeq[J]): Unit

  final private[db] def writeJobs(connection: Connection, jobs: scala.collection.IndexedSeq[LaneJob]): Unit =
    write(connection, jobs.asInstanceOf[scala.collection.IndexedSeq[J]])
}

/** A unit of work for a writer lane: typically the rows of one `asyncWriteMessages` call and the promise of its result.
  */
abstract class LaneJob {

  /** The writer of this job. */
  def writer: BatchWriter[? <: LaneJob]

  /** The job's share of [[BatchWriter.maxBatchWeight]]: for journal writes, its number of rows. */
  def weight: Int

  /** Completes the job successfully, unless it is already completed. */
  def succeed(): Unit

  /** Fails the job, unless it is already completed. */
  def fail(cause: Throwable): Unit

  /** Whether the job is already completed: a batch that throws once all its jobs are completed (work a writer does
    * after the write) does not count as failed. False by default, which counts every batch that throws as failed.
    */
  def isCompleted: Boolean = false

  // When the job was queued (System.nanoTime), for the lane's queue wait: written before the queue hands it to the lane
  private[db] var queuedAt: Long = 0L
}

/** The journal's writer lanes.
  *
  * A lane is one thread with one pooled connection pinned to it while it is healthy (see [[PinnedConnection]]). Jobs
  * are routed to a lane by a key, the persistence id, so that the writes of one persistence id run one after the other,
  * in submission order. A lane takes the first pending job, drains the jobs queued behind it for the same writer up to
  * the writer's batch weight, writes them all at once (for the journal: one multi-row INSERT in auto-commit mode, a
  * single round trip), then completes every job of the batch, on the lane thread.
  *
  * On any failure of a batch, every job of the batch fails (a write whose outcome is unknown is never retried); after a
  * connection failure, the connection is discarded and a fresh one is borrowed right away, before the next batch. With
  * a network timeout (`db.writer-network-timeout`, off by default), a statement whose answer does not arrive in time is
  * such a failure, at the price of an INSERT that may still commit after its writes were reported failed.
  */
final class WriterLanes private[db] (
    dataSource: DataSource,
    pinning: PinningSettings,
    laneCount: Int,
    name: String
) extends AutoCloseable {
  import WriterLanes.*

  private val lanes: Array[Lane] = Array.tabulate(math.max(1, laneCount))(i => new Lane(i))
  lanes.foreach(_.thread.start())

  /** The number of lanes. */
  def size: Int = lanes.length

  /** The lane a key is routed to. */
  def laneOf(key: String): Int = Math.floorMod(key.hashCode, lanes.length)

  /** Jobs waiting on the lane of `key`, not counting the batch being written. */
  def queued(key: String): Int = lanes(laneOf(key)).queue.size

  /** Queues a job on the lane of `key`. The job is completed on the lane thread. */
  def submit(key: String, job: LaneJob): Unit = lanes(laneOf(key)).submit(job)

  /** Queues a job on the lane of `key` unless `maxQueued` jobs or more already wait on it (not counting the batch being
    * written): then returns false, counts a rejected job and leaves the job uncompleted.
    */
  def trySubmit(key: String, job: LaneJob, maxQueued: Int): Boolean = {
    val lane = lanes(laneOf(key))
    if (lane.queue.size >= maxQueued) {
      lane.rejected.incrementAndGet()
      false
    } else {
      lane.submit(job)
      true
    }
  }

  /** The figures of each lane, for metrics (see [[DatabaseStats]]). */
  def stats: IndexedSeq[LaneStats] = lanes.toIndexedSeq.map(_.stats)

  /** Stops the lanes: the batch being written completes, queued jobs fail. Waits for the lanes to stop, see
    * [[PluginThreads.awaitStopped]].
    */
  override def close(): Unit = {
    stop()
    PluginThreads.awaitStopped(threads, PluginThreads.deadline(), name)
    afterStopped()
  }

  /** Tells the lanes to stop, without waiting. */
  private[db] def stop(): Unit = lanes.foreach(_.stop())

  private[db] def threads: Seq[Thread] = lanes.toSeq.map(_.thread)

  /** Once the lanes stopped: fails the jobs left behind a lane that did not stop in time. */
  private[db] def afterStopped(): Unit = lanes.foreach(_.failQueued())

  final private class Lane(index: Int) extends Runnable {
    val queue = new LinkedBlockingQueue[LaneJob]()
    val thread = new Thread(this, s"$name-lane-$index")
    thread.setDaemon(true)

    @volatile private var running = true
    private val batch = new ArrayBuffer[LaneJob](64)

    // The lane's figures. Only the lane thread writes the volatile ones, once per batch: read from any thread by stats
    @volatile private var inFlightJobs = 0
    @volatile private var batches = 0L
    @volatile private var failedBatches = 0L
    @volatile private var jobs = 0L
    @volatile private var weightWritten = 0L
    @volatile private var busyNanos = 0L
    @volatile private var queueWaitNanos = 0L
    val rejected = new AtomicLong()

    def stats: LaneStats =
      new LaneStats(
        index,
        queue.size,
        inFlightJobs,
        batches,
        failedBatches,
        jobs,
        weightWritten,
        busyNanos,
        queueWaitNanos,
        rejected.get()
      )
    private val pinned = new PinnedConnection(dataSource, pinning, thread.getName)

    def submit(job: LaneJob): Unit =
      if (!running) job.fail(stopped())
      else {
        job.queuedAt = System.nanoTime()
        queue.offer(job)
        // close() may have run between the check and the offer: its job would never be taken
        if (!running) failQueued()
      }

    def stop(): Unit = {
      running = false
      queue.offer(StopSignal)
    }

    private def stopped() = new IllegalStateException(s"${thread.getName} is stopped")

    override def run(): Unit = {
      try pinned.ensureQuietly()
      catch { case t: Throwable => log.error(s"${thread.getName} failed to borrow its connection", t) }
      while (running) {
        // Nothing may end the thread while the lanes run: the jobs routed to it would wait forever
        try {
          val first =
            try queue.poll(pinned.nanosUntilMaintenance(System.nanoTime()), TimeUnit.NANOSECONDS)
            catch { case _: InterruptedException => null }
          if (first eq null) pinned.maintain(System.nanoTime())
          else if (first ne StopSignal) writeBatch(first)
        } catch {
          case t: Throwable =>
            log.error(s"${thread.getName} failed to maintain its connection, it borrows another one", t)
            pinned.discard()
        }
      }
      failQueued()
      pinned.release()
    }

    private def writeBatch(first: LaneJob): Unit = {
      val writer = first.writer
      batch += first
      var weight = first.weight
      var next = queue.peek()
      while ((next ne null) && (next.writer eq writer) && weight + next.weight <= writer.maxBatchWeight) {
        val taken = queue.poll()
        if (taken eq next) {
          batch += taken
          weight += taken.weight
          next = queue.peek()
        } else {
          // Only a submitter seeing the lanes stopped drains the queue meanwhile: it failed `next`, and `taken`, which
          // this lane removed, must fail as well
          if ((taken ne null) && (taken ne StopSignal)) taken.fail(stopped())
          next = null
        }
      }
      val start = System.nanoTime()
      var waited = 0L
      var i = 0
      while (i < batch.length) {
        waited += start - batch(i).queuedAt
        i += 1
      }
      inFlightJobs = batch.length
      var failed = false
      try {
        writer.writeJobs(pinned.get(), batch)
        val now = System.nanoTime()
        i = 0
        while (i < batch.length) {
          batch(i).succeed()
          i += 1
        }
        // Rotating a connection pinned for too long happens now, after the write, not before the next one
        pinned.afterUse(now)
      } catch {
        case t: Throwable =>
          // The batch failed if one of its jobs was not completed: a writer may throw after completing them all
          failed = batch.exists(!_.isCompleted)
          // Fatal errors included: a job left uncompleted would leave its persistent actor waiting forever
          batch.foreach(_.fail(t))
          if (pinned.isPinned) {
            // A statement that failed on its own leaves the connection usable (an INSERT over several statements rolls
            // back and restores auto-commit): the lane replaces it only after a connection failure or a fatal error,
            // or when a transaction was left open
            if (DbErrors.mustReplaceConnection(t) || !inAutoCommit(pinned.get())) {
              pinned.discard()
              pinned.ensureQuietly()
            } else pinned.afterUse(System.nanoTime())
          }
          if (!NonFatal(t)) log.error(s"${thread.getName} failed a batch with a fatal error", t)
      } finally {
        busyNanos += System.nanoTime() - start
        queueWaitNanos += waited
        jobs += batch.length
        weightWritten += weight
        if (failed) failedBatches += 1
        batches += 1
        inFlightJobs = 0
        batch.clear()
      }
    }

    private def inAutoCommit(connection: java.sql.Connection): Boolean =
      try connection.getAutoCommit
      catch { case NonFatal(_) => false }

    def failQueued(): Unit = {
      var job = queue.poll()
      while (job ne null) {
        if (job ne StopSignal) job.fail(stopped())
        job = queue.poll()
      }
    }
  }
}

private[db] object WriterLanes {
  private val log: Logger = LoggerFactory.getLogger(classOf[WriterLanes])

  private object StopSignal extends LaneJob {
    override def writer: BatchWriter[? <: LaneJob] = null
    override def weight: Int = 0
    override def succeed(): Unit = ()
    override def fail(cause: Throwable): Unit = ()
  }
}

/** Stopping the plugin's threads. */
private[db] object PluginThreads {
  private val log: Logger = LoggerFactory.getLogger(getClass)

  /** How long closing a database waits for its threads in all. */
  val StopTimeoutNanos: Long = TimeUnit.SECONDS.toNanos(10)

  /** How long a thread may take to finish what it is doing once told to stop, before it is interrupted. */
  val InterruptAfterNanos: Long = TimeUnit.SECONDS.toNanos(2)

  def deadline(): Long = System.nanoTime() + StopTimeoutNanos

  /** Waits for threads told to stop, until `deadline` (`System.nanoTime`) at most, all together rather than one after
    * the other. A thread still running [[InterruptAfterNanos]] after this is called (a batch or a read takes far less)
    * is interrupted: that ends a wait for a connection from the pool, which lasts `connectionTimeout` with the database
    * unreachable. A thread still running at the deadline is left behind (a daemon thread) and logged: closing the pool
    * then aborts the statement it waits for.
    */
  def awaitStopped(threads: Iterable[Thread], deadline: Long, owner: String): Unit = {
    val interruptAt = math.min(deadline, System.nanoTime() + InterruptAfterNanos)
    joinUntil(threads, interruptAt)
    threads.foreach(thread => if (thread.isAlive) thread.interrupt())
    joinUntil(threads, deadline)
    val running = threads.filter(_.isAlive)
    if (running.nonEmpty)
      log.warn(s"$owner: threads still running after being stopped: ${running.map(_.getName).mkString(", ")}")
  }

  private def joinUntil(threads: Iterable[Thread], until: Long): Unit =
    threads.foreach { thread =>
      val left = until - System.nanoTime()
      if (left > 0 && thread.isAlive)
        try thread.join(math.max(1L, TimeUnit.NANOSECONDS.toMillis(left)))
        catch { case _: InterruptedException => Thread.currentThread().interrupt() }
    }
}
