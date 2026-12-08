package org.apache.pekko.persistence.postgres.db

import org.slf4j.{Logger, LoggerFactory}

import java.sql.Connection
import java.util.concurrent.{ConcurrentLinkedQueue, LinkedBlockingQueue, RejectedExecutionException, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, LongAdder}
import javax.sql.DataSource
import scala.concurrent.{Future, Promise}
import scala.util.control.NonFatal

/** The plugin's reader threads: they run the read statements (replay, highest sequence number, snapshot loads, tag
  * lookups, read journal queries), each on a pooled connection pinned to the thread while it is healthy (see
  * [[PinnedConnection]]).
  *
  * Why pinned readers rather than borrowing from the pool for each read on a dedicated executor: a read that follows an
  * idle period (an actor recovering, a read journal polling every second) would pay HikariCP's validity check on
  * borrow, one round trip, for every connection idle for more than 500 ms; a pinned connection is kept valid by its
  * thread's keepalive, off the critical path. Back to back the two are equal.
  *
  * Threads start on demand, when a task is queued and no reader is idle, up to the limit; a reader counts as idle from
  * just before it completes a task, so that a read submitted on that completion waits for it rather than starting
  * another reader. A started reader keeps its connection. A task runs on one reader thread from start to end with the
  * connection in auto-commit mode; it may open a transaction (a cursor with a fetch size, for a large scan) but must
  * end it. After a task fails on a connection failure ([[DbErrors.mustReplaceConnection]]), or leaves a transaction
  * open, its connection is discarded and the next task gets a fresh one; a statement that failed on its own leaves the
  * connection to the next task.
  *
  * When the limit is lowered ([[limitTo]]: the database started its writer lanes, which take connections of the same
  * pool), the readers above it stop as soon as they are idle and give their connections back.
  *
  * @param maxQueued
  *   the most tasks waiting for a reader: a task is rejected at once beyond that
  */
