package org.ardaproject.melian

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.{Body, Response}

/** Typeclass for rendering domain errors into HTTP responses.
  *
  * Route macros resolve renderers in three tiers: an `ErrorRenderer[E]` given in scope at the route
  * registration site (endpoint tier), the builder-level renderer active at registration
  * (`RouterBuilder.errorRenderer`, group/global tier), and the built-in problem-details 500
  * fallback. A handler whose error type is `Nothing` cannot fail, so it is covered by the no-op
  * [[ErrorRenderer.Nothing]] instance.
  */
trait ErrorRenderer[E] {
  def render(error: E): Eru[Nothing, Response[Body]]
}

object ErrorRenderer {

  /** Handlers with error type Nothing can never fail, so this renderer is never called. */
  given ErrorRenderer[Nothing] with {
    def render(error: Nothing): Eru[Nothing, Response[Body]] = error
  }
}
