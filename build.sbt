import com.typesafe.tools.mima.plugin.MimaKeys.mimaBinaryIssueFilters

lazy val `pekko-persistence-postgres` = project
  .in(file("."))
  .enablePlugins(ScalaUnidocPlugin)
  .disablePlugins(MimaPlugin)
  .aggregate(core)
  .settings(
    // sbt 2 derives the output directory from the name, which `core` already uses
    name := "pekko-persistence-postgres-root",
    // `++<version> <command>` runs the command on every project that lists the version; listing none here
    // keeps `++<version> test` from running the tests of `core` twice, once directly and once aggregated
    crossScalaVersions := Nil,
    publish / skip := true
  )

lazy val core = project
  .in(file("core"))
  .enablePlugins(MimaPlugin)
  .settings(
    name := "pekko-persistence-postgres",
    mimaBinaryIssueFilters ++= Seq(),
    libraryDependencies ++= Dependencies.Libraries.core ++ Dependencies.Libraries.testing
  )

TaskKey[Unit]("verifyCodeFmt") := Def.uncached {
  scalafmtCheckAll.all(ScopeFilter(inAnyProject)).result.value.toEither.left.foreach { _ =>
    throw new MessageOnlyException(
      "Unformatted Scala code found. Please run 'scalafmtAll' and commit the reformatted code"
    )
  }
  (Compile / scalafmtSbtCheck).result.value.toEither.left.foreach { _ =>
    throw new MessageOnlyException(
      "Unformatted sbt code found. Please run 'scalafmtSbt' and commit the reformatted code"
    )
  }
}
