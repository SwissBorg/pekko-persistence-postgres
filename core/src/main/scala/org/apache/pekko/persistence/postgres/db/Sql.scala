package org.apache.pekko.persistence.postgres.db

/** The text of an SQL statement, or a piece of one, built only from pieces the plugin can vouch for: the literal text of
  * its own code, identifiers quoted by [[Sql.identifier]] or checked by [[Sql.bareIdentifier]], and values escaped by
  * [[Sql.literal]]. Everything the plugin runs goes through it ([[Jdbc]], and the journal's own statements): a plain
  * `String`, a persistence id say, cannot reach a statement's text by mistake, as the compiler rejects it where `Sql`
  * is expected. Values that can be bound go through `PreparedStatement` parameters instead, as every statement but the
  * partitions' DDL does.
  *
  * `Sql` is a `String` for its users (`Sql <: String`): an `Sql` can be read, compared and logged as one. Concatenating
  * two with `+` gives a `String` back; use `++`, the `sql` interpolator or [[Sql.join]] to keep the type, importing the
  * first two (`import Sql.{++, sql}`): without the import, `++` is `String`'s own and gives a `String`, which the
  * compiler then refuses where an `Sql` is expected.
  */
opaque type Sql <: String = String

object Sql {

  /** An identifier as the DML statements write them: double-quoted, an embedded double quote doubled. */
  def identifier(name: String): Sql = "\"" + name.replace("\"", "\"\"") + "\""

  /** A table name, with its schema if there is one, each part quoted by [[identifier]]. */
  def qualified(schemaName: Option[String], name: String): Sql = join((schemaName.toList :+ name).map(identifier), ".")

  /** An identifier written as is, for the partitions' DDL, which writes them unquoted as 0.9.x did: refused unless it
    * is a plain identifier (a letter or underscore, then letters, digits, underscores or dollar signs), so that a name
    * from the configuration cannot change the statement.
    */
  def bareIdentifier(name: String): Sql = {
    require(BareIdentifier.matches(name), s"Not a plain SQL identifier, which the partitions' DDL needs: $name")
    name
  }

  /** `value` as an SQL string literal, for the few statements that cannot take it as a parameter (DDL such as the
    * bounds of a partition): an escape string, `E'...'`, with its quotes and backslashes escaped by the PostgreSQL
    * driver. Postgres reads backslashes as escapes in an escape string whatever `standard_conforming_strings` says, so
    * the literal cannot be broken out of, unlike a plain `'...'` literal with only its quotes doubled, which a
    * backslash breaks out of when `standard_conforming_strings` is off. Fails with an `SQLException` when `value`
    * contains a NUL character, which no SQL string can hold.
    */
  def literal(value: String): Sql =
    org.postgresql.core.Utils.escapeLiteral(new java.lang.StringBuilder("E'"), value, false).append('\'').toString

  /** A number as an SQL literal. */
  def literal(value: Long): Sql = value.toString

  /** Text the caller vouches for, as SQL: for a custom DAO's statements written in full in its code. Its name makes
    * every such place easy to find.
    */
  def unsafe(text: String): Sql = text

  /** The pieces joined with a separator written in the code (a comma, `;\n`). */
  def join(parts: Iterable[Sql], separator: String): Sql = parts.mkString(separator)

  extension (sc: StringContext) {

    /** An interpolator whose arguments must be `Sql` themselves, the literal parts being the code's own text. */
    def sql(args: Sql*): Sql = sc.s(args*)
  }

  extension (sql: Sql) {

    /** The two pieces of SQL one after the other. */
    def ++(other: Sql): Sql = sql + other
  }

  private val BareIdentifier = "[A-Za-z_][A-Za-z0-9_$]*".r
}
