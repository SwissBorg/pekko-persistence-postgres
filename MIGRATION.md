# Migrating from 0.9.x to 0.10

Version 0.10 replaces Slick and slick-pg with plain JDBC, and changes how the plugin uses its connections, to cut the
latency of every persistence call. What it stores does not change:

- The journal, journal metadata, tags and snapshot rows keep their format (`metadata` jsonb with the same keys, `tags`
  as `int[]` of tag ids, `message` and `snapshot` as the serialized bytes). Existing journals replay unchanged, other
  services reading these tables are not affected, and no schema migration is needed.
- The plugin classes and their configuration sections keep their names: `PostgresAsyncWriteJournal`,
  `PostgresSnapshotStore`, `PostgresReadJournal` (scaladsl and javadsl), `postgres-journal`, `postgres-snapshot-store`,
  `postgres-read-journal`, `tables.*`, `dao`, `use-shared-db`, `pekko-persistence-postgres.shared-databases`,
  `pekko-persistence-postgres.database-provider-fqcn`, `logicalDeletion`, the tag cache and
  `journal-sequence-retrieval` settings.

## Checklist

1. Build with Scala 3 (Scala 2.13 is no longer published).
2. Nothing else is required if you use the default database provider and DAOs: a configuration written for 0.9.x keeps
   working through the `slick.db` fallback, with a warning at startup that names the keys still read there. Move the
   connection settings from `slick.db` to `db` when convenient.
