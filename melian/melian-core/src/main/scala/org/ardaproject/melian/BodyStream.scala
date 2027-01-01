package org.ardaproject.melian

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.{Body, Bytes, Chunk, ChunkStream, InboundTrailers, MediaType}

/** Pull-driven request-body handle for handlers that declare a `BodyStream` parameter.
  *
  * The handle carries the upstream eru-http request [[Body]] and its [[InboundTrailers]] handle. It
  * does not buffer, validate `Content-Type`, parse, decode, or pull the body; the handler drives
  * [[chunks]] with `ChunkStream.pull`. `eru-http` enforces `maxRequestSize` and HTTP/2
  * receive-window flow control on the request stream.
  *
  * Handlers pull `chunks` to clean `None` for keep-alive reuse and trailer availability. Stopping
  * early discards the connection as eru-http specifies. Request trailers are read from
  * [[trailers]]: `read` is a non-blocking snapshot, `Available(fields)` appears only after the
  * handler pulls `chunks` to clean `None`, a failed pull publishes `Failed(error)`, fixed-length
  * and bodyless requests report `Available(Nil)`, and unconsumed or partially consumed bodies
  * remain `Unavailable`.
  *
  * @param body
  *   the upstream eru-http request body
  * @param trailers
  *   the upstream request trailer handle
  */
final class BodyStream @scala.annotation.publicInBinary private[melian] (
  val body: Body,
  val trailers: InboundTrailers
) {

  /** The request content as a pull-driven chunk stream.
    *
    * `Body.Stream` and `Body.StreamWithTrailers` return their upstream `chunks` effect unchanged.
    * `Body.Text` and `Body.Binary` yield one chunk (or `ChunkStream.empty` when empty), and
    * `Body.Empty` yields `ChunkStream.empty`. Constructing this effect does not pull or buffer the
    * body.
    */
  def chunks: Eru[Nothing, ChunkStream] = body match {
    case Body.Stream(chunks, _, _) => chunks
    case Body.StreamWithTrailers(chunks, _, _, _) => chunks
    case Body.Text(value, _, charset) =>
      Eru.defer {
        Eru.succeed {
          if value.isEmpty then ChunkStream.empty
          else ChunkStream.single(Chunk.fromBytes(Bytes.fromString(value, charset)))
        }
      }
    case Body.Binary(bytes, _) =>
      Eru.defer {
        Eru.succeed {
          if bytes.isEmpty then ChunkStream.empty
          else ChunkStream.single(Chunk.fromBytes(bytes))
        }
      }
    case _: Body.Empty.type => Eru.succeed(ChunkStream.empty)
  }

  /** The media type carried by the upstream request body, when known. */
  def mediaType: Option[MediaType] = body.mediaType

  /** The declared content length of the upstream request body, when known. */
  def contentLength: Option[Long] = body.contentLength
}
