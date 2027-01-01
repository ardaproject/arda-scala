package org.ardaproject.melian.server

import java.io.ByteArrayOutputStream
import java.nio.file.{Files, LinkOption, Path}
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import scala.annotation.tailrec

import org.ardaproject.eru.Eru
import org.ardaproject.eru.http.*
import org.ardaproject.melian.ResponseContentType

/** Middleware that serves static files from a directory on disk.
  *
  * Handles media type detection, path traversal protection, cache control, ETag, and conditional
  * requests (`If-None-Match`, `If-Modified-Since`). Passes through to the inner handler when no
  * file matches.
  */
object StaticFiles {

  final case class Config(
    baseDir: Path,
    prefix: String = "/",
    cacheControl: String = "public, max-age=31536000, immutable",
    etag: Boolean = true,
    maxFileSize: Long = 64L * 1024 * 1024
  ) {
    require(maxFileSize > 0, s"maxFileSize must be positive: $maxFileSize")
    require(maxFileSize <= Int.MaxValue.toLong, s"maxFileSize must not exceed Int.MaxValue: $maxFileSize")
  }

  private enum Access derives CanEqual {
    case Allowed, BadRequest, PassThrough
  }

  private enum ReadResult derives CanEqual {
    case Content(bytes: Array[Byte], lastModified: Instant)
    case TooLarge
    case Forbidden
  }

  private val mediaTypes: Map[String, MediaType] = Map(
    "html" -> MediaType.textHtml.withCharset("utf-8"),
    "css" -> MediaType.textCss.withCharset("utf-8"),
    "js" -> MediaType("text", "javascript").withCharset("utf-8"),
    "mjs" -> MediaType("text", "javascript").withCharset("utf-8"),
    "json" -> MediaType.applicationJson,
    "xml" -> MediaType.applicationXml,
    "svg" -> MediaType("image", "svg+xml"),
    "png" -> MediaType.imagePng,
    "jpg" -> MediaType.imageJpeg,
    "jpeg" -> MediaType.imageJpeg,
    "webp" -> MediaType("image", "webp"),
    "gif" -> MediaType.imageGif,
    "ico" -> MediaType("image", "x-icon"),
    "wasm" -> MediaType("application", "wasm"),
    "woff" -> MediaType("font", "woff"),
    "woff2" -> MediaType("font", "woff2"),
    "ttf" -> MediaType("font", "ttf"),
    "otf" -> MediaType("font", "otf"),
    "pdf" -> MediaType.applicationPdf,
    "zip" -> MediaType.applicationZip,
    "md" -> MediaType.textPlain.withCharset("utf-8"),
    "txt" -> MediaType.textPlain.withCharset("utf-8")
  )

  private def mediaTypeFor(path: String): MediaType = {
    val ext = path.lastIndexOf('.') match {
      case -1 => ""
      case i => path.substring(i + 1).toLowerCase
    }
    mediaTypes.getOrElse(ext, MediaType.applicationOctetStream)
  }

  private def resolveBase(baseDir: Path): Path = {
    val resolvedOpt: Option[Path] =
      try Some(baseDir.toRealPath())
      catch { case _: java.io.IOException => None }
    require(resolvedOpt.isDefined, s"StaticFiles baseDir could not be resolved: $baseDir")
    val resolved = resolvedOpt.get
    require(Files.isDirectory(resolved), s"StaticFiles baseDir is not a directory: $baseDir")
    resolved
  }

  private def badRequest: Eru[HttpError, Response[Body]] =
    ResponseContentType.ensure(Response.badRequest(Body.text("Bad Request")))

  private def contentTooLarge: Eru[HttpError, Response[Body]] =
    ResponseContentType.ensure(Response(StatusCode.ContentTooLarge, Headers.empty, Body.text("Content Too Large")))

  def middleware(config: Config)(
    inner: Request[Body] => Eru[HttpError, Response[Body]]
  ): Request[Body] => Eru[HttpError, Response[Body]] = {
    val resolvedBase = resolveBase(config.baseDir)
    (request: Request[Body]) =>
      if request.method.value != "GET" && request.method.value != "HEAD" then inner(request)
      else {
        val path = request.uri.path
        val normalizedPrefix = if config.prefix.endsWith("/") then config.prefix else config.prefix + "/"

        val relativePathOpt: Option[String] =
          if config.prefix == "/" then Some(path.stripPrefix("/"))
          else if path.startsWith(normalizedPrefix) then Some(path.stripPrefix(normalizedPrefix))
          else if path == config.prefix.stripSuffix("/") then Some("")
          else None

        relativePathOpt match {
          case None => inner(request)
          case Some(rel) if rel.contains("..") =>
            badRequest
          case Some(rel) =>
            val candidate = resolvedBase.resolve(rel).normalize()
            if !candidate.startsWith(resolvedBase) then badRequest
            else
              checkPath(resolvedBase, candidate) match {
                case Access.BadRequest => badRequest
                case Access.PassThrough => inner(request)
                case Access.Allowed =>
                  serveFile(candidate, resolvedBase, config, request).flatMap {
                    case Some(response) => Eru.succeed(response)
                    case None => inner(request)
                  }
              }
        }
      }
  }

