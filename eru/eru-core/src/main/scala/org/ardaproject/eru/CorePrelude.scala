package org.ardaproject.eru

/** Core prelude for the Eru effect system.
  *
  * Exports:
  *   - Core types: Eru, Result
  *   - Domain types: AttemptCount, JitterFactor, FailureThreshold
  *   - Factory methods: succeed, fail, effect, blocking, fromEither, fromTry, fromOption, unit
  *   - Extension methods: resource safety, error handling, debugging, optimization
  *   - Supporting types: EruException, EruObserver, Exit, tracing and error patterns
  */
object CorePrelude {

  /** The core effect type representing a pure, lazy, composable computation. */
  type Eru[+E, +A] = org.ardaproject.eru.Eru[E, A]
  val Eru: org.ardaproject.eru.Eru.type = org.ardaproject.eru.Eru

  /** The foundational result type for fallible computations. */
  type Result[+E, +A] = org.ardaproject.eru.Result[E, A]
  val Result: org.ardaproject.eru.Result.type = org.ardaproject.eru.Result

  /** Export all factory methods from the Eru companion object.
    *
    * This includes: succeed, fail, effect, blocking, fromEither, fromTry, fromOption, unit
    */
  export org.ardaproject.eru.Eru.*

  /** Export Result companion object factory methods with qualified names to avoid conflicts.
    *
    * This includes: Result.succeed, Result.fail
    */
  export org.ardaproject.eru.Result.{fail as resultFail, succeed as resultSucceed}

  /** Export all domain types with compile-time safety constraints. */
  export org.ardaproject.eru.DomainTypes.*

  /** The exception type for failed computations. */
  type EruException[E] = org.ardaproject.eru.EruException[E]

  /** Export the EruException companion object. */
  export org.ardaproject.eru.EruException.*

  /** Export the EruObserver type and companion object, including EruEvent. */
  export org.ardaproject.eru.EruObserver.*

  /** Export all Exit types and companion methods. */
  export org.ardaproject.eru.Exit
  export org.ardaproject.eru.InterruptCause

  /** Export error handling patterns and types. */
  export org.ardaproject.eru.patterns.ErrorHandling.*

  /** Export ParallelErrors for error aggregation in parallel operations. */
  type ParallelErrors[+E] = org.ardaproject.eru.ParallelErrors[E]
  val ParallelErrors: org.ardaproject.eru.ParallelErrors.type = org.ardaproject.eru.ParallelErrors

  /** Export all tracing types and functionality. */
  export org.ardaproject.eru.trace.EruTrace.*

  /** Export all extension methods through the unified PreludeApi facade. */
  export org.ardaproject.eru.api.PreludeApi.*
}
