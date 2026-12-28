package org.ardaproject.vaire

/** Single canonical import for the Vairë public API.
  *
  * @example
  *   {{{
  * import org.ardaproject.vaire.prelude.*
  *
  * val plan: Dataset[Int] = Dataset.fromColumns(cols, schema) match {
  *   case Right(ds) => ds.filter(Expr.cell("value", ColumnIndex(0)) > Expr.const(18))
  *   case Left(errors) => ???
  * }
  *   }}}
  */
object prelude {
  export org.ardaproject.vaire.column.{Column, ColumnType}
  export org.ardaproject.vaire.dataset.{
    Dataset,
    DatasetActions,
    DatasetExplainer,
    DataSource,
    InMemorySource,
    MaterializedDataset
  }
  export org.ardaproject.vaire.dataset.DatasetActions.*
  export org.ardaproject.vaire.expr.Expr
  export org.ardaproject.vaire.interpreter.{DatasetInterpreter, ExprInterpreter, Interpreter}
  export org.ardaproject.vaire.Schema
  export org.ardaproject.vaire.types.{ColumnIndex, Date, Decimal, RowIndex, Time}
  export org.ardaproject.vaire.errors.{SchemaError, DecodeError, ExecutionError, NonEmptyList}
  export org.ardaproject.vaire.params.{AggSpec, KeySpec, SortSpec, WindowExprSpec, WindowSpec}
  export org.ardaproject.vaire.internal.ExprCompiler
  export org.ardaproject.vaire.internal.{where, sortByColumn, withFields, project}
  export org.ardaproject.vaire.agg.AggBuilders as agg
  export org.ardaproject.vaire.agg.as
}
