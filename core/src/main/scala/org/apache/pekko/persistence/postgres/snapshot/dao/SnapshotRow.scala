/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.snapshot.dao

import io.circe.Json

/** A row of the snapshot table: `persistence_id, sequence_number, created, snapshot, metadata`. */
case class SnapshotRow(
    persistenceId: String,
    sequenceNumber: Long,
    created: Long,
    snapshot: Array[Byte],
    metadata: Json
)