3. If you set `pekko-persistence-postgres.database-provider-fqcn` to your own provider, port it to the new
   `DatabaseProvider` interface first: see
   [The database provider SPI](#the-database-provider-spi).
4. If you wrote your own DAO, update its constructor: see [Custom DAOs](#custom-daos).
5. Check the pool size of each database against the plugin's threads, and whether to pin their connections
   (`db.pin-connections`, off by default): see [Connections and threads](#connections-and-threads).

## Breaking changes

### Scala 2.13 is dropped

The plugin is built and published for Scala 3 only (`pekko-persistence-postgres_3`). Applications on Scala 2.13 stay on
0.9.x.

### Dependencies

Removed: `slick`, `slick-hikaricp`, `slick-pg`, `slick-pg_circe-json`. An application that used Slick through the
plugin's dependencies must now depend on it directly.

Added: the PostgreSQL JDBC driver `postgresql` 42.7.15, `HikariCP` 7.1.0, `circe-core` and `circe-parser` 0.14.17 (the
driver and circe were previously pulled in through slick-pg). The plugin runs its SQL with plain JDBC and needs no
other library to do it.

### Configuration

The connection settings of a plugin move from `<plugin>.slick.db` to `<plugin>.db`. Those of a shared database stay
where they were, in `pekko-persistence-postgres.shared-databases.<name>.db` (its `profile` key is ignored):

```hocon
# 0.9.x
postgres-journal.slick {
  profile = "org.apache.pekko.persistence.postgres.db.ExtendedPostgresProfile$"
  db {
    url = "jdbc:postgresql://localhost:5432/app"
    user = "app"
    password = "secret"
    numThreads = 10
    maxConnections = 10
    minConnections = 10
  }
}

# 0.10
postgres-journal.db {
  url = "jdbc:postgresql://localhost:5432/app"
  user = "app"
  password = "secret"
  maxConnections = 10
  minConnections = 10
}
```

Configuration fallback: a key missing from `db` is read from the legacy `slick.db` block, and `jndiName`/`jndiDbName`
also from the legacy `slick` block, so 0.9.x configurations keep working. Within the fallback:

- `slick.profile` is ignored, and so are `numThreads`, `connectionPool`, `keepAliveConnection` and `autoCommit`, which
  configured Slick's executor and pool. The pool is always HikariCP, or the `DataSource` named by `jndiName`
  (`connectionPool = disabled` is no longer supported). As in 0.9.x, whose reference configuration set
  `maxConnections` and `minConnections` to 20 in each plugin's `slick.db`, the pool of a plugin has 20 connections
  unless `maxConnections` (or `maximumPoolSize`) says otherwise, whatever `numThreads`. In a shared database other
  than the one named `slick`, `numThreads` is still the pool size (and minimum idle) when those are not set, as Slick
  made it.
- `queueSize` (10000 by default) now bounds the reads waiting for a reader thread: a read is rejected at once beyond
  it, as an action was by Slick's queue.
- `isolation = READ_COMMITTED` is still accepted (passed to HikariCP as `TRANSACTION_READ_COMMITTED`), as well as the
  HikariCP names `jdbcUrl`, `username`, `maximumPoolSize`, `minimumIdle` and `transactionIsolation`. As with Slick,
  both isolation names take the level with or without the `TRANSACTION_` prefix. Within one block the HikariCP name
  wins, as with Slick; the `db` block wins over the legacy `slick.db` block whatever the names used.
- The other HikariCP settings Slick passed on still are: `exceptionOverrideClassName` (the AWS JDBC wrapper's
  failover setting), `isolateInternalQueries`, `allowPoolSuspension`, `keepAliveTime`, and the rest listed in
  `reference.conf`.
- `jndiDbName` must now name a `javax.sql.DataSource` (Slick looked up a Slick `Database` there).
- A plugin whose configuration still has a `slick` block logs one warning when its database is created: the keys it
  still reads from that block, the keys there that nothing reads any more (set in `db` too, or ignored as above), and
  the file and line of the block. Only key names are logged, never values. A later version will stop reading
  `slick.db`: move the keys the warning names to `db` before then. Shared databases are read from their `db` block, as
  in 0.9.x, and log nothing.
- A plugin block copied from another by substitution (`dump-read-journal = ${postgres-read-journal}`) inherits its
  `db` block too, and `db` wins over the copy's own `slick.db` key by key: move a block and every block copied from it
  to `db` in the same change, or the copies' `slick.db` overrides (a read-only endpoint, a statement timeout) stop
  applying, with only the legacy warning to say so.
- JNDI: the plugins that name the same data source now share one database (its threads, closed when the actor system
  terminates). Unless that data source is a HikariCP pool, set `maxConnections` to the number of connections the
  plugin may take from it: the plugin's threads then pin them; without it, they borrow a connection for each
  operation, as in 0.9.x.
- A configuration that names the 0.9.x default provider,
  `database-provider-fqcn = "org.apache.pekko.persistence.postgres.db.DefaultSlickDatabaseProvider"`, gets the new
  `DefaultDatabaseProvider`.

`reference.conf` no longer contains the `slick` blocks of the three plugins, nor the `shared-databases.slick` example:
the defaults now live in the code, with the same values as the 0.9.x reference configuration (`maxConnections` and
`minConnections` 20, `connectionTimeout` 180 s, `validationTimeout` 5 s, `idleTimeout` 10 min, `maxLifetime` 30 min,
`leakDetectionThreshold` 0). Keeping them out of `reference.conf` is what lets a `slick.db` block of a 0.9.x
configuration still apply. A configuration that referred to those reference entries by substitution (for example
`slick = ${postgres-journal.slick}`) must define them itself.

Shared databases: every block under `pekko-persistence-postgres.shared-databases` is now a database (created when a
plugin first uses it); 0.9.x only created those with a `profile` key. A shared database without a URL, configured with
`dataSourceClass` and `properties`, now works. A shared database other than the one named `slick` gets the same
defaults as a plugin's (`connectionTimeout` 180 s, `queueSize` 10000), where Slick gave it its own (30 s and 1000): set
them in its `db` block to keep the 0.9.x values.

`postgres-journal.parallelism` is unused: writes run on the writer lanes, whose number is `db.writer-lanes`.
`postgres-journal.bufferSize` now bounds the writes queued on one writer lane.

New keys, all optional (see `reference.conf` and the configuration documentation):

| Key | Default | Meaning |
|---|---|---|
| `db.pin-connections` | off | the lanes and readers borrow a connection for each operation, as 0.9.x did; on: they keep their connections |
| `db.writer-lanes` | a quarter of the pool, between 2 and 4 (1 for a pool under 4 connections), at most the pool minus 1 | writer lanes of the journal |
| `db.reader-threads` | 8; with pinned connections, at most what the writer lanes leave of the pool | most reader threads, started on demand |
| `db.connection-keepalive-interval` | 10 s | validity check of an idle pinned connection |
| `db.max-pinned-connection-lifetime` | 5 min, at most half of `maxLifetime` | a pinned connection is replaced after that long |
| `db.writer-network-timeout` | 0 (off) | a writer lane gives up on a statement whose answer has not arrived after that long |

### Connections and threads

Slick ran every statement on its own executor (`numThreads` threads), borrowing a connection from the pool for each
action. The plugin now owns its threads, which borrow a connection for each batch or read, or, with
`db.pin-connections = on`, each keep one connection of the pool while the connection is healthy:

- **Writer lanes** (`db.writer-lanes`): each persistence id writes on one lane, chosen by the hash of the persistence
  id, so the writes of a persistence id are inserted in order. (Pekko keeps one write in flight per persistent actor,
  so this only changes anything when two live actors share a persistence id, which 0.9.x could write in parallel.) A
  lane inserts every write queued on it in one multi-row INSERT in auto-commit mode: one round trip, no transaction. A
  failed INSERT fails every write of its batch (it is never retried, its outcome being unknown); the lane replaces its
  connection only after a connection failure, not after a statement that failed on its own (a unique violation, or a
  statement timeout or cancel, SQLSTATE 57014).
- **Reader threads** (`db.reader-threads`): replays, highest sequence numbers, snapshots, tag lookups, deletes and the
  read journal's queries. Started on demand. Replayed events and read journal rows are deserialized on the reader
  thread that read them, and a replay's event adapters run there too (0.9.x deserialized on the stream's dispatcher).
- With `db.pin-connections = on`, a pinned connection skips the pool's validity check on borrow (one round trip once a
  connection sat idle more than 500 ms). An idle thread checks its connection every `connection-keepalive-interval`,
  off the critical path, and a connection pinned for longer than `max-pinned-connection-lifetime` goes back to the pool
  right after its last use, so that rotated credentials (IAM tokens) and failovers are picked up. The pool then never
  shrinks back to its minimum idle connections: by default the threads borrow and give back, as 0.9.x did.

What to check:

- Size `maxConnections` for your load as before. By default the lanes are a quarter of the pool (2 to 4) and the
  readers up to 8, and they borrow connections as they need them. Nothing else borrows from the plugin's pool. When
  lanes plus readers can exceed the pool (1 lane and 8 readers on a pool of 2, say), a warning is logged once they
  start: beyond the pool they wait for a connection up to `connectionTimeout`, a writer lane's batch included, so set
  `writer-lanes` and `reader-threads` to fit a small pool.
- Services where the latency of a persist after an idle period matters more than the connections held:
  `db.pin-connections = on` makes the lanes and readers keep their connections. Back to back and with persists 200 ms
  apart the latency is the same; after 700 ms idle, a pinned persist skips HikariCP's validity check on borrow, one
  round trip (see [Connections and threads](docs/deadlocks.md)). Lanes plus readers then pin at most the whole pool
  (configured `writer-lanes` and `reader-threads` are lowered to fit), a pool of one connection cannot hold a lane and
  a reader (they borrow per operation then, with a warning), and a pool shared with the application keeps the
  connections they pinned, even while idle.
- A writer lane waits for the outcome of its INSERT, as 0.9.x did, unless `db.writer-network-timeout` is set: then it
  gives up after that long and replaces its connection, but the INSERT can still commit on the server afterwards,
  after its writes were reported failed (and the persistent actor may recover without them, then fail its next write on
  a duplicate sequence number). Rely on TCP keepalive and the driver's failure detection to find dead sockets; if you
  set the timeout, keep it above the journal's `circuit-breaker.call-timeout`.
- Many persistent actors writing at once with `persistAsync` on a small pool: the default of 2 lanes runs fewer INSERTs
  in parallel than the `parallelism` of 0.9.x. In the journal perf specs (100 actors, a pool of 5, local database) 2
  lanes took 20 to 35% longer than 0.9.x on that burst, while 3 or 4 lanes matched or beat it; raise `writer-lanes` if
  your service has such bursts (each lane takes a connection from the readers).
- With pinned connections, HikariCP counts a pinned connection as in use: keep `leakDetectionThreshold` at 0, or above
  `max-pinned-connection-lifetime`, or HikariCP reports every pinned connection as a leak; and keep `maxLifetime` above
  twice `max-pinned-connection-lifetime` (the pinned lifetime is capped at half of it otherwise).
- Snapshots are deserialized on the reader thread that loaded them: a serializer relying on the thread context class
  loader sees that of the thread that started the reader.

### Behaviour changes

- Partitioned layout (`PartitionedJournalDao`): a write is one round trip (`nextval` inside the INSERT, with
  `RETURNING`), where 0.9.x took three. Partitions, each with its unique index, are created ahead of need after a write
  instead of on demand: once the writes come within half a partition of the end of the known partitions (at least two
  batches of every lane), so empty partitions exist much earlier than with 0.9.x; check anything that lists or counts
  the journal's partitions. Each partition DDL statement is sent on its own, in its own transaction, as with 0.9.x
  (sent as one text they would run in one transaction, holding a partition's lock while waiting for the journal's,
  which deadlocks with INSERTs). The first write of each process reads `pg_sequence_last_value` (PostgreSQL 10 or
  later) to know where the partitions end: it needs USAGE or SELECT on the sequence, where `nextval` accepts USAGE or
  UPDATE, so a journal role granted only UPDATE on it needs USAGE. An INSERT failing with SQLSTATE 23514 (no partition
  for the row) creates the partitions from it and is retried once; that case, which only happens when other journals
  pushed the sequence past the partitions created ahead, leaves a gap in `ordering`.
- Nested partitions layout: missing partitions are created on the writer lane's own connection, all in one round trip.
  The persistence id, which the DDL takes as a partition bound and cannot take as a parameter, is written as an
  escaped literal: 0.9.x wrote it as is, so a quote in a persistence id broke the DDL or ran SQL of its choosing. A
  persistence id whose partitions cannot be created fails alone; the other persistence ids of the batch are written
  (0.9.x failed the whole batch). After a statement timeout on partition DDL (DDL waiting on a lock of the journal),
  the other persistence ids of the batch that need partitions fail with it, without waiting again, and those whose
  partitions exist are written.
- Partitioned and nested partitions layouts: the partition DDL writes its identifiers unquoted, as 0.9.x did, but each
  one must now be a plain ASCII identifier, `[A-Za-z_][A-Za-z0-9_$]*` (0.9.x wrote them unchecked, so a name from the
  configuration could change the statement). The names checked are the journal's `schemaName` and `tableName`, the
  `sequenceNumber` column, the `persistenceId` column for the partitioned layout, and `partitions.prefix`. A name
  that fails the check fails the creation of the journal DAO, except the partition prefix, which is checked when the
  first partition is created (the first write of the partitioned layout, the first write of each persistence id for
  the nested one) and fails that write. The plain layout does not write DDL and quotes every identifier.
- Tags: a tag used for the first time is resolved with one `INSERT ... ON CONFLICT` statement (PostgreSQL 9.5 or
  later).
- Read journal: a read journal plugin opens one database and runs one journal sequence actor. Pekko asks for the Scala
  and Java APIs of a read journal together, and 0.9.x built a second read journal for the Java one, with a database
  of its own (a second pool with the same name) and a second journal sequence actor polling the journal. A provider
  that refuses two pools of one name, or counts the connections of each, now sees one.
- Journal metadata (`use-journal-metadata`): the highest sequence number of the flat layouts takes one statement
  where 0.9.x ran two lookups. The partitioned layout reads it from the journal metadata row alone, and from the
  journal only for a persistence id without a row, as 0.9.x did: one statement that does both would lock every
  partition of the journal (see below). The read journal's `currentLastSequenceNumberByPersistenceId` reads it the
  same way as the journal of its layout.
- Replays of the partitioned layout with journal metadata bound `ordering` from below with the persistence id's
  `min_ordering`, as a parameter, as 0.9.x did with the `min_ordering` it looked up first. It comes from the
  persistence id's journal metadata row, which the highest sequence number read of the recovery looked up just before
  (or, when the replay does not find it, a lookup in its first batch): a replay no longer looks it up separately.
  Postgres plans the statement with the bound and leaves the partitions below it out of the plan, so that it opens and
  locks only those it reads. A bound that the statement computes itself, in a subquery, only lets Postgres skip
  partitions as it runs the statement, after it opened and locked every partition and index; past 16 locks a backend
  takes them in the shared lock table, where concurrent replays and reads wait on each other
  (`LWLock:LockManager`). The replay statement and the journal metadata lookup are sent unnamed (pgjdbc's
  `prepareThreshold` 0 for them alone), so that Postgres plans each execution with its values rather than switching to
  a generic plan, which holds every partition; a `plan_cache_mode = force_generic_plan` would still force one.
- The read journal's events by persistence id (`eventsByPersistenceId`, `currentEventsByPersistenceId`, with the
  `PartitionedReadJournalDao` and `use-journal-metadata`) still look `min_ordering` up once per query and pass it as a
  parameter, and their statement bounded by it is now sent unnamed too: 0.9.x left the driver to prepare it on the
  server after 5 executions on a connection, and Postgres could then plan it generically and lock every partition.
