package org.ardaproject.vaire.spark

/** Spark module prelude — import this alongside the core prelude.
  *
  * Usage: {{{import org.ardaproject.vaire.prelude.* import org.ardaproject.vaire.spark.prelude.*}}}
  */
object prelude {
  export org.ardaproject.vaire.prelude.*
  export org.ardaproject.vaire.spark.{SparkInterpreter, SchemaConverter, RowConverter, ExprToColumn}
}
