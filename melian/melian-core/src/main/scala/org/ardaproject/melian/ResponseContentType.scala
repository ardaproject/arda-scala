package org.ardaproject.melian

import org.ardaproject.eru.http.*
import org.ardaproject.eru.{Eru, Result}

/** Sets a response's `Content-Type` from its body media type when the response does not already
  * carry a `Content-Type` header.
  *
  * Direct `Body.text` responses built without a `Content-Type` header would otherwise reach the
  * client without the media type their body declares. Responses that already set a negotiated,
  * static-file, error-page, or SSE `Content-Type` are left unchanged.
  */
private[melian] object ResponseContentType {

  /** Sets `Content-Type` from `response.body.mediaType` unless the response already has a
    * `Content-Type` header or the body has no media type (for example `Body.Empty`).
    */
  def ensure(response: Response[Body]): Eru[HttpError, Response[Body]] =
    if response.headers.contains(HeaderNames.ContentType) then Eru.succeed(response)
    else
      response.body.mediaType match {
        case None => Eru.succeed(response)
        case Some(mediaType) =>
          response.withContentType(mediaType).mapError {
            case err: (HeaderName.InvalidHeaderName | HeaderValue.InvalidHeaderValue) =>
              HttpError.InvalidResponse(InvalidResponse(err.toString, "Content-Type header"))
          }
      }

  /** Synchronous form for response builders that return a plain `Response`, such as
    * `ProblemDetails.render`.
    *
    * Assumes the body's media type is a trusted `MediaType` value, so header validation can only
    * fail on an invalid internal value. On that impossible failure the response is returned
    * unchanged rather than throwing.
    */
  def ensureSync(response: Response[Body]): Response[Body] =
    if response.headers.contains(HeaderNames.ContentType) then response
    else
      response.body.mediaType match {
        case None => response
        case Some(mediaType) =>
          response.withContentType(mediaType).attempt.unsafeRunSync() match {
            case Result.Success(updated) => updated
            case Result.Failure(_) => response
          }
      }
}
