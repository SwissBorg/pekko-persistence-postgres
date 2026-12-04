---
layout: page
title: Connections and threads
permalink: /deadlocks
nav_order: 15
has_toc: true
---

# Connections and threads
{: .no_toc }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

Each plugin runs its statements on a `PostgresDatabase`: the `javax.sql.DataSource` its
[database provider](configuration#customized-loading-of-the-db-connection) supplies (by default a HikariCP pool built
from the plugin's `db` block), plus threads the plugin owns on it. Several plugins configured with the same shared
database share one instance: one pool, one set of threads.

Every statement runs synchronously, with plain JDBC, on one of those threads: there is no effect runtime and no
executor between the plugin and the driver, and a statement that needs no transaction runs in auto-commit mode, so it
costs one round trip.

## Writer lanes

The journal's writes run on writer lanes (`db.writer-lanes`; by default a quarter of the pool, between 2 and 4, or 1
for a pool under 4 connections). A lane is one thread, which borrows a connection for each batch (see
[Connections](#connections)).

- Writes are routed to a lane by the hash of their persistence id, so the writes of a persistent actor stay in order.
- A lane takes the first write queued on it, drains whatever else is queued (up to `postgres-journal.batchSize` rows),
  inserts all of it with one multi-row INSERT in auto-commit mode, then completes every write of the batch.
- `postgres-journal.bufferSize` bounds the writes queued on one lane: beyond it, a write fails at once.
- On an `SQLException`, every write of the batch fails (a journal write failure: the plugin never retries a write whose
  outcome is unknown). The lane discards its connection, rather than give it back to the pool, when the failure may
  have left it unusable: an `SQLException`
  of SQL state class 08 (connection exception) or 57 (operator intervention: a server shutting down, a backend
  terminated), one without SQL state, a fatal error, or a connection no longer in auto-commit mode. A statement that
  failed on its own (a unique violation, or a statement timeout or cancel, 57014) goes back to the pool.
- By default a lane waits for the outcome of its INSERT, as 0.9.x did: a dead socket (a dropped NAT entry, a host gone
  without a reset) is detected by TCP keepalive or by the driver, the AWS JDBC wrapper's failure detection for
  instance. `db.writer-network-timeout` makes the lane give up after that long instead (the driver's network timeout
  on the lanes' connections), but an INSERT given up on can still commit on the server afterwards: its writes were
  reported failed, and the persistent actor may already have recovered without them and fail its next write on a
  duplicate sequence number. Set it only with that in mind, above the journal's `circuit-breaker.call-timeout`.
- The lanes start with the journal: the first write does not wait for a thread to start.
- The partitioned layouts create their partitions on the lane's own connection: the nested partitions layout a missing
  partition before the INSERT, the layout partitioned by `ordering` the next partitions ahead of need, after
  completing the write.

## Reader threads

Everything else runs on reader threads (`db.reader-threads`; by default 8): replays and highest sequence numbers, snapshot loads, saves and
deletes, tag lookups and inserts, journal deletes and in-place updates, and the read journal's queries.

- Readers start on demand, and each borrows a connection for each read.
- A replay reads pages of `postgres-journal.replayBatchSize` events, one statement each, after the highest sequence
  number, which Pekko reads first. In the partitioned layout with journal metadata, a page whose events a window of
  partitions missed runs one more statement per window (`replayPartitionWindows`), on the same reader and connection,
  and a replay that does not find the journal metadata row its highest sequence number read looked up reads it first.
  The highest sequence number of a persistence id without a journal metadata row takes two statements.
  The read journal's batches of events by persistence id do the same (`partition-windows`).
- A read is completed on its reader thread; when a read queues another one from a reader thread (the second step of a
  recovery, say), it runs on that same reader, with no extra hand-off.
- A reader replaces its connection on the same failures as a lane (class 08 or 57 but 57014, no SQL state, a fatal
  error, a connection left out of auto-commit mode); after any other `SQLException` it keeps it.
- At most `db.queueSize` reads (10000) wait for a reader; beyond that a read fails at once.

## Connections

Each lane batch and each read borrows a connection from the pool and gives it back right after, like any other user
of the pool: the pool shrinks back to its minimum idle connections when the plugin is quiet, and a dead connection is
found by the pool's check on borrow rather than by a failing statement. That check is a round trip, about a
millisecond on a real network, which HikariCP runs on a connection that sat idle for more than 500 ms.

What it costs, measured against a local database (median latency of a persist):

| | back to back | 200 ms between persists | 700 ms between persists |
|---|---|---|---|
| borrow per batch | 0.245 ms | 1.25 ms | 1.84 ms |
| borrow per batch, HikariCP's check skipped | 0.236 ms | 1.15 ms | 1.29 ms |
| 0.9.x, single-statement INSERT | 0.266 ms | 1.66 ms | 2.39 ms |

Recoveries take the same time either way. HikariCP skips the check for a connection used more recently than its
`com.zaxxer.hikari.aliveBypassWindowMs` system property (500 ms by default, for every HikariCP pool of the JVM):
raising it removes that round trip after longer idle periods, at the price of a dead connection found by a failing
statement. HikariCP's `keepaliveTime` checks idle connections in the background, off the critical path, which narrows
that window.

The release candidates of 0.10.0 could also keep (pin) a connection per thread (`db.pin-connections`). That saved the
same round trip as raising `aliveBypassWindowMs`, and no more, while it held the connections for good and hid the
pool's load from its metrics: it was removed. Its settings are ignored, with a warning.

## Metrics

`PostgresDatabase.stats` returns a snapshot of the lanes and readers, cheap enough to read on every scrape, and never
starts them. A metrics registry reads it the way it reads its connection pool's figures (HikariCP's `PoolStats`):

- per lane: the jobs waiting and in flight, and since the lanes started, the batches, failed batches, jobs and rows
  written, the time spent writing, the time jobs waited in the queue, and the jobs refused because
  `postgres-journal.bufferSize` jobs were already waiting;
- for the readers: their limit, how many run and how many are idle, the reads waiting, and since the readers started,
  the reads run and failed, the time spent running them, the time reads waited, and the reads refused because
  `db.queueSize` reads were already waiting.

The time spent working per second is a lane's utilisation (1 for a lane that is always busy), or the readers' summed
over all of them; the time waited over the jobs or reads gives the mean wait. A lane close to 1, or waits growing with
the queue, means writes or reads are queued faster than the database answers them.

## Deadlocks

No thread of the plugin waits for another one while it holds a connection: a lane only waits for the database, and a
reader never blocks inside a read waiting for another read. The threads never borrow a second connection either: they
wait in the pool for one another as the users of any pool do, never while holding a connection.

Closing a database tells its lanes and readers to stop and waits for them, 10 seconds at most in all: each completes
the batch or read it is running, what is queued fails, and a thread still waiting for a connection after 2 seconds (the
database unreachable) is interrupted.
