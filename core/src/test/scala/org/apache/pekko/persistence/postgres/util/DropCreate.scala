/*
 * Copyright (C) 2014 - 2019 Dennis Vriend <https://github.com/dnvriend>
 * Copyright (C) 2019 - 2020 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.postgres.util

import org.apache.pekko.persistence.postgres.db.TestDataSources
import org.apache.pekko.persistence.postgres.util.Schema.SchemaType

object Schema {

  sealed trait SchemaType {
    def resourceNamePrefix: String
    lazy val schema: String = s"schema/postgres/$resourceNamePrefix-schema.sql"
    lazy val configName: String = s"${resourceNamePrefix}-application.conf"
  }

  case object Plain extends SchemaType {
    override val resourceNamePrefix: String = "plain"
  }

  case object NestedPartitions extends SchemaType {
    override val resourceNamePrefix: String = "nested-partitions"
  }

  case object Partitioned extends SchemaType {
    override val resourceNamePrefix: String = "partitioned"
  }
}

/** Creates the schema of a journal layout in the test database, with plain JDBC. */
trait DropCreate extends ClasspathResources {

  /** Drops and recreates the tables of the layout (its schema script). */
  def dropCreate(schemaType: SchemaType): Unit =
    create(schemaType.schema)

  /** Runs a schema script from the classpath, if it exists. */
  def create(schema: String): Unit =
    Option(fromClasspathAsString(schema)).foreach(TestDataSources.executeSql)
}
