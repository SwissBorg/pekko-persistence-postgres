/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.snapshot

import com.typesafe.config.ConfigFactory
import org.apache.pekko.persistence.postgres.db.TestDataSources
import org.apache.pekko.persistence.postgres.util.ClasspathResources
import org.apache.pekko.persistence.snapshot.SnapshotStoreSpec

abstract class PostgresSnapshotStoreSpec(configName: String)
    extends SnapshotStoreSpec(ConfigFactory.load(configName))
    with ClasspathResources {

  override def beforeAll(): Unit = {
    TestDataSources.executeSql(fromClasspathAsString("schema/postgres/plain-schema.sql"))
    super.beforeAll()
  }
}

class PlainSnapshotStoreSpec extends PostgresSnapshotStoreSpec("plain-application.conf")

/** The snapshot store on a database shared with the other plugins (`use-shared-db`), which it must not close. */
class PlainSharedDbSnapshotStoreSpec extends PostgresSnapshotStoreSpec("plain-shared-db-application.conf")