- Snapshots: loads and deletes honour the lower bounds of the selection criteria (`minSequenceNr`, `minTimestamp`).
  0.9.x ignored them: a delete with a lower bound also deleted the snapshots below it, and a load could return one
  below it. Criteria without a lower bound behave and run as before: recovery (`SnapshotSelectionCriteria.Latest`)
  and a classic `deleteSnapshots(SnapshotSelectionCriteria(maxSequenceNr = ...))`. Pekko Typed's snapshot retention
  does send a lower bound: `RetentionCriteria.snapshotEvery(n, keepN)` deletes the snapshots from
  `upper - keepN * n`, so once an entity is past that window each retention delete runs the new four-bound statement
  (a new pganalyze series), and deletes only the window. A snapshot left below it (an earlier delete that failed, a
  retention setting changed since) is no longer swept by a later delete, as it was with 0.9.x: delete it with
  criteria that have no lower bound. This includes an entity that combines `snapshotWhen` with
  `withRetention(RetentionCriteria.snapshotEvery(n, keepN))`, counting on the retention to delete the `snapshotWhen`
  snapshots too: a window whose delete did not run (the entity passivated or crashed between the snapshot and its
  delete, or the delete failed) keeps its snapshots for good. Watch the snapshot table's size, or delete periodically
  with criteria without a lower bound.

