package org.apache.pekko.persistence.postgres.util

import org.apache.pekko.actor.ExtendedActorSystem

import scala.collection.immutable.Seq
import scala.reflect.ClassTag
import scala.util.{Failure, Success}

/** Instantiates the classes a configuration names (DAOs, database providers). */
private[postgres] object PluginClasses {

  /** An instance of `fqcn`, the class configured by `configKey`, created with the constructor taking `args`.
    *
    * A class compiled against 0.9.x (a custom DAO whose constructor takes a Slick `Database`)
    * fails to link without Slick on the classpath: its `LinkageError`, which the JVM would treat as fatal, is reported
    * as an ordinary failure, with an explanation.
    */
  def create[T: ClassTag](
      system: ExtendedActorSystem,
      fqcn: String,
      args: Seq[(Class[?], AnyRef)],
      configKey: String
  ): T = {
    val created =
      try system.dynamicAccess.createInstanceFor[T](fqcn, args)
      catch { case e: LinkageError => Failure(e) }
    created match {
      case Success(instance)        => instance
      case Failure(e: LinkageError) =>
        throw new RuntimeException(
          s"Failed to create $fqcn ($configKey): it does not link against this version of the plugin. A class " +
            "written for 0.9.x (with a Slick Database in its constructor) must be ported, see MIGRATION.md.",
          e
        )
      case Failure(cause) => throw cause
    }
  }
}
