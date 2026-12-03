package org.apache.pekko.persistence.postgres.db

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*

/** JDBC takes a statement's text as any `String`, so the compiler cannot check that the plugin only hands it an [[Sql]]
  * there: this test checks that the plugin's code does so only through [[Jdbc.prepare]] and [[Jdbc.executeText]].
  */
class JdbcCallSitesTest extends AnyFlatSpec with Matchers {

  // A JDBC method called with an argument that can be a statement's text (Jdbc's own methods aside)
  private val textToJdbc =
    """(?<!\bJdbc)\.(prepareStatement|prepareCall|nativeSQL|executeQuery|executeUpdate|executeLargeUpdate|addBatch|execute)\(\s*[^)\s]""".r

  // sbt runs the tests from the build's root; a forked run would run them from the module's directory
  private def mainSources: Option[Path] =
    List("core/src/main/scala", "src/main/scala").map(Paths.get(_)).find(path => Files.isDirectory(path))

  "The plugin's code" should "hand statement texts to JDBC only through Jdbc" in {
    val root = mainSources.getOrElse(fail(s"No main sources under ${Paths.get("").toAbsolutePath}"))
    val files = Files.walk(root).iterator().asScala.filter(_.toString.endsWith(".scala")).toList
    files should not be empty
    val offending = for {
      file <- files if file.getFileName.toString != "Jdbc.scala"
      (line, index) <- Files.readAllLines(file).asScala.zipWithIndex
      code = line.trim if !code.startsWith("//") && !code.startsWith("*")
      if textToJdbc.findFirstIn(code).isDefined
    } yield s"${root.relativize(file)}:${index + 1}: $code"
    offending shouldBe empty
  }
}
