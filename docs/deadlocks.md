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
for a pool under 4 connections). A lane is one thread, which borrows a connection for each batch, or keeps one while
it is healthy with `db.pin-connections = on` (see [Pinned connections](#pinned-connections)).

- Writes are routed to a lane by the hash of their persistence id, so the writes of a persistent actor stay in order.
- A lane takes the first write queued on it, drains whatever else is queued (up to `postgres-journal.batchSize` rows),
  inserts all of it with one multi-row INSERT in auto-commit mode, then completes every write of the batch.
- `postgres-journal.bufferSize` bounds the writes queued on one lane: beyond it, a write fails at once.
- On an `SQLException`, every write of the batch fails (a journal write failure: the plugin never retries a write whose
  outcome is unknown). The lane replaces its connection when the failure may have left it unusable: an `SQLException`
  of SQL state class 08 (connection exception) or 57 (operator intervention: a server shutting down, a backend
  terminated), one without SQL state, a fatal error, or a connection no longer in auto-commit mode. A statement that
  failed on its own (a unique violation, or a statement timeout or cancel, 57014) leaves the connection in use.
- By default a lane waits for the outcome of its INSERT, as 0.9.x did: a dead socket (a dropped NAT entry, a host gone
  without a reset) is detected by TCP keepalive or by the driver, the AWS JDBC wrapper's failure detection for
  instance. `db.writer-network-timeout` makes the lane give up after that long instead (the driver's network timeout
  on the lanes' connections), but an INSERT given up on can still commit on the server afterwards: its writes were
  reported failed, and the persistent actor may already have recovered without them and fail its next write on a
  duplicate sequence number. Set it only with that in mind, above the journal's `circuit-breaker.call-timeout`.
- The lanes start with the journal, so the first write does not wait for a connection to be borrowed.
- The partitioned layouts create their partitions on the lane's own connection: the nested partitions layout a missing
  partition before the INSERT, the layout partitioned by `ordering` the next partitions ahead of need, after
  completing the write.

## Reader threads

Everything else runs on reader threads (`db.reader-threads`; by default 8, and with pinned connections at most what
the lanes leave of the pool while they run): replays and highest sequence numbers, snapshot loads, saves and
deletes, tag lookups and inserts, journal deletes and in-place updates, and the read journal's queries. A database
that never runs lanes (the snapshot store's own, say) gives its readers the whole pool; when the lanes start after the readers (a shared database whose
snapshot store started first), the readers above the new limit stop as soon as they are idle.

- Readers start on demand. With pinned connections, a database only pins as many connections as it had concurrent
  reads.
- A replay reads pages of `postgres-journal.replayBatchSize` events, one statement each, after the highest sequence
  number, which Pekko reads first. In the partitioned layout with journal metadata, a replay that does not find the
  journal metadata row its highest sequence number read looked up reads it first, and the highest sequence number of
  a persistence id without a row takes two statements.
- A read is completed on its reader thread; when a read queues another one from a reader thread (the second step of a
  recovery, say), it runs on that same reader, on the same connection, with no extra hand-off.
- A reader replaces its connection on the same failures as a lane (class 08 or 57 but 57014, no SQL state, a fatal
  error, a connection left out of auto-commit mode); after any other `SQLException` it keeps it.
- At most `db.queueSize` reads (10000) wait for a reader; beyond that a read fails at once.

## Pinned connections

By default (`db.pin-connections = off`), each lane batch and each read borrows a connection and gives it back right
after, like any other user of the pool: the pool shrinks back to its minimum idle connections when the plugin is quiet,
and a dead connection is found by the pool's check on borrow rather than by a failing statement. With
`db.pin-connections = on`, a lane or reader keeps its connection between statements instead. This saves the validity
check HikariCP runs on a connection that sat idle for more than 500 ms (one round trip, about a millisecond on a real
network), at the price of connections held for good.

What it changes, measured against a local database (median latency of a persist):

| | back to back | 200 ms between persists | 700 ms between persists |
|---|---|---|---|
| pinned | 0.245 ms | 1.19 ms | 1.44 ms |
| borrow per batch | 0.245 ms | 1.25 ms | 1.84 ms |
| borrow per batch, HikariCP's check skipped | 0.236 ms | 1.15 ms | 1.29 ms |
| 0.9.x, single-statement INSERT | 0.266 ms | 1.66 ms | 2.39 ms |

Recoveries take the same time either way. Borrowing per batch only costs the validity check, after a connection sat
idle for more than 500 ms. HikariCP skips that check for a connection used more recently than its
`com.zaxxer.hikari.aliveBypassWindowMs` system property (500 ms by default), so raising that property gives borrowing
the latency of pinning, with the same trade-off (a dead connection found by a failing statement), but for every
HikariCP pool of the JVM.

To keep pinned connections safe:

- A connection is validated when it is borrowed (by HikariCP, or with `isValid` for another kind of data source).
- A thread idle for `db.connection-keepalive-interval` (10 s) checks its connection, off the critical path, and replaces
  it if the check fails.
- A connection pinned for longer than `db.max-pinned-connection-lifetime` (5 minutes, at most half of HikariCP's
  `maxLifetime`) goes back to the pool and another one is borrowed, right after the connection was last used rather
  than before the next statement. HikariCP never retires a connection in use, so this is what lets rotated credentials
  (IAM tokens) and failovers reach the plugin's connections. A read or a write completes before its thread replaces
  the connection, so the borrow delays the thread's next statement, never the one that just ran.

Consequences for the pool configuration, with pinned connections:

- HikariCP counts a pinned connection as in use. Keep `leakDetectionThreshold` at 0, or above
  `max-pinned-connection-lifetime`, or HikariCP reports every pinned connection as a possible leak.
- Lanes plus readers pin at most the whole pool, and nothing else in the plugin borrows from it. Size
  `maxConnections` for the concurrency you need; the defaults split it as described above (for a pool of 10: 2 lanes,
  up to 8 readers). Configured `writer-lanes` and `reader-threads` are lowered to fit, with a warning. More readers are
  not always faster: on a local database, 16 readers made a burst of recoveries slower than 8, while with a network
  round trip of 1 ms, 8 readers recovered many actors faster than 4.
- The plugin must know the pool size to pin connections: HikariCP's (also through a data source that wraps it), or
  else `maxConnections`, which for a JNDI data source is the number of connections the plugin may take from it. With a
  pool of one connection, or a data source of unknown size, the lanes and readers borrow a connection for each
  operation and give it back right after, like any other user of a pool (and like 0.9.x).
- That holds per `PostgresDatabase`. The default provider gives the plugins that name the same JNDI data source one
  database; a custom provider must not wrap one pool in several instances, or must size their threads to fit together.
- The pool should belong to the plugin: pinned connections are kept while idle, so an application sharing the pool
  has the connections the plugin's threads do not pin.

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
reader never blocks inside a read waiting for another read. The threads never borrow a second connection either, and
with pinned connections they never pin more connections than the pool holds, so none waits for a connection another
one keeps. When they borrow per operation (by default, or when they cannot all pin one), they wait in the pool for one
another as the users of any pool do, never while holding a connection.

Closing a database tells its lanes and readers to stop and waits for them, 10 seconds at most in all: each completes
the batch or read it is running, what is queued fails, and a thread still waiting for a connection after 2 seconds (the
database unreachable) is interrupted.