### Statements in pganalyze and pg_stat_statements

pganalyze groups statements by their fingerprint (the parse tree, constants and parameters left out). Most of the
plugin's statements keep the fingerprint they had with Slick, with or without a `schemaName`, so their pganalyze series
continue across the upgrade. Where Slick qualified the columns of a `WHERE` clause (the journal's in-place update and
logical delete, the snapshot deletes), the plugin qualifies them the same way, with the schema when one is configured:

- the journal INSERT of the plain and nested partitions layouts (one row or several: a multi-row INSERT has the
  fingerprint of the single-row one), the highest sequence number without journal metadata, the journal's in-place
  update and logical delete;
- the read journal's queries: persistence ids, events by persistence id (with and without the `ordering` bound),
  events by tag, the next orderings and the highest ordering, the journal metadata's orderings;
- the snapshot upsert, selects and deletes, and the tag id lookup.

`pg_stat_statements` identifies a statement by its `queryid`, which, unlike the fingerprint, tells a value written in
the text from a parameter. Slick wrote the values of the journal's logical delete and in-place update, and of the tag
id lookup, into the text, and the plugin passes them as parameters: those three keep their pganalyze series but get a
new `queryid`. Anything keyed on `queryid` (an exporter, a dashboard) starts new series for them.

Some change by design, to save round trips, and start new series:

