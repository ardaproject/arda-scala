package org.ardaproject.melian

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.{ChunkStream, HttpError, MediaType}

/** A 200 OK streaming response wrapping pull-driven byte chunks, an optional media type, an
  * optional content length, and optional response trailers.
  *
  * The wrapper is a 200 OK response. `chunks` is evaluated only when the HTTP writer pulls the
  * response body; construction and route encoding do not pull, buffer, or evaluate `chunks`.
  * `mediaType` becomes the `Content-Type` header when present, and no `Content-Type` header is
  * added when it is `None`. `contentLength = Some(n)` writes fixed-length framing and `None` writes
  * chunked framing. `trailers = Some(...)` writes response trailers when the chunk stream reaches
  * clean `None` and requires `contentLength = None` (RFC 9112 Section 7.1.2). Upstream `eru-http`
  * validates trailer fields with `TrailerLimits.default` (64 fields, 8 KiB) before writing them.
  * Chunk-producer and trailer-producer failures occur after response headers are sent.
  *
  * @param chunks
  *   pull-driven chunk stream; not evaluated or buffered by the wrapper or its construction
  * @param mediaType
  *   media type written as `Content-Type` when present; no header is added when `None`
  * @param contentLength
  *   known content length for fixed-length framing, or `None` for chunked framing
  * @param trailers
  *   optional trailer fields evaluated after a clean chunk stream end; requires
  *   `contentLength = None`
  */
final case class StreamResponse(
  chunks: Eru[Nothing, ChunkStream],
  mediaType: Option[MediaType] = None,
  contentLength: Option[Long] = None,
  trailers: Option[Eru[HttpError, List[(String, String)]]] = None
)
