package org.ardaproject.eru.api

import org.ardaproject.eru.*

/** Public facade that re-exports extension methods for the Eru core API.
  *
  * Typical usage: `import org.ardaproject.eru.prelude.*`
  *
  * Extension families:
  *   - Result combinators: map, flatMap, fold, isSuccess, isFailure, toEru, toExit
  *   - Resource safety: ensureAll, autoCleanup, autoClose, useScoped, pooled, validateResource
  *   - Error handling: fallback, contextualizeError, accumulateErrors, validate
  *   - Observability: traced, traceEvent, withTraceBaggage
  *
  * @see
  *   org.ardaproject.eru.CorePrelude
  */
object PreludeApi {
  export org.ardaproject.eru.internal.Extensions.*
}