- a replay reads 3 columns instead of 7 (with or without the `min_ordering` bound of the partitioned layout), and the
  highest sequence number of the flat layouts with journal metadata is one `coalesce` statement;
- with journal metadata, the partitioned layout's highest sequence number reads the journal metadata row (a series of
  its own, with the replays that look it up), then `max(sequence_number)` only without a row;
- the partitioned layout's INSERT takes `nextval` itself and returns the orderings; its first write reads
  `pg_sequence_last_value`;
- the hard delete is one text of two statements, and a new tag is resolved with one find-or-insert statement;
- a snapshot load or delete whose criteria have a lower bound runs a statement with all four bounds (0.9.x ran the
  statement of the upper bounds).

Series that stop: `nextval ... generate_series` (the partitioned layout's orderings), the separate journal metadata
lookup, the select of the highest event marked deleted, the tag `insert ... returning`, and the `BEGIN`/`COMMIT`
around writes. The journal's events-by-persistence-id statement keeps its fingerprint but no longer runs for
recoveries, which use the 3-column replay.

The multi-row INSERT's text depends on its number of rows: `pg_stat_statements` keeps one entry per row count (check
`pg_stat_statements.max` on a busy journal database), which pganalyze still groups, and its calls count batches rather
than rows, so per-call figures are not comparable with 0.9.x. Annotate the upgrade in pganalyze.

