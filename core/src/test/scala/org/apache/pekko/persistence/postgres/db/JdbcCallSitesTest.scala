package org.apache.pekko.persistence.postgres.db

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*

/** JDBC takes a statement's text as any `String`, so the compiler cannot check that the plugin only hands it an [[Sql]]
  * there: this test checks that the plugin's code does so only through [[Jdbc.prepare]] and [[Jdbc.executeText]].
  */
class JdbcCallSitesTest extends AnyFlatSpec with Matchers {
  import JdbcCallSitesTest.*

  // sbt runs the tests from the build's root; a forked run would run them from the module's directory
  private def mainSources: Option[Path] =
    List("core/src/main/scala", "src/main/scala").map(Paths.get(_)).find(path => Files.isDirectory(path))

  "The plugin's code" should "hand statement texts to JDBC only through Jdbc" in {
    val root = mainSources.getOrElse(fail(s"No main sources under ${Paths.get("").toAbsolutePath}"))
    val files = Files.walk(root).iterator().asScala.filter(_.toString.endsWith(".scala")).toList
    files should not be empty
    val offending = for {
      file <- files if file.getFileName.toString != "Jdbc.scala"
      (line, call) <- callsHandingText(Files.readString(file))
    } yield s"${root.relativize(file)}:$line: $call"
    offending shouldBe empty
  }

  "The scan" should "find a call split over several lines, and ignore comments, strings and Jdbc's own methods" in {
    val source =
      """class A {
        |  // connection.prepareStatement(text)
        |  /* statement.execute(text) /* nested */ connection.prepareStatement(text) */
        |  val s = "connection.prepareStatement(text)"
        |  ps.execute()
        |  Jdbc.execute(connection, sql)(setParameters)
        |  Jdbc
        |    .execute(connection, sql)(setParameters)
        |  val ps = connection
        |    .prepareStatement(
        |      text
        |    )
        |  statement.execute(sql)
        |  val quote = '"'
        |  connection.prepareStatement(text)
        |}
        |""".stripMargin
    callsHandingText(source).map(_._1) shouldBe List(10, 13, 15)
  }
}

object JdbcCallSitesTest {

  // A JDBC method called with an argument that can be a statement's text, the call possibly split over several lines
  // (Jdbc's own methods aside)
  private val TextToJdbc =
    ("""(?<!\bJdbc\s{0,40})\.\s*(prepareStatement|prepareCall|nativeSQL|executeQuery|executeUpdate|executeLargeUpdate|""" +
      """addBatch|execute)\s*\(\s*[^)\s]""").r

  /** The line and text of each call of `source` that hands JDBC an argument, comments left out. */
  def callsHandingText(source: String): List[(Int, String)] = {
    val code = withoutComments(source)
    TextToJdbc
      .findAllMatchIn(code)
      .map { m =>
        val dot = m.start + m.matched.indexOf('.')
        (code.substring(0, dot).count(_ == '\n') + 1, m.matched.replaceAll("\\s+", " ").trim)
      }
      .toList
  }

  /** `source` with its comments and the content of its string literals replaced by spaces (a `//` in a string is not a
    * comment, and a call written in a string is not a call), its newlines kept so that line numbers do not move.
    */
  def withoutComments(source: String): String = {
    val out = new java.lang.StringBuilder(source.length)
    def blank(c: Char): Unit = out.append(if (c == '\n') '\n' else ' ')
    var i = 0
    var depth = 0 // nesting of block comments
    var inLineComment = false
    var inString = false
    var inTripleString = false
    while (i < source.length) {
      val c = source.charAt(i)
      def next(k: Int): Char = if (i + k < source.length) source.charAt(i + k) else '\u0000'
      if (inLineComment) {
        if (c == '\n') { inLineComment = false; out.append(c) }
        else blank(c)
        i += 1
      } else if (depth > 0) {
        if (c == '/' && next(1) == '*') { depth += 1; blank(c); blank(next(1)); i += 2 }
        else if (c == '*' && next(1) == '/') { depth -= 1; blank(c); blank(next(1)); i += 2 }
        else { blank(c); i += 1 }
      } else if (inTripleString) {
        if (c == '"' && next(1) == '"' && next(2) == '"') { inTripleString = false; out.append("\"\"\""); i += 3 }
        else { blank(c); i += 1 }
      } else if (inString) {
        if (c == '\\') { blank(c); blank(next(1)); i += 2 }
        else if (c == '"') { inString = false; out.append(c); i += 1 }
        else { blank(c); i += 1 }
      } else if (c == '/' && next(1) == '/') { inLineComment = true; blank(c); i += 1 }
      else if (c == '/' && next(1) == '*') { depth = 1; blank(c); blank(next(1)); i += 2 }
      else if (c == '"' && next(1) == '"' && next(2) == '"') { inTripleString = true; out.append("\"\"\""); i += 3 }
      else if (c == '"') { inString = true; out.append(c); i += 1 }
      else if (c == '\'' && next(1) == '\\' && next(3) == '\'') { out.append(source, i, i + 4); i += 4 } // '\"'
      else if (c == '\'' && next(2) == '\'') { out.append(source, i, i + 3); i += 3 } // a char literal, '"' say
      else { out.append(c); i += 1 }
    }
    out.toString
  }
}