final class ReaderPool private[db] (
    dataSource: DataSource,
    pinning: PinningSettings,
    initialLimit: Int,
    name: String,
    maxQueued: Int = DatabaseSettings.DefaultQueueSize
) extends AutoCloseable {
  import ReaderPool.*

  private val queue = new LinkedBlockingQueue[Task[?]]()
  private val started = new AtomicInteger(0)
  private val idle = new AtomicInteger(0)
  private val threads = new ConcurrentLinkedQueue[Thread]()
  @volatile private var limit: Int = math.max(1, initialLimit)
  @volatile private var running = true

  // The readers' figures, for stats: several reader threads add to them
  private val tasks = new LongAdder()
  private val failedTasks = new LongAdder()
  private val busyNanos = new LongAdder()
  private val queueWaitNanos = new LongAdder()
  private val rejected = new LongAdder()

  /** Runs `read` on a reader thread with its pinned connection. The future completes on that thread: keep the
    * transformations of its result cheap or move them to another execution context. A read must not block waiting for
    * another read of the same pool.
    */
  def run[A](read: Connection => A): Future[A] = {
    val task = new Task[A](read)
    if (!running) task.promise.tryFailure(stopped())
    else if (queue.size() >= maxQueued) {
      rejected.increment()
      task.promise.tryFailure(
        new RejectedExecutionException(s"$name: $maxQueued reads are already waiting for a reader (db.queueSize)")
      )
    } else {
      queue.offer(task)
      // A read queued by a reader thread (typically from the completion of the previous read of a recovery) waits for
      // that reader, which is about to be free, rather than starting another one: consecutive reads stay on one
      // connection without a thread hop
      if (idle.get() < queue.size() && (CurrentPool.get() ne this)) startReader()
      if (!running) failQueued()
    }
    task.promise.future
  }

  /** The most reader threads. */
  def maxThreads: Int = limit

  /** The reader threads running. */
  def startedThreads: Int = started.get()

  /** The readers' figures, for metrics (see [[DatabaseStats]]). */
  def stats: ReaderStats =
    new ReaderStats(
      limit,
      started.get(),
      idle.get(),
      queue.size(),
      tasks.sum(),
      failedTasks.sum(),
      busyNanos.sum(),
      queueWaitNanos.sum(),
      rejected.sum()
    )

  /** Lowers (or raises) the most reader threads: readers above the new limit stop when they are next idle. */
  private[db] def limitTo(maxThreads: Int): Unit = {
    limit = math.max(1, maxThreads)
    var excess = started.get() - limit
    while (excess > 0) {
      queue.offer(RetireSignal)
      excess -= 1
    }
  }

  private def startReader(): Unit = {
    var n = started.get()
    while (n < limit) {
      if (started.compareAndSet(n, n + 1)) {
        val thread = new Thread(new Reader(n), s"$name-reader-$n")
        thread.setDaemon(true)
        threads.add(thread)
        thread.start()
        return
      }
      n = started.get()
    }
  }

  // Whether the reader calling it may stop: the readers are above the limit
  private def retire(): Boolean = {
    var n = started.get()
    while (n > limit) {
      if (started.compareAndSet(n, n - 1)) return true
      n = started.get()
    }
    false
  }

  /** Stops the readers: running tasks complete, queued ones fail. Waits for the readers to stop, see
    * [[PluginThreads.awaitStopped]].
    */
  override def close(): Unit = {
    stop()
    PluginThreads.awaitStopped(threads.toArray(Array.empty[Thread]).toSeq, PluginThreads.deadline(), name)
    afterStopped()
  }

  /** Tells the readers to stop, without waiting. */
  private[db] def stop(): Unit = {
    running = false
    var i = 0
    while (i < started.get()) {
      queue.offer(StopSignal)
      i += 1
    }
  }

  private[db] def runningThreads: Seq[Thread] = threads.toArray(Array.empty[Thread]).toSeq

  /** Once the readers stopped: fails the tasks left. */
  private[db] def afterStopped(): Unit = failQueued()

  private def stopped() = new IllegalStateException(s"$name readers are stopped")

  private def failQueued(): Unit = {
    var task = queue.poll()
    while (task ne null) {
      task.promise.tryFailure(stopped())
      task = queue.poll()
    }
  }

  final private class Reader(index: Int) extends Runnable {
    private val pinned = new PinnedConnection(dataSource, pinning, s"$name-reader-$index")
    // Whether the reader already counts as idle, from just before it completed its last task (see countIdle). Only the
    // reader's thread uses it, as its pinned connection
    private var countedIdle = false

    override def run(): Unit = {
      CurrentPool.set(ReaderPool.this)
      var retired = false
      try {
        while (running && !retired) {
          // Nothing may end the thread while the pool runs: it counts as started, and the tasks would wait for it
          try {
            if (countedIdle) countedIdle = false else idle.incrementAndGet()
            val task =
              try queue.poll(pinned.nanosUntilMaintenance(System.nanoTime()), TimeUnit.NANOSECONDS)
              catch { case _: InterruptedException => null }
              finally idle.decrementAndGet()
            if (task eq null) pinned.maintain(System.nanoTime())
            else if (task eq RetireSignal) retired = retire()
            else if (task ne StopSignal) {
              val start = System.nanoTime()
              queueWaitNanos.add(start - task.queuedAt)
              val succeeded = runTask(task)
              busyNanos.add(System.nanoTime() - start)
              tasks.increment()
              if (!succeeded) failedTasks.increment()
            }
          } catch {
            case t: Throwable =>
              log.error(s"$name-reader-$index failed to maintain its connection, it borrows another one", t)
              pinned.discard()
          }
        }
      } finally {
        if (countedIdle) idle.decrementAndGet()
        if (running && !retired) started.decrementAndGet()
        threads.remove(Thread.currentThread())
        pinned.release()
      }
    }

    // Whether the read succeeded
    private def runTask[A](task: Task[A]): Boolean = {
      val connection =
        try pinned.get()
        catch {
          case t: Throwable =>
            countIdle()
            task.promise.tryFailure(t)
            if (!NonFatal(t)) log.error(s"$name-reader-$index failed to borrow a connection with a fatal error", t)
            return false
        }
      var reusable = true
      try {
        val result = task.read(connection)
        if (!leftInAutoCommit(connection)) {
          log.warn(s"$name-reader-$index: a read left a transaction open, its connection is discarded")
          pinned.discard()
          reusable = false
        }
        val now = System.nanoTime()
        val rotate = beforeCompletion(reusable, now)
        task.promise.trySuccess(result)
        if (rotate) pinned.afterUse(now)
        true
      } catch {
        case t: Throwable =>
          if (DbErrors.mustReplaceConnection(t) || !leftInAutoCommit(connection)) {
            pinned.discard()
            reusable = false
          }
          val now = System.nanoTime()
          val rotate = beforeCompletion(reusable, now)
          task.promise.tryFailure(t)
          if (rotate) pinned.afterUse(now)
          if (!NonFatal(t)) log.error(s"$name-reader-$index failed a read with a fatal error", t)
          false
      }
    }

    // Records the use of the connection before the task completes, unless that means rotating a connection pinned for
    // too long (a borrow, which may wait): then true, and the rotation happens once the task completed, delaying the
    // next task of this reader, never the one that just ran. Otherwise the reader counts as idle before the task
    // completes, as it is as soon as it can be.
    private def beforeCompletion(reusable: Boolean, now: Long): Boolean =
      if (reusable && pinned.rotationDue(now)) true
      else {
        if (reusable) pinned.afterUse(now)
        countIdle()
        false
      }

    // Counts the reader as idle before it completes a task, when nothing is left to do but poll the queue again: a read
    // submitted on that completion, from any thread, finds it idle and waits for it rather than starting another
    // reader (with a connection of its own) while this one is about to be free. Once per task: a completion that throws
    // (a fatal error in a callback) runs the failure path after the success path counted it
    private def countIdle(): Unit =
      if (!countedIdle) {
        idle.incrementAndGet()
        countedIdle = true
      }

    private def leftInAutoCommit(connection: Connection): Boolean =
      try connection.getAutoCommit
      catch { case NonFatal(_) => false }
  }
}

private[db] object ReaderPool {
  private val log: Logger = LoggerFactory.getLogger(classOf[ReaderPool])

  // The pool of the reader thread running, if any
  private val CurrentPool = new ThreadLocal[ReaderPool]()

  final private class Task[A](val read: Connection => A) {
    val promise: Promise[A] = Promise[A]()
    // When the read was submitted (System.nanoTime), for the queue wait
    val queuedAt: Long = System.nanoTime()
  }

  private val StopSignal: Task[Unit] = new Task[Unit](_ => ())
  private val RetireSignal: Task[Unit] = new Task[Unit](_ => ())
}