## The database provider SPI

The provider is now `DataSource`-based. Removed: `SlickDatabaseProvider`, `DefaultSlickDatabaseProvider`,
`SlickExtension`, `SlickDatabase`, `EagerSlickDatabase`, `LazySlickDatabase`, `ExtendedPostgresProfile`,
`config.SlickConfiguration`, and the DBIO helpers of `DbErrors`. Added, in `org.apache.pekko.persistence.postgres.db`:

```scala
trait DatabaseProvider {
  /** The database of the plugin configured by `config` (`postgres-journal`, ... or a custom plugin id). */
  def database(config: Config): PostgresDatabase
}

object PostgresDatabase {
  def apply(dataSource: DataSource, config: Config, allowShutdown: Boolean, onClose: () => Unit): PostgresDatabase
  def fromSettings(settings: DatabaseSettings, allowShutdown: Boolean): PostgresDatabase
}

DatabaseExtension(system).database(pluginConfig): PostgresDatabase
```

A provider is still created by reflection from `pekko-persistence-postgres.database-provider-fqcn`, with a constructor
taking the `ActorSystem`, and must be thread safe. It builds a `DataSource` (typically a HikariCP pool) and wraps it:

- `config` is the plugin's configuration: `PostgresDatabase` reads the settings of the plugin's threads from its `db`
  block (`writer-lanes`, `reader-threads`, `connection-keepalive-interval`, `max-pinned-connection-lifetime`), whatever
  else the provider reads there.
- `allowShutdown = true`: the plugin closes the database when it stops, which stops its threads and then calls
  `onClose` (close the pool there). For a pool shared by several plugins, return the same instance with
  `allowShutdown = false` and close it when the actor system terminates.

```scala
class MyDatabaseProvider(system: ActorSystem) extends DatabaseProvider {
  override def database(config: Config): PostgresDatabase = {
    val dataSource: HikariDataSource = makePool(config.getConfig("db"))
    PostgresDatabase(dataSource, config, allowShutdown = true, () => dataSource.close())
  }
}
```

### Porting a provider written for 0.9.x

A provider that implements the removed `SlickDatabaseProvider` fails when its first plugin starts, with an error saying
the provider must implement `DatabaseProvider`. To port one:

- Implement `org.apache.pekko.persistence.postgres.db.DatabaseProvider`, with an `(ActorSystem)` constructor.
- Build the pool as before, from the plugin's connection block. Reading it from `db` with a fallback to `slick.db` lets
  configurations move to `db` at their own pace; a key the provider reads next to `slick.db` (a pool name, say) can be
  read from both places the same way.
- Do not read a `slick` key unconditionally (`slick.db.queueSize`, say): the plugin's `reference.conf` no longer has a
  `slick` block, so such a read fails at startup.
- Return `PostgresDatabase(dataSource, config, allowShutdown = true, () => dataSource.close())`, without a Slick
  `Database` or `AsyncExecutor`: the pool's maximum size alone sizes the plugin's threads, and a Slick `numThreads`
  setting is irrelevant to the plugin (`queueSize`, when the plugin's block sets it, bounds the reads waiting for a
  reader thread).
