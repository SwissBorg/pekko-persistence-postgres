---
layout: page
title: Custom DAO Implementation
permalink: /custom-dao
nav_order: 40
---

# Custom DAO Implementation

The plugin supports loading a custom DAO for the journal and snapshot. You should implement a custom Data Access Object (DAO) if you wish to alter the default persistency strategy in
any way, but wish to reuse all the logic that the plugin already has in place, eg. the Pekko Persistence Query API. For example, the default persistency strategy that the plugin
supports serializes journal and snapshot messages using a serializer of your choice and stores them as byte arrays in the database.

By means of configuration in application.conf a DAO can be configured, below the default DAOs are shown:

```hocon
postgres-journal {
  dao = "org.apache.pekko.persistence.postgres.journal.dao.FlatJournalDao"
}

postgres-snapshot-store {
  dao = "org.apache.pekko.persistence.postgres.snapshot.dao.ByteArraySnapshotDao"
}

postgres-read-journal {
  dao = "org.apache.pekko.persistence.postgres.query.dao.FlatReadJournalDao"
}
```

Storing messages as byte arrays in blobs is not the only way to store information in a database. For example, you could store messages with full type information as a normal database rows, each event type having its own table.
For example, implementing a Journal Log table that stores all persistenceId, sequenceNumber and event type discriminator field, and storing the event data in another table with full typing

You only have to implement two interfaces `org.apache.pekko.persistence.postgres.journal.dao.JournalDao` and/or `org.apache.pekko.persistence.postgres.snapshot.dao.SnapshotDao`. 

A `SnapshotDao` gets criteria with a lower bound (`minSequenceNr` or `minTimestamp`) through `snapshotForCriteria` and `deleteByCriteria`. Their defaults ignore the lower bounds and call the methods of the upper bounds: override them to honour all four bounds, as `ByteArraySnapshotDao` does.

For example, take a look at the following two custom DAOs:

```scala
class MyCustomJournalDao(database: PostgresDatabase, journalConfig: JournalConfig, serialization: Serialization)(implicit ec: ExecutionContext, mat: Materializer) extends JournalDao {
    // snip
}

class MyCustomSnapshotDao(database: PostgresDatabase, snapshotConfig: SnapshotConfig, serialization: Serialization)(implicit ec: ExecutionContext, val mat: Materializer) extends SnapshotDao {
    // snip
}
```

As you can see, the custom DAOs get the plugin's _database_ (`org.apache.pekko.persistence.postgres.db.PostgresDatabase`), the journal or snapshot _configuration_, an _org.apache.pekko.serialization.Serialization_, an _ExecutionContext_ and _Materializer_ injected after constructed.
A custom read journal DAO (`postgres-read-journal.dao`, implementing `org.apache.pekko.persistence.postgres.query.dao.ReadJournalDao`) gets the same arguments, with the `ReadJournalConfig` and a `TagIdResolver` after the `Serialization`.
You should register the Fully Qualified Class Name in application.conf so that the custom DAOs will be used.

The database gives a DAO the threads it runs its statements on, each borrowing a connection for each operation (see [Connections and threads](deadlocks)):

- `database.readers.run { connection => ... }` runs JDBC work on a reader thread and returns a `Future` completed on that thread. A statement that needs no transaction should run in auto-commit mode (the connection's default); a task that opens a transaction must end it.
- `org.apache.pekko.persistence.postgres.db.Jdbc` runs a statement synchronously on a connection, in one round trip: its SQL text, a function setting its parameters on the `PreparedStatement` and, for a query, a function reading each row from the `ResultSet`. The SQL text is an `org.apache.pekko.persistence.postgres.db.Sql`, not a `String`: write it with the `sql` interpolator, whose arguments must be `Sql` too (`Sql.identifier` for a table or column name, `Sql.literal` for a value that cannot be a parameter), or wrap text written in full in your code with `Sql.unsafe`. Values go through the statement's parameters. To run a statement yourself (a batch, a streamed result), prepare it with `Jdbc.prepare(connection, sql)`, which takes an `Sql` where JDBC's `prepareStatement` takes any `String`. `org.apache.pekko.persistence.postgres.db.RowCodecs` sets and reads the plugin's column and row types (journal and snapshot rows, `jsonb` metadata, `int[]` tags) as the default DAOs do.
- `database.writerLanes` runs writes in order per key, batching the writes queued behind each other (`LaneJob`, `BatchWriter`): see `FlatJournalDao` and `JournalWriteJob`.

For more information please review the two default implementations `org.apache.pekko.persistence.postgres.journal.dao.FlatJournalDao` and `org.apache.pekko.persistence.postgres.snapshot.dao.ByteArraySnapshotDao` or the demo custom DAO example from the [demo-akka-persistence-postgres](https://github.com/mkubala/demo-akka-persistence-postgres) site.
> :warning: Please note that this library is based on Pekko, but demo uses an older version of `akka-persistence-postgres` and there might be inconsistencies between the documentation and the provided code

> :warning: The APIs for custom DAOs are not guaranteed to be binary backwards compatible between major versions of the plugin.
> There may also be source incompatible changes of the APIs for customer DAOs if new capabilities must be added to the traits.
