package org.apache.pekko.persistence.postgres.db

/** A snapshot of the writer lanes and reader threads of a [[PostgresDatabase]], for metrics (see
  * [[PostgresDatabase.stats]]).
  *
  * The values marked cumulative only grow, from the start of the lanes or of the readers: export them as counters.
  * Their rates give the saturation: `busyNanos` per second is the share of time a lane, or the readers in all, spent
  * working (1 is a lane always busy), and `queueWaitNanos` over `jobs` or `tasks` is the mean time a write or a read
  * waited before it started. The others are gauges, read when the snapshot is taken.
  *
  * @param lanes
  *   one per writer lane, empty until the lanes start (on the first write)
  * @param readers
  *   the reader threads
  */
final class DatabaseStats private[db] (val lanes: IndexedSeq[LaneStats], val readers: ReaderStats) {
  override def toString: String = s"DatabaseStats(lanes = ${lanes.mkString("[", ", ", "]")}, readers = $readers)"
}

/** A writer lane's figures (see [[DatabaseStats]]).
  *
  * @param index
  *   the lane's number, as in its thread name
  * @param queuedJobs
  *   gauge: the jobs waiting on the lane, not counting the batch being written (`postgres-journal.bufferSize` bounds
  *   them)
  * @param inFlightJobs
  *   gauge: the jobs of the batch being written, 0 when the lane is idle
  * @param batches
  *   cumulative: the batches written, failed ones included
  * @param failedBatches
  *   cumulative: the batches that failed, all their jobs with them
  * @param jobs
  *   cumulative: the jobs of those batches (for the journal, one per `asyncWriteMessages` call)
  * @param weight
  *   cumulative: the total weight of those jobs (for the journal, rows)
  * @param busyNanos
  *   cumulative: the time spent writing batches and completing their jobs
  * @param queueWaitNanos
  *   cumulative: for every job of those batches, the time from its submission to the start of its batch
  * @param rejectedJobs
  *   cumulative: the jobs refused because the lane already had as many jobs waiting as allowed
  */
final class LaneStats private[db] (
    val index: Int,
    val queuedJobs: Int,
    val inFlightJobs: Int,
    val batches: Long,
    val failedBatches: Long,
    val jobs: Long,
    val weight: Long,
    val busyNanos: Long,
    val queueWaitNanos: Long,
    val rejectedJobs: Long
) {
  override def toString: String =
    s"LaneStats(index = $index, queuedJobs = $queuedJobs, inFlightJobs = $inFlightJobs, batches = $batches, " +
      s"failedBatches = $failedBatches, jobs = $jobs, weight = $weight, busyNanos = $busyNanos, " +
      s"queueWaitNanos = $queueWaitNanos, rejectedJobs = $rejectedJobs)"
}

/** The reader threads' figures (see [[DatabaseStats]]).
  *
  * @param maxThreads
  *   gauge: the most reader threads
  * @param startedThreads
  *   gauge: the reader threads running
  * @param idleThreads
  *   gauge: the reader threads waiting for a read
  * @param queuedTasks
  *   gauge: the reads waiting for a reader (`db.queueSize` bounds them)
  * @param tasks
  *   cumulative: the reads run, failed ones included
  * @param failedTasks
  *   cumulative: the reads that failed
  * @param busyNanos
  *   cumulative: the time the readers spent running reads, all readers together
  * @param queueWaitNanos
  *   cumulative: for every read run, the time from its submission to its start
  * @param rejectedTasks
  *   cumulative: the reads refused because `db.queueSize` reads were already waiting
  */
final class ReaderStats private[db] (
    val maxThreads: Int,
    val startedThreads: Int,
    val idleThreads: Int,
    val queuedTasks: Int,
    val tasks: Long,
    val failedTasks: Long,
    val busyNanos: Long,
    val queueWaitNanos: Long,
    val rejectedTasks: Long
) {
  override def toString: String =
    s"ReaderStats(maxThreads = $maxThreads, startedThreads = $startedThreads, idleThreads = $idleThreads, " +
      s"queuedTasks = $queuedTasks, tasks = $tasks, failedTasks = $failedTasks, busyNanos = $busyNanos, " +
      s"queueWaitNanos = $queueWaitNanos, rejectedTasks = $rejectedTasks)"
}