- With `db.pin-connections = on`, check the pool's `leakDetectionThreshold` (0 or above the pinned lifetime, 5 minutes
  by default) and `maxLifetime` (above twice the pinned lifetime).
- Behind a JDBC wrapper (the AWS Advanced JDBC Wrapper, say), the plugin unwraps the wrapper's JDBC objects on hot paths
  (`org.postgresql.jdbc.PgResultSet` to read rows, `org.postgresql.PGStatement` to set INSERT parameters), with a
  fallback to the proxies when unwrapping fails. This relies on the wrapper neither caching nor rebinding statement
  parameters, which holds as the journal never retries a write.

```scala
class PortedDatabaseProvider(system: ActorSystem) extends DatabaseProvider {
  override def database(config: Config): PostgresDatabase = {
    // The connection block from db once a configuration moved there, from slick.db until then
    val dbConfig = if (config.hasPath("db")) config.getConfig("db") else config.getConfig("slick.db")
    val dataSource: HikariDataSource = makePool(dbConfig)
    PostgresDatabase(dataSource, config, allowShutdown = true, () => dataSource.close())
  }
}
```

## Custom DAOs

DAOs are still created by reflection, but receive the plugin's `PostgresDatabase` instead of a Slick `Database`:

| DAO | 0.9.x constructor | 0.10 constructor |
|---|---|---|
| journal (`postgres-journal.dao`) | `(Database, JournalConfig, Serialization, ExecutionContext, Materializer)` | `(PostgresDatabase, JournalConfig, Serialization, ExecutionContext, Materializer)` |
| snapshot (`postgres-snapshot-store.dao`) | `(Database, SnapshotConfig, Serialization, ExecutionContext, Materializer)` | `(PostgresDatabase, SnapshotConfig, Serialization, ExecutionContext, Materializer)` |
| read journal (`postgres-read-journal.dao`) | `(Database, ReadJournalConfig, Serialization, TagIdResolver, ExecutionContext, Materializer)` | `(PostgresDatabase, ReadJournalConfig, Serialization, TagIdResolver, ExecutionContext, Materializer)` |

`database.readers.run { connection => ... }` runs JDBC work on a reader thread and returns a `Future` completed on that
thread; `db.Jdbc` runs a statement synchronously on a connection (its SQL text, a function setting its parameters, one
reading each row), and `db.RowCodecs` sets and reads the plugin's row types. The SQL text is a `db.Sql`, which a plain
`String` is not: build it with the `sql` interpolator (`import Sql.{++, sql}`), whose arguments must be `Sql` too
(`Sql.identifier` for names, `Sql.literal` for the rare value that cannot be a parameter), or `Sql.unsafe` for text
written in full in the DAO's code. The journal's writes go through
`database.writerLanes` (`LaneJob`, `BatchWriter`): see `FlatJournalDao` and `JournalWriteJob`.

API changes for code extending the plugin's DAOs:

- Journal: removed `PostgresAsyncWriteJournal.db`/`slickDb` (now `database`), `BaseByteArrayJournalDao.db`/`queries`/
  `metadataQueries` (it now needs `database: PostgresDatabase`), `FlatJournalDao.db`/`queries`,
  `PartitionedJournalDao.attachOrderingValues`/`attachJournalPartition`,
  `NestedPartitionsJournalDao.attachJournalPartition`, and the classes `JournalQueries`, `JournalMetadataQueries`,
  `JournalTables` (`BaseJournalTable`, `JournalTable`, `FlatJournalTable`, `PartitionedJournalTable`,
  `NestedPartitionsJournalTable`, `JournalMetadataTable`) and `SlickQueuedWrites`.
- `BaseByteArrayJournalDao.writeJournalRows` changed from a concrete, queue-backed
  `writeJournalRows(xs: Seq[JournalRow]): Future[Unit]` to an abstract
  `writeJournalRows(rows: Seq[JournalRow], result: Seq[Try[Unit]]): Future[Seq[Try[Unit]]]`, completing with `result`
  once the rows are written: a DAO extending `BaseByteArrayJournalDao` directly must implement it (extending
  `FlatJournalDao`, which writes on the lanes, is the simpler port), and one that overrode the old signature must move
  to the new one.
