---
layout: page
title: Configuration
permalink: /configuration
nav_order: 10
has_toc: true
---

# Configuration
{: .no_toc }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Enabling Pekko Persistence Postgres plugin

Configure `pekko-persistence`:

- instruct pekko persistence to use the `postgres-journal` plugin,
- instruct pekko persistence to use the `postgres-snapshot-store` plugin,

and give each plugin its database connection in its `db` block:

```hocon
pekko.persistence {
  journal.plugin = "postgres-journal"
  snapshot-store.plugin = "postgres-snapshot-store"
}

my-database {
  url = "jdbc:postgresql://localhost:5432/app"
  user = "app"
  password = "secret"
  maxConnections = 10
  minConnections = 10
}

postgres-journal.db = ${my-database}
postgres-snapshot-store.db = ${my-database}
postgres-read-journal.db = ${my-database}
```

## Database Schema

Depending on the journal variant, choose the appropriate schema:

- [Plain (flat) Journal]({{ site.repo }}/core/src/test/resources/schema/postgres/plain-schema.sql)
- [Journal with Nested Partitions]({{ site.repo }}/core/src/test/resources/schema/postgres/nested-partitions-schema.sql)
- [Journal with Ordering Partitions]({{ site.repo }}/core/src/test/resources/schema/postgres/partitioned-schema.sql)

## Reference Configuration

pekko-persistence-postgres provides the defaults as part of the [reference.conf]({{ site.repo }}/core/src/main/resources/reference.conf). This file documents all the values which can be configured.

There are several possible ways to configure loading your database connections. Options will be explained below.

## Database connection settings