  private def checkPath(resolvedBase: Path, candidate: Path): Access = {
    val relative = resolvedBase.relativize(candidate)
    val componentCount = relative.getNameCount

    @tailrec
    def loop(index: Int, current: Path): Access =
      if index >= componentCount then Access.PassThrough
      else {
        val next = current.resolve(relative.getName(index))
        if Files.isSymbolicLink(next) then Access.BadRequest
        else if !Files.exists(next, LinkOption.NOFOLLOW_LINKS) then Access.PassThrough
        else if index < componentCount - 1 then
          if Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS) then loop(index + 1, next)
          else Access.PassThrough
        else if Files.isRegularFile(next, LinkOption.NOFOLLOW_LINKS) then Access.Allowed
        else Access.PassThrough
      }

    loop(0, resolvedBase)
  }

  private def serveFile(
    file: Path,
    resolvedBase: Path,
    config: Config,
    request: Request[Body]
  ): Eru[HttpError, Option[Response[Body]]] = {
    Eru.interruptibleBlocking {
      val real = file.toRealPath()
      if !real.startsWith(resolvedBase) then ReadResult.Forbidden
      else if Files.size(file) > config.maxFileSize then ReadResult.TooLarge
      else
        readBounded(file, config.maxFileSize) match {
          case None => ReadResult.TooLarge
          case Some(bytes) =>
            ReadResult.Content(bytes, Files.getLastModifiedTime(file).toInstant)
        }
    }.mapError(e => HttpError.NetworkError(s"Failed to read file: $file", Some(e))).flatMap {
      case ReadResult.Forbidden => badRequest.map(Some(_))
      case ReadResult.TooLarge => contentTooLarge.map(Some(_))
      case ReadResult.Content(bytes, lastModified) =>
        val mediaType = mediaTypeFor(file.toString)
        val etagEffect: Eru[HttpError, Option[ETag]] =
          if config.etag then
            ETag
              .of(etagFor(bytes))
              .map(etag => Some(etag))
              .mapError(err => HttpError.NetworkError(s"Failed to build ETag: ${err.message}", None))
          else Eru.succeed(None)

        etagEffect.flatMap { etag =>
          if isNotModified(request, etag, lastModified) then
            withValidators(
              Response(StatusCode.NotModified, Headers.empty, Body.Empty),
              config.cacheControl,
              lastModified,
              etag
            )
              .mapError(e => HttpError.NetworkError(s"Header error: $e"))
              .map(Some(_))
          else {
            val body =
              if mediaType.mainType == "text" || mediaType.subType == "json" || mediaType.subType == "xml" || mediaType.subType == "svg+xml"
              then Body.text(String(bytes, "UTF-8"), mediaType)
              else Body.binary(Bytes.fromArray(bytes), mediaType)

            val withHeaders = for {
              r0 <- Eru.succeed(Response.ok(body))
              r1 <- r0.setHeader(HeaderNames.ContentType, mediaType.value)
              r2 <- r1.setHeader(HeaderNames.ContentLength, bytes.length.toString)
              r3 <- withValidators(r2, config.cacheControl, lastModified, etag)
            } yield r3

            withHeaders
              .mapError(e => HttpError.NetworkError(s"Header error: $e"))
              .map(Some(_))
          }
        }
    }
  }

  private def readBounded(file: Path, maxFileSize: Long): Option[Array[Byte]] = {
    val stream = Files.newInputStream(file)
    try {
      val buffer = new Array[Byte](8192)
      val out = new ByteArrayOutputStream()

      @tailrec
      def loop(total: Long): Option[Array[Byte]] = {
        val read = stream.read(buffer)
        if read < 0 then Some(out.toByteArray)
        else {
          val nextTotal = total + read.toLong
          if nextTotal > maxFileSize then None
          else {
            out.write(buffer, 0, read)
            loop(nextTotal)
          }
        }
      }

      loop(0L)
    } finally stream.close()
  }

  private def withValidators(
    response: Response[Body],
    cacheControl: String,
    lastModified: Instant,
    etag: Option[ETag]
  ): Eru[HeaderName.InvalidHeaderName | HeaderValue.InvalidHeaderValue, Response[Body]] =
    for {
      r1 <- response.setHeader(HeaderNames.CacheControl, cacheControl)
      r2 <- r1.setHeader(HeaderNames.LastModified, HttpDate.format(lastModified))
      r3 <- etag match {
        case Some(t) => r2.setHeader(HeaderNames.ETag, t.headerValue)
        case None => Eru.succeed(r2)
      }
    } yield r3

  private def etagFor(bytes: Array[Byte]): String = {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    HexFormat.of().formatHex(digest.take(16))
  }

  private def isNotModified(request: Request[Body], etag: Option[ETag], lastModified: Instant): Boolean =
    request.headers.getFirst(HeaderNames.IfNoneMatch) match {
      case Some(h) =>
        etag.exists { current =>
          ETag.parseMultiple(h.value).attempt.unsafeRunSync() match {
            case org.ardaproject.eru.Result.Success(tags) =>
              current.matchesAny(tags, strongComparison = false)
            case org.ardaproject.eru.Result.Failure(_) => false
          }
        }
      case None =>
        request.headers.getFirst(HeaderNames.IfModifiedSince) match {
          case Some(h) =>
            HttpDate.parse(h.value).attempt.unsafeRunSync() match {
              case org.ardaproject.eru.Result.Success(ifModifiedSince) =>
                !HttpDate.isModifiedSince(lastModified, ifModifiedSince)
              case org.ardaproject.eru.Result.Failure(_) => false
            }
          case None => false
        }
    }
}