- `FlatJournalDao.tagDao` is now typed `TagDao` (it was `SimpleTagDao`).
- Added: `db.Sql`, the type of every statement's text, and `db.Jdbc`, which runs one. The `*Queries` and
  `JournalStatements` classes hold `Sql` values (an `Sql` is a `String` for its readers).
- Added, with default implementations: `TagIdResolver.cachedIdsFor` and
  `PersistentReprSerializer.serializeSynchronously` (the synchronous write path when every tag id is cached), and
  `LaneJob.hasSucceeded` (false by default: a custom job that overrides it keeps a batch whose writer throws after
  every job succeeded out of the lane's failed batches).
- Added: `JournalDaoWithReplay` (`replayMessages`),
  `BaseByteArrayJournalDao.statements` (`JournalStatements`) and the protected `minOrderingFromMetadata` and
  `deserializeReplayed`, `ByteArrayJournalSerializer.deserializeReplayed`, `Metadata.fromText`. The classes the
  plugin's own DAOs write with (`JournalRowsInsert`, `JournalWriteJob`, `JournalRowsWriter`) are internal to the
  `journal.dao` package: a custom DAO writes through the public `database.writerLanes` with its own `LaneJob` and
  `BatchWriter`, or extends `FlatJournalDao`.
- The plugin now calls new entry points where it called the 0.9.x ones, so a subclass of the plugin's DAOs that
  overrides an old one (to decrypt or filter events, say) compiles but is no longer called on that path: override the
  new one instead. Recoveries call `replayMessages`, which reads events through `deserializeReplayed` (no longer
  `messages` and `serializer.deserialize`); the read journal calls `eventsByTagBatch` (no longer `eventsByTag`), the
  journal sequence actor `journalSequenceBatch` (no longer `journalSequence`), and `messagesWithBatch` reads its pages
  itself (no longer through `messages`); the snapshot store calls `snapshotForCriteria` and `deleteByCriteria` for
  criteria with a lower bound (no longer the max-bound methods).
- Snapshot: `PostgresSnapshotStore.slickDb`/`db` replaced by `database`. `SnapshotTables` is removed; `SnapshotRow` is
  now `snapshot.dao.SnapshotRow`, and `SnapshotQueries` holds the SQL texts of its statements. `SnapshotDao` gains
  `snapshotForCriteria` and `deleteByCriteria`, which the store calls for criteria with a lower bound. Their defaults
  ignore the lower bounds, as 0.9.x did: a custom DAO overrides them to honour them.
- Read journal: `PostgresReadJournal.database` is new. Both read journals (scaladsl and javadsl) implement Pekko's
  `CurrentLastSequenceNumberByPersistenceIdQuery`, served by the new `ReadJournalDao.lastSequenceNumber` (a custom read
  journal DAO that does not implement it fails that query). `ReadJournalQueries` and `ReadJournalMetadataQueries` take the
  table configurations instead of Slick tables and hold SQL texts. `ReadJournalDao` gains `eventsByTagBatch` and
  `journalSequenceBatch`, with default implementations. `BaseByteArrayReadJournalDao` no longer extends
  `BaseJournalDaoWithReadMessages`: it has its own `messagesWithBatch` and declares `ec` and `mat` itself. The
  protected `readsJournalMetadataApart` (false by default, `use-journal-metadata` in `PartitionedReadJournalDao`)
  makes `lastSequenceNumber` read the journal metadata row with a statement of its own before the journal.
- Tags: `SimpleTagDao(database: PostgresDatabase, tagsTableCfg: TagsTableConfiguration)`, without an implicit
  `ExecutionContext`. `TagDao` gains `findOrInsert`, with a default (`find`, then `insert`). `TagTables` (with
  `EventTagTable`) is removed; `EventTagQueries` lost `add`, `selectAll`, `selectByName` and `selectById` and holds
  SQL texts instead (`selectIdByName`, `insert`, `findOrInsert`).
- Database layer: removed `SlickDriver`, `SlickExtensionImpl` (and `SlickExtension`), with the classes listed in
  [The database provider SPI](#the-database-provider-spi).