The `db` block of a plugin (`postgres-journal.db`, `postgres-snapshot-store.db`, `postgres-read-journal.db`) or of a
shared database (`pekko-persistence-postgres.shared-databases.<name>.db`) configures a [HikariCP](https://github.com/brettwooldridge/HikariCP)
pool, and the threads the plugin runs on it. Every key is optional; the defaults live in the code rather than in
`reference.conf` (see [the legacy `slick.db` block](#legacy-slickdb-configuration) for why).

| Key | Default | Meaning |
|---|---|---|
| `url` (or `jdbcUrl`) | | JDBC URL of the database |
| `user` (or `username`), `password` | | credentials |
| `jndiName` | | JNDI name of a `javax.sql.DataSource`, used instead of a pool (see below) |
| `maxConnections` (or `maximumPoolSize`) | 20 | maximum size of the pool; for a JNDI data source, the connections the plugin may take from it |
| `minConnections` (or `minimumIdle`) | 20 | idle connections kept in the pool |
| `connectionTimeout` | 180 s | how long a borrow waits for a connection |
| `validationTimeout` | 5 s | how long a validity check may take |
| `idleTimeout` | 10 min | |
| `maxLifetime` | 30 min | keep it above twice `max-pinned-connection-lifetime` |
| `leakDetectionThreshold` | 0 (disabled) | keep it 0, or above `max-pinned-connection-lifetime`: a pinned connection counts as in use |
| `initializationFailTimeout` | -1 | |
| `poolName` | HikariCP's | also names the plugin's threads (unset: after the HikariCP pool a provider supplies) |
| `properties { }` | | driver (or data source) properties |
| `driver`, `dataSourceClass`, `keepaliveTime`, `connectionTestQuery`, `connectionInitSql`, `catalog`, `schema`, `transactionIsolation`, `readOnly`, `registerMbeans`, `exceptionOverrideClassName`, `isolateInternalQueries`, `allowPoolSuspension` | | passed to HikariCP when set |
| `pin-connections` | off | the lanes and readers borrow a connection for each operation (a lane: for each batch); on: they keep their connections |
| `writer-lanes` | a quarter of the pool, between 2 and 4 (1 for a pool under 4 connections) | writer lanes of the journal (at most the pool minus one) |
| `reader-threads` | 8; with pinned connections, at most what the writer lanes leave of the pool | most reader threads (started on demand); borrowing threads beyond the pool wait for a connection, with a warning when configured counts lead to that |
| `queueSize` | 10000 | most reads waiting for a reader thread: a read is rejected at once beyond that |
| `connection-keepalive-interval` | 10 s | an idle pinned connection is checked this often, off the critical path |
| `max-pinned-connection-lifetime` | 5 min (at most half of `maxLifetime`) | a pinned connection is replaced after that long, right after its last use |
| `writer-network-timeout` | 0 (off) | a writer lane gives up on a statement whose answer has not arrived after that long; an INSERT given up on can still commit afterwards |

The keys from `pin-connections` on are read from the `db` block whatever the
[database provider](#customized-loading-of-the-db-connection). Within one block the HikariCP name of a key wins over
its legacy name, and a plugin's `db` block wins over its legacy `slick.db` block whatever the names used in each.
How the plugin uses the lanes, readers and pinned connections is described in [Connections and threads](deadlocks).

### One database connection pool per journal type

There is the possibility to create a separate database connection pool per journal-type (one pool for the write-journal,
one pool for the snapshot-journal, and one pool for the read-journal). This is the default and [the example
configuration]({{ site.repo }}/core/src/test/resources/plain-application.conf) shows how this is configured.

### Sharing the database connection pool between the journals

In order to create only one connection pool which is shared between all journals [this configuration]({{ site.repo }}/core/src/test/resources/plain-shared-db-application.conf) can be used:

```hocon
pekko-persistence-postgres.shared-databases {
  my-database {
    db {
      url = "jdbc:postgresql://localhost:5432/app"
      user = "app"
      password = "secret"
      maxConnections = 20
    }
  }
}

postgres-journal.use-shared-db = "my-database"
postgres-snapshot-store.use-shared-db = "my-database"
postgres-read-journal.use-shared-db = "my-database"
```

The plugins then share one pool, and its writer lanes and reader threads. A shared database is created when a plugin
first uses it, and closed when the actor system terminates.

### Legacy `slick.db` configuration

Versions up to 0.9.x ran on Slick and read their connection settings from `postgres-journal.slick.db` (and
likewise for the other plugins). As a configuration fallback, a key missing from a plugin's `db` block is still read
from its legacy `slick.db` block, so those configurations keep working unchanged; `slick.profile`, and the keys that
only configured Slick (`numThreads`, `connectionPool`, `keepAliveConnection`, `autoCommit`), are ignored. `queueSize`
now bounds the reads waiting for a reader thread. A plugin whose configuration still relies on its `slick` block logs
one warning per database, naming the keys it reads there (and those it no longer reads, which can go), with where the
block is defined; move those keys to `db` before a later version stops reading `slick.db`. This is why `reference.conf`
documents the `db` keys without setting them: a value there would win over a key of a legacy `slick.db` block.
See [MIGRATION.md]({{ site.repo }}/MIGRATION.md) for the details.

### Customized loading of the db connection

It is also possible to supply the plugins' databases yourself, for instance to build the pool another way. Implement
[DatabaseProvider]({{ site.repo }}/core/src/main/scala/org/apache/pekko/persistence/postgres/db/DatabaseProvider.scala),
whose one method gives the database of a plugin: a `javax.sql.DataSource` wrapped in a `PostgresDatabase`. The class is
instantiated by reflection, through a constructor taking the `ActorSystem`, and must be thread safe.

```scala
class MyDatabaseProvider(system: ActorSystem) extends DatabaseProvider {
  override def database(config: Config): PostgresDatabase = {
    val dataSource: HikariDataSource = makePool(config.getConfig("db"))
    // allowShutdown = true: the plugin closes the database (its threads, then onClose) when it stops
    PostgresDatabase(dataSource, config, allowShutdown = true, onClose = () => dataSource.close())
  }
}
```

A provider may return the same instance to several plugins, to share one pool; it then passes `allowShutdown = false`
and closes the database itself, typically when the actor system terminates. It must not wrap one pool in several
`PostgresDatabase` instances: the threads of each pin connections of the pool, which cannot hold them all (or set
`writer-lanes` and `reader-threads` of each so that together they fit). Configure its fully qualified class name:

```hocon
pekko-persistence-postgres {
  database-provider-fqcn = "com.mypackage.MyDatabaseProvider"
}
```

### DataSource lookup by JNDI name

The plugin can use a [DataSource](https://docs.oracle.com/en/java/javase/17/docs/api/java.sql/javax/sql/DataSource.html)
bound in JNDI instead of creating a pool. The container owns that data source: the plugin does not close it.

```hocon
postgres-journal {
  db {
    jndiName = "java:jboss/datasources/PostgresDS"
    # the number of connections the plugin may take from the container's pool
    maxConnections = 10
  }
}
```

The plugins that name the same JNDI data source share one database (its threads, closed when the actor system
terminates), whose settings are those of the first plugin started. Unless the data source is a HikariCP pool, the
plugin cannot read its size: set `maxConnections` to the number of connections the plugin may take from it, for its
threads to keep (pin) their connections. Without it, they borrow a connection for each operation and give it back, as
0.9.x did, which costs the pool's validity check on borrow.

For a shared database:

```hocon
pekko-persistence-postgres {
  shared-databases {
    my-database {
      db.jndiName = "java:/jboss/datasources/bla"
    }
  }
}
```

## Choosing journal schema variants

Currently, the plugin supports two variants of the journal table schema:
*flat journal* - a single table, similar to what the JDBC plugin provides. All events are appended to the table. Schema can be found [here]({{ site.repo }}/core/src/test/resources/schema/postgres/plain-schema.sql).

This is the default schema.

*journal with nested partitions*  by persistenceId and sequenceNumber - this version allows you to shard your events by the persistenceId. Additionally, each of the shards is split by sequenceNumber range to cap the indexes.
You can find the schema [here]({{ site.repo }}/core/src/test/resources/schema/postgres/nested-partitions-schema.sql).

This variant is aimed for services that have a finite and/or small number of unique persistence aggregates, but each of them has a big journal.

*journal partitioned by ordering* (offset) values - this schema fits scenarios with a huge or unbounded number of unique persistence units. Because ordering (offset) is used as a partition key, we can leverage [partition pruning](https://www.postgresql.org/docs/11/ddl-partitioning.html#DDL-PARTITION-PRUNING) while reading from the journal, thus gaining better performance.
You can find the schema [here]({{ site.repo }}/core/src/test/resources/schema/postgres/partitioned-schema.sql).

### Using flat journal

This is the default variant, a [schema without any partitions]({{ site.repo }}/core/src/test/resources/schema/postgres/plain-schema.sql) similar to what's used by Pekko Persistence JDBC.

You do not have to override anything in order to start using it, although if you'd like to set it up explicitly, here's the necessary config:

```hocon
postgres-journal.dao = "org.apache.pekko.persistence.postgres.journal.dao.FlatJournalDao"
```

### Using journal partitioned by persistence id and sequence number

In order to start using journal with nested partitions, you have to create a table with nested partitions (here is [the schema]({{ site.repo }}/core/src/test/resources/schema/postgres/nested-partitions-schema.sql)) and set the Journal DAO FQCN:
```hocon
postgres-journal.dao = "org.apache.pekko.persistence.postgres.journal.dao.NestedPartitionsJournalDao"
```

#### Partition size
The size of the nested partitions (`sequence_number`’s range) can be changed by setting `postgres-journal.tables.journal.partitions.size`. By default partition size is set to `10000000` (10M).

Partitions are automatically created by the plugin in advance. `NestedPartitionsJournalDao` keeps track of created partitions and once sequence_number is out of the range for any known partitions, a new one is created.

#### Partition table names

Partitions follow the `prefix_sanitizedPersistenceId_partitionNumber` naming pattern.
The `prefix` can be configured by changing the `posgres-journal.tables.journal.partitions.prefix` value. By default it’s set to `j`.
`sanitizedPersistenceId` is PersistenceId with all non-word characters replaced by `_`.
`partitionNumber` is the ordinal number of the partition for a given partition id.

Example partition names: `j_myActor_0`, `j_myActor_1`, `j_worker_0` etc.

Keep in mind that the default maximum length for a table name in Postgres is 63 bytes, so you should avoid any non-ascii characters in your `persistenceId`s and keep the `prefix` reasonably short.

> :warning: Once any of the partitioning setting under  `postgres-journal.tables.journal.partitions` branch is settled, you should never change it.  Otherwise you might end up with PostgresExceptions caused by table name or range conflicts.

### Using journal partitioned by ordering (offset)

In order to start using partitioned journal, you have to apply [this schema]({{ site.repo }}/core/src/test/resources/schema/postgres/partitioned-schema.sql) and set the Journal DAO FQCN:
```hocon
postgres-journal.dao = "org.apache.pekko.persistence.postgres.journal.dao.PartitionedJournalDao"
```

#### Partition size
The size of each partition (`ordering`’s range) can be changed by setting `postgres-journal.tables.journal.partitions.size`. By default partition size is set to `10000000` (10M).

Partitions are automatically created by the plugin in advance. `PartitionedJournalDao` keeps track of created partitions and once ordering is out of the range for any known partitions, a new one is created.

#### Partition table names

Partitions follow the `prefix_partitionNumber` naming pattern.
The `prefix` can be configured by changing the `posgres-journal.tables.journal.partitions.prefix` value. By default it’s set to `j`.
`partitionNumber` is the ordinal number of the partition for a given partition id.

Example partition names: `j_0`, `j_1`, `j_2` etc.

> :warning: Once any of the partitioning setting under  `postgres-journal.tables.journal.partitions` branch is settled, you should never change it.  Otherwise you might end up with PostgresExceptions caused by table name or range conflicts.

## Tags caching
Tags are mapped into their unique integer ids and store in a column of type `int[]`.

In order to provide fast access we cache those mappings. You can define how long given mapping entry remains in the cache before it gets wiped out by setting `postgres-journal.tags.cacheTtl` (used by write journal when persisting events) and `postgres-read-journal.tags.cacheTtl` (used by read journal when querying events by tags) config parameters.

Default value is **1 hour**.

## Explicitly shutting down the database connections

The plugin automatically shuts down the HikariCP connection pool when the ActorSystem is terminated.
This is done using [ActorSystem.registerOnTermination](https://pekko.apache.org/api/pekko/current/org/apache/pekko/actor/ActorSystem.html#registerOnTermination(code:Runnable):Unit).
